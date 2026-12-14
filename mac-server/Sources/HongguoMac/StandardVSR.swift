// Reconstructed from NVIDIA's FP16 tensor tables. The residual graph operations
// are adapted from MLX-DLSS's VideoSuperResolution.swift (Apache-2.0).
import CryptoKit
import DLSSMLX
import Foundation
import HongguoWire
import MLX
import MLXNN

actor StandardVSR {
    private struct Architecture {
        let mode: Int
        let packing: Int
        let encoder: [Int]
        let decoder: [Int]
        let head: Int
        let sha256: String

        init(_ model: Wire.Model) throws {
            switch model {
            case .rtxMedium:
                mode = 2
                packing = 2
                encoder = [32, 64, 64, 64, 64]
                decoder = [64, 64, 64, 32]
                head = 64
                sha256 = "b4e4b1161d4ee05ef6a0f861b58513e30c2470d97aa47bb6856d2f953208d0bf"
            case .rtxHigh:
                mode = 3
                packing = 1
                encoder = [32, 32, 64, 64, 64]
                decoder = [64, 64, 32, 32]
                head = 16
                sha256 = "d5cac4a95ea931968bb48bb12e6491bf36b6e77d4b636c6e0a765f09300c9cd9"
            case .rtxUltra:
                mode = 4
                packing = 1
                encoder = [32, 64, 128, 128, 128]
                decoder = [128, 128, 64, 32]
                head = 16
                sha256 = "7e0a992b9409a6ad3d908a849510c6662e653e10856b0eb86faf1b00e9f0a1e9"
            default:
                throw Wire.Failure("Unsupported standard RTX VSR model")
            }
        }

        var inputChannels: Int { packing == 2 ? 16 : 8 }
        var shuffle: Int { packing * 2 }
        var filename: String { "nvidia-rtx-vsr-1.8.2-mode-\(mode)-2x.safetensors" }
    }

    private struct Convolution {
        let weight: MLXArray
        let bias: MLXArray
        let padding: Int

        func callAsFunction(_ input: MLXArray) -> MLXArray {
            conv2d(input, weight, padding: IntOrPair(padding)) + bias
        }
    }

    private struct ResidualBlock {
        let first: Convolution
        let second: Convolution
        let shortcut: Convolution

        func callAsFunction(_ input: MLXArray) -> MLXArray {
            StandardVSR.activate(second(StandardVSR.activate(first(input)))) + shortcut(input)
        }
    }

    private struct DecoderBlock {
        let upsample: Convolution
        let residual: ResidualBlock
    }

    private let architecture: Architecture
    private let encoder: [ResidualBlock]
    private let decoder: [DecoderBlock]
    private let head: Convolution
    private let projection: Convolution
    private let nearest = Upsample(scaleFactor: 2.0, mode: .nearest)
    private let cubic = Upsample(scaleFactor: 2.0, mode: .cubic())

    init(model: Wire.Model, directory: URL) throws {
        let spec = try Architecture(model)
        let file = directory.appendingPathComponent(spec.filename)
        guard let size = try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              (16...8_388_608).contains(size) else {
            throw Wire.Failure("Missing or invalid \(model.label) weights at \(file.path)")
        }
        let data = try Data(contentsOf: file)
        let digest = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
        guard digest == spec.sha256 else {
            throw Wire.Failure("Weight SHA-256 mismatch for \(model.label). Re-run tools/convert-rtx-vsr.py.")
        }
        let tensors = try loadArrays(url: file, stream: .cpu)

        func convolution(_ name: String, _ input: Int, _ output: Int, _ size: Int = 3) throws -> Convolution {
            guard let weight = tensors[name + ".weight"], weight.dtype == .float16,
                  weight.shape == [output, size, size, input],
                  let bias = tensors[name + ".bias"], bias.dtype == .float16, bias.shape == [output] else {
                throw Wire.Failure("Unexpected tensor shape for \(model.label): \(name)")
            }
            return Convolution(weight: weight, bias: bias, padding: size / 2)
        }

        func block(_ name: String, _ input: Int, _ output: Int) throws -> ResidualBlock {
            try ResidualBlock(first: convolution(name + ".conv0", input, output),
                              second: convolution(name + ".conv1", output, output),
                              shortcut: convolution(name + ".shortcut", input, output, 1))
        }

        architecture = spec
        var width = spec.inputChannels
        var encoderBlocks: [ResidualBlock] = []
        for (index, channels) in spec.encoder.enumerated() {
            encoderBlocks.append(try block("encoder\(index)", width, channels))
            width = channels
        }
        encoder = encoderBlocks
        var decoderBlocks: [DecoderBlock] = []
        for (index, channels) in spec.decoder.enumerated() {
            let name = "decoder\(index)"
            let skip = spec.encoder[spec.encoder.count - index - 2]
            decoderBlocks.append(try DecoderBlock(upsample: convolution(name + ".upsample", width, channels),
                                                  residual: block(name, channels + skip, channels)))
            width = channels
        }
        decoder = decoderBlocks
        head = try convolution("output.conv", width, spec.head)
        projection = try convolution("output.project", spec.head, 3 * spec.shuffle * spec.shuffle, 1)
    }

    func process(_ frame: MLXPixelBuffer, video: StandardVSRVideo) async throws -> MLXPixelBuffer {
        let rgb = try video.importRGB(frame)
        return try await video.write(upscale(rgb))
    }

    private static func activate(_ input: MLXArray) -> MLXArray {
        let value = input.asType(.float32)
        return MLX.which(value .>= 0, value, exp(value) - 1).asType(.float16)
    }

    private func upscale(_ rgb: MLXArray) -> MLXArray {
        let height = rgb.dim(1), width = rgb.dim(2)
        // Four pooling stages require a multiple of 16 in network space.
        let packing = architecture.packing
        let alignment = 16 * packing
        let h = (height + alignment - 1) / alignment * alignment
        let w = (width + alignment - 1) / alignment * alignment
        var base = ((rgb - 0.5) * 2).asType(.float16)
        if h > height {
            let edge = base[0..., (height - 1)..<height, 0..., 0...]
            base = concatenated([base, broadcast(edge, to: [1, h - height, width, 3])], axis: 1)
        }
        if w > width {
            let edge = base[0..., 0..., (width - 1)..<width, 0...]
            base = concatenated([base, broadcast(edge, to: [1, h, w - width, 3])], axis: 2)
        }
        // Medium packs four RGBX pixels. High and Ultra consume one RGB pixel
        // padded to eight channels and use the 12-channel sr_2x projection.
        let channels = packing == 2 ? 4 : architecture.inputChannels
        var x = concatenated([base, zeros([1, h, w, channels - 3], dtype: .float16)], axis: 3)
        if packing == 2 {
            x = x.reshaped(1, h / 2, 2, w / 2, 2, channels).transposed(0, 1, 3, 2, 4, 5)
                .reshaped(1, h / 2, w / 2, architecture.inputChannels)
        }
        var skips: [MLXArray] = []
        for block in encoder.dropLast() {
            x = block(x)
            skips.append(x)
            x = x.asType(.float32).reshaped(1, x.dim(1) / 2, 2, x.dim(2) / 2, 2, x.dim(3))
                .mean(axes: [2, 4]).asType(.float16)
        }
        x = encoder[encoder.count - 1](x)
        for (block, skip) in zip(decoder, skips.reversed()) {
            let up = Self.activate(block.upsample(nearest(x)))
            x = block.residual(concatenated([up, skip], axis: 3))
        }
        x = tanh(projection(Self.activate(head(x))).asType(.float32)).asType(.float16)
        let shuffle = architecture.shuffle
        let residual = x.reshaped(1, h / packing, w / packing, 3, shuffle, shuffle)
            .transposed(0, 1, 4, 2, 5, 3).reshaped(1, h * 2, w * 2, 3)
        let result = clip((cubic(base.asType(.float32)) + residual.asType(.float32)) * 0.5 + 0.5, min: 0, max: 1)
            .asType(.float16).asType(.float32)
        return (floor(result * 255) / 255)[0..., 0..<(height * 2), 0..<(width * 2), 0...]
    }
}
