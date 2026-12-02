import CoreMedia
import CoreVideo
import Foundation
import HongguoWire
import VideoToolbox

extension Wire.Codec {
    var mediaType: CMVideoCodecType { self == .hevc ? kCMVideoCodecType_HEVC : kCMVideoCodecType_H264 }
}

func check(_ status: OSStatus, _ operation: String) throws {
    if status != noErr { throw Wire.Failure("\(operation) failed (\(status))") }
}

private func description(codec: Wire.Codec, parameters: Data) throws -> CMVideoFormatDescription {
    let units = try Wire.annexUnits(parameters).filter { unit in
        guard let first = unit.first else { return false }
        return codec == .hevc ? (32...34).contains((first >> 1) & 63) : (7...8).contains(first & 31)
    }.map { $0 as NSData }
    guard units.count >= (codec == .hevc ? 3 : 2) else {
        throw Wire.Failure("Missing codec parameter sets")
    }
    let pointers = units.map { $0.bytes.assumingMemoryBound(to: UInt8.self) }
    let sizes = units.map(\.length)
    var format: CMFormatDescription?
    try withExtendedLifetime(units) {
        let status: OSStatus
        if codec == .hevc {
            status = CMVideoFormatDescriptionCreateFromHEVCParameterSets(
                allocator: kCFAllocatorDefault, parameterSetCount: units.count,
                parameterSetPointers: pointers, parameterSetSizes: sizes, nalUnitHeaderLength: 4,
                extensions: nil, formatDescriptionOut: &format)
        } else {
            status = CMVideoFormatDescriptionCreateFromH264ParameterSets(
                allocator: kCFAllocatorDefault, parameterSetCount: units.count,
                parameterSetPointers: pointers, parameterSetSizes: sizes, nalUnitHeaderLength: 4,
                formatDescriptionOut: &format)
        }
        try check(status, "Read codec configuration")
    }
    guard let format else { throw Wire.Failure("No codec format") }
    return format
}

private func sampleBuffer(bytes: Data, format: CMVideoFormatDescription, time: CMTime) throws -> CMSampleBuffer {
    var memory: CMBlockBuffer?
    try check(CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil,
        blockLength: bytes.count, blockAllocator: kCFAllocatorDefault, customBlockSource: nil,
        offsetToData: 0, dataLength: bytes.count, flags: 0, blockBufferOut: &memory), "Allocate access unit")
    guard let memory else { throw Wire.Failure("Missing access unit storage") }
    try bytes.withUnsafeBytes { buffer in
        guard let address = buffer.baseAddress else { throw Wire.Failure("Empty access unit") }
        try check(CMBlockBufferReplaceDataBytes(with: address, blockBuffer: memory,
            offsetIntoDestination: 0, dataLength: bytes.count), "Copy access unit")
    }
    var size = bytes.count
    var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: time, decodeTimeStamp: .invalid)
    var sample: CMSampleBuffer?
    try check(CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: memory,
        formatDescription: format, sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing,
        sampleSizeEntryCount: 1, sampleSizeArray: &size, sampleBufferOut: &sample), "Build sample")
    guard let sample else { throw Wire.Failure("Missing video sample") }
    return sample
}

final class VideoDecoder {
    private let format: CMVideoFormatDescription
    private let session: VTDecompressionSession

    init(spec: Wire.Start, parameters: Data) throws {
        format = try description(codec: spec.codec, parameters: parameters)
        let dimensions = CMVideoFormatDescriptionGetDimensions(format)
        guard dimensions.width == spec.inputWidth, dimensions.height == spec.inputHeight else {
            throw Wire.Failure("The encoder changed input dimensions")
        }
        var created: VTDecompressionSession?
        let specification = [kVTVideoDecoderSpecification_RequireHardwareAcceleratedVideoDecoder: true] as CFDictionary
        let attributes = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
            kCVPixelBufferMetalCompatibilityKey: true,
            kCVPixelBufferIOSurfacePropertiesKey: [String: Any]()
        ] as CFDictionary
        try check(VTDecompressionSessionCreate(allocator: kCFAllocatorDefault, formatDescription: format,
            decoderSpecification: specification, imageBufferAttributes: attributes,
            outputCallback: nil, decompressionSessionOut: &created), "Start hardware decoder")
        guard let created else { throw Wire.Failure("Missing hardware decoder") }
        session = created
        VTSessionSetProperty(session, key: kVTDecompressionPropertyKey_RealTime, value: kCFBooleanTrue)
    }

    deinit { VTDecompressionSessionInvalidate(session) }

    func decode(_ frame: Wire.Frame) throws -> CVPixelBuffer? {
        let time = CMTime(value: Int64(clamping: frame.sequence), timescale: 30)
        let sample = try sampleBuffer(bytes: Wire.lengthPrefixed(frame.bytes), format: format, time: time)
        let gate = DispatchSemaphore(value: 0)
        var decoded: CVPixelBuffer?
        var error: OSStatus = noErr
        var info = VTDecodeInfoFlags()
        try check(VTDecompressionSessionDecodeFrame(session, sampleBuffer: sample,
            flags: [], infoFlagsOut: &info) { status, _, result, _, _ in
                decoded = result
                error = status
                gate.signal()
            }, "Decode video")
        if info.contains(.frameDropped) { return nil }
        guard gate.wait(timeout: .now() + .milliseconds(500)) == .success else {
            throw Wire.Failure("The hardware decoder stopped producing frames")
        }
        try check(error, "Decode video output")
        return decoded
    }
}

struct EncodedVideo {
    let key: Bool
    let bytes: Data
    let configuration: Data?

    init(_ sample: CMSampleBuffer, codec: Wire.Codec) throws {
        guard let buffer = CMSampleBufferGetDataBuffer(sample),
              let format = CMSampleBufferGetFormatDescription(sample) else {
            throw Wire.Failure("Missing encoded video data")
        }
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
            as? [[String: Any]]
        key = (attachments?.first?[kCMSampleAttachmentKey_NotSync as String] as? Bool) != true
        let length = CMBlockBufferGetDataLength(buffer)
        guard length > 0, length + Wire.frameHeader < Wire.maxPacket else {
            throw Wire.Failure("Encoded video access unit exceeds its limit")
        }
        var data = Data(count: length)
        try data.withUnsafeMutableBytes { out in
            guard let address = out.baseAddress else { throw Wire.Failure("Empty encoded frame") }
            try check(CMBlockBufferCopyDataBytes(buffer, atOffset: 0, dataLength: length,
                                                destination: address), "Read encoded data")
        }
        bytes = try Wire.annexB(data)
        configuration = key ? try Self.parameterSets(format, codec: codec) : nil
    }

    private static func parameterSets(_ format: CMVideoFormatDescription, codec: Wire.Codec) throws -> Data {
        var config = Data()
        let count = codec == .hevc ? 3 : 2
        for index in 0..<count {
            var address: UnsafePointer<UInt8>?
            var size = 0
            var length: Int32 = 0
            let status: OSStatus
            if codec == .hevc {
                status = CMVideoFormatDescriptionGetHEVCParameterSetAtIndex(format,
                    parameterSetIndex: index, parameterSetPointerOut: &address, parameterSetSizeOut: &size,
                    parameterSetCountOut: nil, nalUnitHeaderLengthOut: &length)
            } else {
                status = CMVideoFormatDescriptionGetH264ParameterSetAtIndex(format,
                    parameterSetIndex: index, parameterSetPointerOut: &address, parameterSetSizeOut: &size,
                    parameterSetCountOut: nil, nalUnitHeaderLengthOut: &length)
            }
            try check(status, "Read encoded parameter set")
            guard let address, size > 0, length == 4 else { throw Wire.Failure("Unsupported video NAL format") }
            config.append(contentsOf: [0, 0, 0, 1])
            config.append(address, count: size)
        }
        return config
    }
}

final class VideoEncoder {
    private let session: VTCompressionSession
    private let spec: Wire.Start

    init(_ spec: Wire.Start) throws {
        self.spec = spec
        var created: VTCompressionSession?
        let configuration = [kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder: true] as CFDictionary
        try check(VTCompressionSessionCreate(allocator: kCFAllocatorDefault, width: Int32(spec.outputWidth),
            height: Int32(spec.outputHeight), codecType: spec.codec.mediaType,
            encoderSpecification: configuration, imageBufferAttributes: nil, compressedDataAllocator: nil,
            outputCallback: nil, refcon: nil, compressionSessionOut: &created), "Start hardware encoder")
        guard let created else { throw Wire.Failure("Missing hardware encoder") }
        session = created
        try check(VTSessionSetProperty(session, key: kVTCompressionPropertyKey_RealTime,
                                      value: kCFBooleanTrue), "Set live encoding")
        try check(VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AllowFrameReordering,
                                      value: kCFBooleanFalse), "Disable frame reordering")
        try check(VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate,
                                      value: NSNumber(value: spec.bitrate)), "Set return bitrate")
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxFrameDelayCount, value: NSNumber(value: 0))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: NSNumber(value: spec.fps))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: NSNumber(value: spec.fps))
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ProfileLevel,
            value: spec.codec == .hevc ? kVTProfileLevel_HEVC_Main_AutoLevel : kVTProfileLevel_H264_Main_AutoLevel)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ColorPrimaries,
                             value: kCVImageBufferColorPrimaries_ITU_R_709_2)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_TransferFunction,
                             value: kCVImageBufferTransferFunction_ITU_R_709_2)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_YCbCrMatrix,
                             value: kCVImageBufferYCbCrMatrix_ITU_R_709_2)
        try check(VTCompressionSessionPrepareToEncodeFrames(session), "Prepare hardware encoder")
    }

    deinit { VTCompressionSessionInvalidate(session) }

    func encode(_ image: CVPixelBuffer, frame: Wire.Frame, first: Bool) throws -> EncodedVideo? {
        let gate = DispatchSemaphore(value: 0)
        var output: CMSampleBuffer?
        var error: OSStatus = noErr
        let duration = CMTime(value: 1, timescale: Int32(spec.fps))
        let time = CMTime(value: Int64(clamping: frame.sequence), timescale: Int32(spec.fps))
        let properties = first ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil
        try check(VTCompressionSessionEncodeFrame(session, imageBuffer: image, presentationTimeStamp: time,
            duration: duration, frameProperties: properties, infoFlagsOut: nil) { status, _, sample in
                output = sample
                error = status
                gate.signal()
            }, "Encode return video")
        guard gate.wait(timeout: .now() + .milliseconds(500)) == .success else {
            throw Wire.Failure("The hardware encoder stopped producing frames")
        }
        try check(error, "Encode video output")
        return try output.map { try EncodedVideo($0, codec: spec.codec) }
    }
}
