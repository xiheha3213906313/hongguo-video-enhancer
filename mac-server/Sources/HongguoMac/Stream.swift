import CoreMedia
import CoreVideo
import Foundation
import HongguoWire

private func waitFor<T>(timeout: Double = 2, _ work: @escaping () async throws -> T) throws -> T {
    let done = DispatchSemaphore(value: 0)
    var result: Result<T, Error>?
    let task = Task {
        do { result = .success(try await work()) }
        catch { result = .failure(error) }
        done.signal()
    }
    guard done.wait(timeout: .now() + timeout) == .success, let result else {
        task.cancel()
        throw Wire.Failure("GPU processing exceeded its deadline")
    }
    return try result.get()
}

final class Stream {
    private let socket: Socket
    private let models: Models
    private let update: (String) -> Void
    private let inferQueue = DispatchQueue(label: "Hongguo.Inference", qos: .userInitiated)
    private let encodeQueue = DispatchQueue(label: "Hongguo.Encoder", qos: .userInitiated)
    private let slots = DispatchSemaphore(value: 4)
    private let pending = DispatchGroup()
    private let state = NSLock()
    private var aborted = false
    private var first = true
    private var lastReport = DispatchTime.now().uptimeNanoseconds
    private var count = 0
    private var totalDecode = 0.0
    private var inferenceTimes: [Double] = []
    private var skipped = 0
    private var totalEncode = 0.0

    init(_ socket: Socket, models: Models, update: @escaping (String) -> Void) {
        self.socket = socket
        self.models = models
        self.update = update
    }

    func run() throws {
        let (kind, config) = try socket.packet()
        guard kind == .start else { throw Wire.Failure("Expected stream configuration") }
        let spec = try Wire.Start(config)
        let inference: Inference
        do {
            inference = try warm(spec)
        } catch {
            guard spec.model == .automatic else { throw error }
            inference = try warm(spec, model: .apple)
        }
        let encoder = try VideoEncoder(spec)
        try socket.send(Wire.packet(.ready))
        defer {
            state.withLock { aborted = true }
            pending.wait()
        }
        var decoder: VideoDecoder?
        var lastSequence: UInt64 = 0
        while !isAborted {
            let (kind, payload) = try socket.packet()
            if kind == .config {
                guard decoder == nil else { throw Wire.Failure("Unexpected decoder configuration change") }
                decoder = try VideoDecoder(spec: spec, parameters: payload)
                continue
            }
            guard kind == .frame, let decoder else { throw Wire.Failure("Expected configured video frames") }
            let frame = try Wire.Frame(payload)
            guard frame.model == 0, frame.sequence > lastSequence, lastSequence > 0 || frame.key else {
                throw Wire.Failure("Invalid upload frame sequence")
            }
            lastSequence = frame.sequence
            let start = DispatchTime.now().uptimeNanoseconds
            guard let decoded = try decoder.decode(frame) else {
                state.withLock { skipped += 1 }
                continue
            }
            // The decoder has consumed the reference frame. If the enhancement
            // pipeline is full, this decoded image can be skipped safely.
            guard slots.wait(timeout: .now()) == .success else {
                state.withLock { skipped += 1 }
                continue
            }
            let decodeMs = milliseconds(since: start)
            pending.enter()
            submit(decoded, frame: frame, decodeMs: decodeMs, inference: inference, encoder: encoder, spec: spec)
        }
    }

    private func warm(_ spec: Wire.Start, model: Wire.Model? = nil) throws -> Inference {
        let inference = try Inference(spec, models: models, model: model)
        update("准备 · \(inference.model.label)")
        try waitFor(timeout: 11) { try await inference.warm(spec) }
        return inference
    }

    private var isAborted: Bool { state.withLock { aborted } }

    private func submit(_ image: CVPixelBuffer, frame: Wire.Frame, decodeMs: Double,
                        inference: Inference, encoder: VideoEncoder, spec: Wire.Start) {
        inferQueue.async { [self] in
            var staged = false
            defer { if !staged { finish() } }
            guard !isAborted else { return }
            do {
                let start = DispatchTime.now().uptimeNanoseconds
                let time = CMTime(value: Int64(clamping: frame.sequence), timescale: Int32(spec.fps))
                let enhanced = try waitFor { try await inference.process(image, time: time) }
                let inferenceMs = milliseconds(since: start)
                encodeQueue.async { [self] in
                    defer { finish() }
                    guard !isAborted else { return }
                    do {
                        let start = DispatchTime.now().uptimeNanoseconds
                        guard let encoded = try encoder.encode(enhanced, frame: frame, first: first) else { return }
                        if first {
                            guard let configuration = encoded.configuration else {
                                throw Wire.Failure("Initial return frame was not a keyframe")
                            }
                            try socket.send(Wire.packet(.config, configuration))
                            first = false
                        }
                        let encodeMs = milliseconds(since: start)
                        try socket.send(Wire.packet(.frame,
                            frame.replacingVideo(encoded.bytes, key: encoded.key, model: inference.model)))
                        report(inference.model, spec: spec, decode: decodeMs, inference: inferenceMs, encode: encodeMs)
                    } catch { abort(error) }
                }
                staged = true
            } catch { abort(error) }
        }
    }

    private func abort(_ error: Error) {
        let report = state.withLock {
            if aborted { return false }
            aborted = true
            return true
        }
        if report {
            update("处理失败 · \(error.localizedDescription)")
            socket.close()
        }
    }

    private func finish() {
        slots.signal()
        pending.leave()
    }

    private func report(_ model: Wire.Model, spec: Wire.Start, decode: Double, inference: Double, encode: Double) {
        count += 1
        totalDecode += decode
        inferenceTimes.append(inference)
        totalEncode += encode
        let now = DispatchTime.now().uptimeNanoseconds
        let seconds = Double(now - lastReport) / 1_000_000_000
        if seconds >= 3 {
            let p95 = inferenceTimes.sorted()[Int(ceil(Double(inferenceTimes.count) * 0.95)) - 1]
            let dropped = state.withLock { skipped }
            let stats = String(format: "%.1f fps · 解码 %.1f ms · 超分 P95 %.1f ms · 编码 %.1f ms · 跳帧 %d",
                Double(count) / seconds, totalDecode / Double(count), p95, totalEncode / Double(count), dropped)
            update("\(model.label) · \(spec.inputWidth)×\(spec.inputHeight) → "
                + "\(spec.outputWidth)×\(spec.outputHeight) · \(stats)")
            lastReport = now
            count = 0
            totalDecode = 0
            inferenceTimes.removeAll(keepingCapacity: true)
            totalEncode = 0
        }
    }
}

func milliseconds(since start: UInt64) -> Double {
    Double(DispatchTime.now().uptimeNanoseconds - start) / 1_000_000
}
