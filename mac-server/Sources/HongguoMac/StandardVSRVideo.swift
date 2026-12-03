// IOSurface import adapted from MLX-DLSS's MLXVideoFrame.swift (Apache-2.0).
import Cmlx
import CoreVideo
import DLSSMLX
import Foundation
import HongguoWire
import IOSurface
import Metal
import MLX

final class StandardVSRVideo {
    private let device: any MTLDevice
    private let queue: any MTLCommandQueue
    private let pack: any MTLComputePipelineState
    private let textures: CVMetalTextureCache
    private let pool: PixelPool

    init(device: any MTLDevice, width: Int, height: Int) throws {
        guard let queue = device.makeCommandQueue() else { throw Wire.Failure("Cannot create a Metal command queue") }
        var cache: CVMetalTextureCache?
        try check(CVMetalTextureCacheCreate(kCFAllocatorDefault, nil, device, nil, &cache), "Create Metal texture cache")
        guard let cache else { throw Wire.Failure("Missing Metal texture cache") }
        self.device = device
        self.queue = queue
        textures = cache
        pool = try PixelPool([
            kCVPixelBufferWidthKey as String: width,
            kCVPixelBufferHeightKey as String: height,
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferMetalCompatibilityKey as String: true,
            kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()
        ])
        let source = """
            #include <metal_stdlib>
            using namespace metal;
            kernel void writeRGB(device const float *rgb [[buffer(0)]],
                                 texture2d<float, access::write> output [[texture(0)]],
                                 uint2 p [[thread_position_in_grid]]) {
                if (p.x >= output.get_width() || p.y >= output.get_height()) return;
                uint i = 3 * (p.y * output.get_width() + p.x);
                output.write(float4(rgb[i], rgb[i + 1], rgb[i + 2], 1.0f), p);
            }
            """
        guard let kernel = try device.makeLibrary(source: source, options: nil).makeFunction(name: "writeRGB") else {
            throw Wire.Failure("Cannot load the VSR Metal output kernel")
        }
        pack = try device.makeComputePipelineState(function: kernel)
    }

    private static let unpack = MLXFast.metalKernel(
        name: "hongguo_vsr_bgra_to_rgb", inputNames: ["bgra", "size"], outputNames: ["rgb"], source: """
            uint i = thread_position_in_grid.x;
            if (i >= size[0] * size[1] * 3) return;
            uint pixel = i / 3;
            uint offset = (pixel / size[0]) * size[2] + (pixel % size[0]) * 4;
            rgb[i] = float(bgra[offset + 2 - i % 3]) / 255.0f;
            """
    )

    func importRGB(_ frame: MLXPixelBuffer) throws -> MLXArray {
        let buffer = frame.buffer
        guard CVPixelBufferGetPixelFormatType(buffer) == kCVPixelFormatType_32BGRA,
              let surface = CVPixelBufferGetIOSurface(buffer)?.takeUnretainedValue() else {
            throw Wire.Failure("RTX VSR requires a BGRA IOSurface")
        }
        let stride = CVPixelBufferGetBytesPerRow(buffer)
        let owner = Unmanaged.passRetained(buffer).toOpaque()
        var shape = [Int32(stride * frame.height)]
        let pixels = MLXArray(mlx_array_new_data_managed_payload(IOSurfaceGetBaseAddress(surface),
                                                                 &shape, 1, MLX_UINT8, owner) { payload in
            if let payload { Unmanaged<CVPixelBuffer>.fromOpaque(payload).release() }
        })
        let size = MLXArray([UInt32(frame.width), UInt32(frame.height), UInt32(stride)])
        return Self.unpack([pixels, size], grid: (frame.width * frame.height * 3, 1, 1),
                           threadGroup: (256, 1, 1), outputShapes: [[1, frame.height, frame.width, 3]],
                           outputDTypes: [.float32])[0]
    }

    func write(_ rgb: MLXArray) async throws -> MLXPixelBuffer {
        let array = contiguous(rgb)
        eval(array)
        let width = array.dim(2), height = array.dim(1)
        let result = MLXPixelBuffer(try pool.next())
        let usage = [kCVMetalTextureUsage as String: MTLTextureUsage.shaderWrite.rawValue] as CFDictionary
        var storage: CVMetalTexture?
        try check(CVMetalTextureCacheCreateTextureFromImage(kCFAllocatorDefault, textures, result.buffer, usage,
                                                             .bgra8Unorm, width, height, 0, &storage), "Bind VSR output texture")
        guard let storage, let target = CVMetalTextureGetTexture(storage),
              let source = array.asMTLBuffer(device: device, noCopy: true),
              let command = queue.makeCommandBuffer(), let encoder = command.makeComputeCommandEncoder() else {
            throw Wire.Failure("Cannot bind the VSR Metal output")
        }
        encoder.setComputePipelineState(pack)
        encoder.setBuffer(source, offset: 0, index: 0)
        encoder.setTexture(target, index: 0)
        let threads = pack.threadExecutionWidth
        encoder.dispatchThreads(MTLSize(width: width, height: height, depth: 1),
                                threadsPerThreadgroup: MTLSize(width: threads, height: 1, depth: 1))
        encoder.endEncoding()
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            command.addCompletedHandler { completed in
                withExtendedLifetime((array, storage, result)) {
                    if let error = completed.error { continuation.resume(throwing: error) }
                    else { continuation.resume() }
                }
            }
            command.commit()
        }
        return result
    }
}
