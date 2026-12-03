import AppKit
import AVFoundation
import CoreMedia
import CoreVideo
import Foundation
import HongguoWire

private struct Options {
    let values: [String: String]
    let flags: Set<String>

    init(_ arguments: [String]) throws {
        var values: [String: String] = [:]
        var flags: Set<String> = []
        var iterator = arguments.makeIterator()
        let named = ["--listen", "--port", "--identity", "--secret-file", "--weights", "--weights-sha256",
                     "--vsr-model-dir", "--benchmark", "--model", "--frames"]
        while let key = iterator.next() {
            if ["--bonjour", "--headless", "--help"].contains(key) { flags.insert(key) }
            else if named.contains(key), let value = iterator.next(), !value.hasPrefix("--"), values[key] == nil {
                values[key] = value
            } else {
                throw Wire.Failure("Invalid argument \(key)")
            }
        }
        self.values = values
        self.flags = flags
    }
}

@MainActor
private final class StatusMenu: NSObject {
    private let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
    private let line = NSMenuItem(title: "启动中", action: nil, keyEquivalent: "")

    override init() {
        super.init()
        item.button?.title = "红果 VSR"
        let menu = NSMenu()
        menu.addItem(line)
        menu.addItem(.separator())
        menu.addItem(withTitle: "退出红果 VSR", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        item.menu = menu
    }

    func update(_ message: String) { line.title = message }
}

@main
struct HongguoMacMain {
    @MainActor static func main() async {
        do {
            let options = try Options(Array(CommandLine.arguments.dropFirst()))
            if options.flags.contains("--help") {
                print("""
                    HongguoMac --identity FILE --secret-file FILE [--listen HOST|all] [--port 45678]
                               [--bonjour] [--headless] [--weights FILE --weights-sha256 HEX]
                               [--vsr-model-dir DIRECTORY]
                    HongguoMac --benchmark CLIP --model rtx|rtx-medium|rtx-high|rtx-ultra|apple|direct
                               [--frames N] [weights options]
                    """)
                return
            }
            let models = Models(weights: options.values["--weights"].map { URL(fileURLWithPath: $0) },
                                fingerprint: options.values["--weights-sha256"]?.lowercased(),
                                standardDirectory: options.values["--vsr-model-dir"].map { URL(fileURLWithPath: $0) })
            if let path = options.values["--benchmark"] {
                try await benchmark(path, options: options, models: models)
                return
            }
            guard let file = options.values["--identity"], let secretFile = options.values["--secret-file"],
                  let port = UInt16(options.values["--port"] ?? "45678"), port != 0 else {
                throw Wire.Failure("Supply --identity, --secret-file and a valid port. Run --help for options.")
            }
            let tls = try ServerIdentity(path: file,
                password: ProcessInfo.processInfo.environment["HONGGUO_PKCS12_PASSWORD"] ?? "")
            let secret = try readSecret(secretFile)
            let host = options.values["--listen"] ?? "127.0.0.1"
            let headless = options.flags.contains("--headless")
            let app = NSApplication.shared
            app.setActivationPolicy(.accessory)
            let menu = headless ? nil : StatusMenu()
            let update: (String) -> Void = { message in
                print(message)
                DispatchQueue.main.async { menu?.update(message) }
            }
            let transport = try Transport(host: host, port: port,
                advertise: options.flags.contains("--bonjour"), identity: tls, secret: secret, update: update) { socket in
                    try Stream(socket, models: models, update: update).run()
                }
            print("地址 \(host)  端口 \(port)  证书 SHA-256 \(tls.fingerprint)")
            transport.start()
            withExtendedLifetime(transport) { app.run() }
        } catch {
            fputs("\(error.localizedDescription)\n", stderr)
            exit(EXIT_FAILURE)
        }
    }

    private static func readSecret(_ path: String) throws -> Data {
        let raw = try String(contentsOfFile: path, encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines)
        let bytes = Array(raw.utf8)
        guard bytes.count == 64 else { throw Wire.Failure("Pairing secret must contain 64 hex digits") }
        var result = Data()
        for i in stride(from: 0, to: bytes.count, by: 2) {
            guard let value = UInt8(String(decoding: bytes[i..<(i + 2)], as: UTF8.self), radix: 16) else {
                throw Wire.Failure("Pairing secret contains invalid hex")
            }
            result.append(value)
        }
        return result
    }

    private static func benchmark(_ path: String, options: Options, models: Models) async throws {
        let model: Wire.Model
        switch options.values["--model"] ?? "rtx" {
        case "rtx": model = .rtx
        case "rtx-medium": model = .rtxMedium
        case "rtx-high": model = .rtxHigh
        case "rtx-ultra": model = .rtxUltra
        case "apple": model = .apple
        case "direct": model = .passthrough
        default: throw Wire.Failure("Unknown benchmark model")
        }
        guard let limit = Int(options.values["--frames"] ?? "300"), limit > 0 else {
            throw Wire.Failure("Invalid benchmark frame limit")
        }
        let asset = AVURLAsset(url: URL(fileURLWithPath: path))
        guard let track = try await asset.loadTracks(withMediaType: .video).first else {
            throw Wire.Failure("No video track")
        }
        let reader = try AVAssetReader(asset: asset)
        let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferMetalCompatibilityKey as String: true,
            kCVPixelBufferIOSurfacePropertiesKey as String: [String: Any]()
        ])
        output.alwaysCopiesSampleData = false
        guard reader.canAdd(output) else { throw Wire.Failure("Benchmark video is unsupported") }
        reader.add(output)
        guard reader.startReading(), let first = output.copyNextSampleBuffer(),
              let initial = CMSampleBufferGetImageBuffer(first) else {
            throw reader.error ?? Wire.Failure("No decoded benchmark frames")
        }
        let width = CVPixelBufferGetWidth(initial)
        let height = CVPixelBufferGetHeight(initial)
        let rate = try await track.load(.nominalFrameRate)
        let fps = rate.isFinite && rate > 0 ? UInt32(max(10, min(30, rate.rounded()))) : 30
        var config = Data()
        for value in [Wire.Codec.hevc.rawValue, model.rawValue, UInt32(width), UInt32(height),
                      UInt32(width * 2), UInt32(height * 2), fps, 24_000_000] {
            config.appendBigEndian(value)
        }
        let spec = try Wire.Start(config)
        let inference = try Inference(spec, models: models)
        let encoder = try VideoEncoder(spec)
        try await inference.warm(spec)
        var sample: CMSampleBuffer? = first
        var delays: [Double] = []
        var inferenceDelays: [Double] = []
        var encoded = 0
        let start = DispatchTime.now().uptimeNanoseconds
        while let current = sample, let pixel = CMSampleBufferGetImageBuffer(current), delays.count < limit {
            let began = DispatchTime.now().uptimeNanoseconds
            let time = CMSampleBufferGetPresentationTimeStamp(current)
            let enhanced = try await inference.process(pixel, time: time)
            inferenceDelays.append(milliseconds(since: began))
            var metadata = Data()
            metadata.appendBigEndian(UInt64(delays.count + 1))
            metadata.appendBigEndian(UInt64(0))
            metadata.appendBigEndian(began)
            metadata.append(contentsOf: [0, 0, 1])
            if try encoder.encode(enhanced, frame: Wire.Frame(metadata), first: encoded == 0) != nil { encoded += 1 }
            delays.append(milliseconds(since: began))
            sample = output.copyNextSampleBuffer()
        }
        if let error = reader.error { throw error }
        let throughput = Double(encoded) * 1000 / max(1, milliseconds(since: start))
        func percentile(_ samples: [Double], _ fraction: Double) -> Double {
            let sorted = samples.sorted()
            return sorted[max(0, Int(ceil(Double(sorted.count) * fraction)) - 1)]
        }
        print("\(inference.model.label) · \(width)×\(height) → \(width * 2)×\(height * 2) · \(encoded)/\(delays.count) frames")
        print(String(format: "serial %.2f fps · inference p50 %.2f ms / p95 %.2f ms · processing p95 %.2f ms",
                     throughput, percentile(inferenceDelays, 0.50), percentile(inferenceDelays, 0.95),
                     percentile(delays, 0.95)))
    }
}
