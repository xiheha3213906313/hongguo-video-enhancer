import CoreImage
import CoreMedia
import CoreVideo
import CryptoKit
import DLSSMLX
import Foundation
import HongguoWire
import Metal
import VideoToolbox

final class PixelPool {
    private let pool: CVPixelBufferPool

    init(_ attributes: [String: Any]) throws {
        var result: CVPixelBufferPool?
        try check(CVPixelBufferPoolCreate(kCFAllocatorDefault, nil,
                                           attributes as CFDictionary, &result), "Create pixel buffer pool")
        guard let result else { throw Wire.Failure("Missing pixel buffer pool") }
        pool = result
    }

    func next() throws -> CVPixelBuffer {
        var buffer: CVPixelBuffer?
        try check(CVPixelBufferPoolCreatePixelBufferWithAuxAttributes(kCFAllocatorDefault, pool,
            [kCVPixelBufferPoolAllocationThresholdKey: 6] as CFDictionary, &buffer), "Allocate pixel buffer")
        guard let buffer else { throw Wire.Failure("Missing pixel buffer") }
        return buffer
    }
}

final class Models {
    private let weights: URL?
    private let fingerprint: String?
    private let standardDirectory: URL?
    private var cached: MLXNativeSuperResolver?
    private var standardModels: [Wire.Model: StandardVSR] = [:]
    private let lock = NSLock()

    init(weights: URL?, fingerprint: String?, standardDirectory: URL?) {
        self.weights = weights
        self.fingerprint = fingerprint
        self.standardDirectory = standardDirectory
    }

    fileprivate func standard(_ model: Wire.Model) throws -> StandardVSR {
        try lock.withLock {
            if let loaded = standardModels[model] { return loaded }
            guard let standardDirectory else {
                throw Wire.Failure("Import \(model.label) with tools/convert-rtx-vsr.py and set --vsr-model-dir")
            }
            let loaded = try StandardVSR(model: model, directory: standardDirectory)
            standardModels[model] = loaded
            return loaded
        }
    }

    fileprivate func rtx() throws -> MLXNativeSuperResolver {
        try lock.withLock {
            if let cached { return cached }
            guard let weights else { throw Wire.Failure("Import RTX VSR 1.8.2 Mode 16 weights on the Mac") }
            let values = try weights.resourceValues(forKeys: [.fileSizeKey])
            guard let size = values.fileSize, (16...16_777_216).contains(size) else {
                throw Wire.Failure("VSR weight file size is out of range")
            }
            let bytes = try Data(contentsOf: weights)
            guard bytes.count >= 16 else { throw Wire.Failure("Incomplete VSR weight file") }
            let digest = SHA256.hash(data: bytes).map { String(format: "%02x", $0) }.joined()
            guard digest == fingerprint else { throw Wire.Failure("VSR weight SHA-256 mismatch") }
            let length = bytes.prefix(8).reversed().reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
            guard length > 0, length <= UInt64(min(bytes.count - 8, 64 * 1024)),
                  let header = try JSONSerialization.jsonObject(with: bytes.subdata(in: 8..<(8 + Int(length))))
                    as? [String: Any], let metadata = header["__metadata__"] as? [String: String],
                  metadata["model"] == VideoSuperResolver.modelIdentifier,
                  metadata["source_sha256"] == "c7f2387a565e41b77a624634c102c2254d5285d28f886bd5db7491df8b1b037e" else {
                throw Wire.Failure("Unexpected RTX VSR metadata")
            }
            let resolver = try MLXNativeSuperResolver(weightsURL: weights)
            cached = resolver
            return resolver
        }
    }
}

private final class AppleScaler {
    let worker = VTFrameProcessor()
    private let input: PixelPool
    private let output: PixelPool

    init(_ spec: Wire.Start) throws {
        guard VTLowLatencySuperResolutionScalerConfiguration.isSupported else {
            throw Wire.Failure("Apple low latency super resolution is unavailable")
        }
        let scales = VTLowLatencySuperResolutionScalerConfiguration
            .supportedScaleFactors(frameWidth: spec.inputWidth, frameHeight: spec.inputHeight).sorted()
        guard let scale = scales.first(where: {
            Double(spec.inputWidth) * Double($0) >= Double(spec.outputWidth) &&
            Double(spec.inputHeight) * Double($0) >= Double(spec.outputHeight)
        }) ?? scales.last else {
            throw Wire.Failure("Apple super resolution does not accept this input size")
        }
        let config = VTLowLatencySuperResolutionScalerConfiguration(
            frameWidth: spec.inputWidth, frameHeight: spec.inputHeight, scaleFactor: scale)
        input = try PixelPool(config.sourcePixelBufferAttributes)
        output = try PixelPool(config.destinationPixelBufferAttributes)
        try worker.startSession(configuration: config)
    }

    deinit { worker.endSession() }

    func process(_ frame: CVPixelBuffer, time: CMTime, convert: (CVPixelBuffer, CVPixelBuffer) -> Void)
        async throws -> CVPixelBuffer {
        let source = try input.next()
        let destination = try output.next()
        convert(frame, source)
        guard let inputFrame = VTFrameProcessorFrame(buffer: source, presentationTimeStamp: time),
              let outputFrame = VTFrameProcessorFrame(buffer: destination, presentationTimeStamp: time) else {
            throw Wire.Failure("Apple super resolution rejected a frame")
        }
        let parameters = VTLowLatencySuperResolutionScalerParameters(sourceFrame: inputFrame, destinationFrame: outputFrame)
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            worker.process(parameters: parameters) { _, error in
                if let error { continuation.resume(throwing: error) }
                else { continuation.resume() }
            }
        }
        return destination
    }
}

final class Inference {
    private enum Path {
        case mode16(MLXNativeSuperResolver, MLXPixelBufferWriter)
        case standard(StandardVSR, StandardVSRVideo)
        case apple(AppleScaler)
        case passthrough
    }

    private let path: Path
    private let output: PixelPool
    private let width: Int
    private let height: Int
    private let ci: CIContext
    private let color = CGColorSpace(name: CGColorSpace.itur_709)!
    let model: Wire.Model

    init(_ spec: Wire.Start, models: Models, model requested: Wire.Model? = nil) throws {
        guard let gpu = MTLCreateSystemDefaultDevice() else { throw Wire.Failure("Metal GPU unavailable") }
        width = spec.outputWidth
        height = spec.outputHeight
        ci = CIContext(mtlDevice: gpu, options: [.cacheIntermediates: false])
        output = try PixelPool([
            kCVPixelBufferWidthKey as String: spec.outputWidth,
            kCVPixelBufferHeightKey as String: spec.outputHeight,
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferMetalCompatibilityKey as String: true,
            kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()
        ])
        let selected = requested ?? spec.model
        switch selected {
        case .rtx, .automatic:
            let resolver = selected == .rtx ? try models.rtx() : try? models.rtx()
            if let resolver {
                path = try .mode16(resolver, MLXPixelBufferWriter(width: spec.inputWidth * 2, height: spec.inputHeight * 2))
                model = .rtx
            } else {
                path = try .apple(AppleScaler(spec))
                model = .apple
            }
        case .apple:
            path = try .apple(AppleScaler(spec))
            model = .apple
        case .rtxMedium, .rtxHigh, .rtxUltra:
            path = try .standard(models.standard(selected),
                                 StandardVSRVideo(device: gpu, width: spec.inputWidth * 2, height: spec.inputHeight * 2))
            model = selected
        case .passthrough:
            path = .passthrough
            model = .passthrough
        }
    }

    func warm(_ spec: Wire.Start) async throws {
        if model == .passthrough { return }
        let warmPool = try PixelPool([
            kCVPixelBufferWidthKey as String: spec.inputWidth,
            kCVPixelBufferHeightKey as String: spec.inputHeight,
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferMetalCompatibilityKey as String: true,
            kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()
        ])
        let input = try warmPool.next()
        ci.render(CIImage(color: .black), to: input,
                  bounds: CGRect(x: 0, y: 0, width: spec.inputWidth, height: spec.inputHeight), colorSpace: color)
        _ = try await process(input, time: .zero)
    }

    func process(_ pixel: CVPixelBuffer, time: CMTime) async throws -> CVPixelBuffer {
        let result: CVPixelBuffer
        switch path {
        case let .mode16(rtx, writer):
            let frame = try MLXVideoFrame(pixelBuffer: MLXPixelBuffer(pixel))
            let enhanced = try await rtx.upscale(frame)
            result = try await writer.write(enhanced).buffer
        case let .standard(resolver, video):
            result = try await resolver.process(MLXPixelBuffer(pixel), video: video).buffer
        case let .apple(apple):
            result = try await apple.process(pixel, time: time, convert: render)
        case .passthrough:
            result = pixel
        }
        if CVPixelBufferGetWidth(result) == width, CVPixelBufferGetHeight(result) == height,
           CVPixelBufferGetPixelFormatType(result) == kCVPixelFormatType_32BGRA {
            tagSDR(result)
            return result
        }
        let target = try output.next()
        render(result, target)
        return target
    }

    private func render(_ pixel: CVPixelBuffer, _ target: CVPixelBuffer) {
        let image = CIImage(cvPixelBuffer: pixel)
        let bounds = CGRect(x: 0, y: 0, width: CVPixelBufferGetWidth(target), height: CVPixelBufferGetHeight(target))
        let scaleX = bounds.width / image.extent.width
        let scaleY = bounds.height / image.extent.height
        let scaled = scaleX == 1 && scaleY == 1 ? image
            : image.applyingFilter("CILanczosScaleTransform", parameters: [
                kCIInputScaleKey: scaleY, kCIInputAspectRatioKey: scaleX / scaleY
            ])
        ci.render(scaled, to: target, bounds: bounds, colorSpace: color)
        tagSDR(target)
    }

    private func tagSDR(_ target: CVPixelBuffer) {
        CVBufferSetAttachment(target, kCVImageBufferColorPrimariesKey, kCVImageBufferColorPrimaries_ITU_R_709_2, .shouldPropagate)
        CVBufferSetAttachment(target, kCVImageBufferTransferFunctionKey, kCVImageBufferTransferFunction_ITU_R_709_2, .shouldPropagate)
        CVBufferSetAttachment(target, kCVImageBufferYCbCrMatrixKey, kCVImageBufferYCbCrMatrix_ITU_R_709_2, .shouldPropagate)
    }
}
