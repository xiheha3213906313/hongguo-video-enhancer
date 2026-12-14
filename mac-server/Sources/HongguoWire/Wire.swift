import Foundation

public enum Wire {
    public static let magic = Data([0x48, 0x47, 0x53, 0x52, 1])
    public static let maxPacket = 4 * 1024 * 1024
    public static let maxControl = 64 * 1024
    public static let frameHeader = 26

    public enum Kind: UInt8 {
        case start = 1, config, frame, ready, error
    }

    public enum Codec: UInt32 {
        case avc = 1, hevc
    }

    public enum Model: UInt32 {
        case rtx = 1, apple, passthrough, automatic
        case rtxMedium = 5, rtxHigh, rtxUltra

        public var label: String {
            switch self {
            case .rtx: "NVIDIA RTX VSR 1.8.2 · High Bitrate Low（Mode 16）· Mac"
            case .apple: "Apple VideoToolbox 低延迟超分 · Mac"
            case .passthrough: "直通 · Mac"
            case .automatic: "自动选择远程模型"
            case .rtxMedium: "NVIDIA RTX VSR Medium（Mode 2）"
            case .rtxHigh: "NVIDIA RTX VSR High（Mode 3）"
            case .rtxUltra: "NVIDIA RTX VSR Ultra（Mode 4）"
            }
        }
    }

    public struct Failure: LocalizedError {
        public let errorDescription: String?
        public init(_ message: String) { errorDescription = message }
    }

    public struct Start {
        public let codec: Codec
        public let model: Model
        public let inputWidth: Int
        public let inputHeight: Int
        public let outputWidth: Int
        public let outputHeight: Int
        public let fps: Int
        public let bitrate: Int

        public init(_ bytes: Data) throws {
            guard bytes.count == 32, let codec = Codec(rawValue: bytes.u32(0)),
                  let model = Model(rawValue: bytes.u32(4)) else {
                throw Failure("Invalid stream configuration")
            }
            self.codec = codec
            self.model = model
            inputWidth = Int(bytes.u32(8))
            inputHeight = Int(bytes.u32(12))
            outputWidth = Int(bytes.u32(16))
            outputHeight = Int(bytes.u32(20))
            fps = Int(bytes.u32(24))
            bitrate = Int(bytes.u32(28))
            guard [inputWidth, inputHeight, outputWidth, outputHeight].allSatisfy({
                (2...4096).contains($0) && $0.isMultiple(of: 2)
            }), max(inputWidth, inputHeight) <= 2048, inputWidth * inputHeight <= 1920 * 1080,
            outputWidth * outputHeight <= 3840 * 2160,
            (10...30).contains(fps), (1_000_000...64_000_000).contains(bitrate) else {
                throw Failure("Stream dimensions, rate or bitrate are out of range")
            }
        }
    }

    public struct Frame {
        public let sequence: UInt64
        public let pts: UInt64
        public let captureNs: UInt64
        public let key: Bool
        public let model: UInt8
        public let bytes: Data

        public init(_ payload: Data) throws {
            guard payload.count > Wire.frameHeader, payload[payload.startIndex + 24] <= 1,
                  payload.u64(0) > 0, payload.u64(16) > 0 else {
                throw Failure("Invalid video frame")
            }
            sequence = payload.u64(0)
            pts = payload.u64(8)
            captureNs = payload.u64(16)
            key = payload[payload.startIndex + 24] == 1
            model = payload[payload.startIndex + 25]
            bytes = Data(payload.dropFirst(Wire.frameHeader))
        }

        public func replacingVideo(_ video: Data, key: Bool, model: Model) -> Data {
            var result = Data()
            result.appendBigEndian(sequence)
            result.appendBigEndian(pts)
            result.appendBigEndian(captureNs)
            result.append(key ? 1 : 0)
            result.append(UInt8(model.rawValue))
            result.append(video)
            return result
        }
    }

    public static func packet(_ kind: Kind, _ payload: Data = Data()) throws -> Data {
        let limit = kind == .frame ? maxPacket : maxControl
        guard payload.count < limit else { throw Failure("Stream packet exceeds its limit") }
        var result = Data()
        result.appendBigEndian(UInt32(payload.count + 1))
        result.append(kind.rawValue)
        result.append(payload)
        return result
    }

    public static func annexUnits(_ input: Data) throws -> [Data] {
        let bytes = [UInt8](input)
        var previous: Int?
        var units: [Data] = []
        var i = 0
        while i + 2 < bytes.count {
            let prefix: Int
            if bytes[i] == 0 && bytes[i + 1] == 0 && bytes[i + 2] == 1 {
                prefix = 3
            } else if i + 3 < bytes.count && bytes[i] == 0 && bytes[i + 1] == 0
                        && bytes[i + 2] == 0 && bytes[i + 3] == 1 {
                prefix = 4
            } else {
                i += 1
                continue
            }
            if let start = previous {
                guard start < i else { throw Failure("Empty video NAL") }
                units.append(Data(bytes[start..<i]))
            } else if i != 0 {
                throw Failure("Unexpected bytes before video NAL")
            }
            i += prefix
            previous = i
        }
        guard let start = previous, start < bytes.count else { throw Failure("Missing video NAL") }
        units.append(Data(bytes[start...]))
        return units
    }

    public static func parameterSets(_ parameters: Data, codec: Codec) throws -> [Data] {
        let required: [UInt8] = codec == .hevc ? [32, 33, 34] : [7, 8]
        var sets: [UInt8: Data] = [:]
        for unit in try annexUnits(parameters) {
            guard let first = unit.first, first & 0x80 == 0,
                  unit.count > (codec == .hevc ? 2 : 1) else {
                throw Failure("Invalid codec parameter NAL")
            }
            let type = codec == .hevc ? (first >> 1) & 63 : first & 31
            if required.contains(type) { sets[type] = unit }
        }
        return try required.map { type in
            guard let set = sets[type] else { throw Failure("Missing codec parameter set \(type)") }
            return set
        }
    }

    public static func lengthPrefixed(_ annexB: Data) throws -> Data {
        var result = Data()
        for unit in try annexUnits(annexB) {
            result.appendBigEndian(UInt32(unit.count))
            result.append(unit)
        }
        return result
    }

    public static func annexB(_ lengthPrefixed: Data) throws -> Data {
        var result = Data(lengthPrefixed)
        var offset = 0
        while offset + 4 < result.count {
            let count = Int(result.u32(offset))
            guard count > 0, count <= result.count - offset - 4 else {
                throw Failure("Invalid NAL length")
            }
            result.replaceSubrange(offset..<(offset + 4), with: [0, 0, 0, 1])
            offset += count + 4
        }
        guard offset > 0, offset == result.count else { throw Failure("Incomplete video access unit") }
        return result
    }
}

public extension Data {
    func u32(_ offset: Int) -> UInt32 {
        let start = startIndex + offset
        return self[start..<(start + 4)].reduce(0) { ($0 << 8) | UInt32($1) }
    }

    func u64(_ offset: Int) -> UInt64 {
        let start = startIndex + offset
        return self[start..<(start + 8)].reduce(0) { ($0 << 8) | UInt64($1) }
    }

    mutating func appendBigEndian<T: FixedWidthInteger>(_ value: T) {
        var encoded = value.bigEndian
        Swift.withUnsafeBytes(of: &encoded) { append(contentsOf: $0) }
    }
}
