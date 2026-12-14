import CryptoKit
import Foundation
import HongguoWire
import Network
import Security

final class Socket {
    private let connection: NWConnection
    private static let callbacks = DispatchQueue(label: "Hongguo.Network", qos: .userInitiated,
                                                 attributes: .concurrent)

    init(_ connection: NWConnection) {
        self.connection = connection
        connection.start(queue: Self.callbacks)
    }

    func close() { connection.cancel() }

    func read(_ count: Int, timeout: Double? = 5) throws -> Data {
        if count == 0 { return Data() }
        let gate = DispatchSemaphore(value: 0)
        var result: Data?
        connection.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, _, _ in
            result = data.map { Data($0) }
            gate.signal()
        }
        let deadline = timeout.map { DispatchTime.now() + $0 } ?? .distantFuture
        guard gate.wait(timeout: deadline) == .success, let data = result, data.count == count else {
            close()
            throw Wire.Failure("Connection ended while receiving")
        }
        return data
    }

    func send(_ bytes: Data) throws {
        let gate = DispatchSemaphore(value: 0)
        var error: NWError?
        connection.send(content: bytes, completion: .contentProcessed {
            error = $0
            gate.signal()
        })
        if gate.wait(timeout: .now() + 2) == .timedOut {
            close()
            throw Wire.Failure("Connection exceeded its send deadline")
        }
        if let error { throw error }
    }

    func packet() throws -> (Wire.Kind, Data) {
        let length = Int(try read(4).u32(0))
        guard length > 0, length <= Wire.maxPacket,
              let type = Wire.Kind(rawValue: try read(1)[0]),
              type == .frame || length <= Wire.maxControl else {
            throw Wire.Failure("Invalid stream packet")
        }
        return (type, try read(length - 1))
    }
}

struct ServerIdentity {
    let identity: SecIdentity
    let fingerprint: String

    init(path: String, password: String) throws {
        let data = try Data(contentsOf: URL(fileURLWithPath: path))
        var imported: CFArray?
        let status = SecPKCS12Import(data as CFData, [kSecImportExportPassphrase as String: password] as CFDictionary,
                                     &imported)
        guard status == errSecSuccess, let item = (imported as? [[String: Any]])?.first,
              let value = item[kSecImportItemIdentity as String] else {
            throw Wire.Failure("Could not import TLS identity (\(status))")
        }
        let identity = value as! SecIdentity
        var cert: SecCertificate?
        guard SecIdentityCopyCertificate(identity, &cert) == errSecSuccess, let cert else {
            throw Wire.Failure("TLS identity has no certificate")
        }
        self.identity = identity
        fingerprint = SHA256.hash(data: SecCertificateCopyData(cert) as Data)
            .map { String(format: "%02x", $0) }.joined()
    }
}

final class Transport {
    private let listener: NWListener
    private let secret: Data
    private let process: (Socket) throws -> Void
    private let update: (String) -> Void
    private let lock = NSLock()
    private let clients = DispatchSemaphore(value: 12)
    private var ticket: Data?
    private var ticketDeadline = DispatchTime.now()
    private var control: Socket?
    private var media: Socket?

    init(host: String, port: UInt16, advertise: Bool, identity: ServerIdentity, secret: Data,
         update: @escaping (String) -> Void, process: @escaping (Socket) throws -> Void) throws {
        self.secret = secret
        self.process = process
        self.update = update
        let tls = NWProtocolTLS.Options()
        guard let tlsIdentity = sec_identity_create(identity.identity) else {
            throw Wire.Failure("TLS identity is unavailable")
        }
        sec_protocol_options_set_local_identity(tls.securityProtocolOptions, tlsIdentity)
        sec_protocol_options_set_min_tls_protocol_version(tls.securityProtocolOptions, .TLSv12)
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        let parameters = NWParameters(tls: tls, tcp: tcp)
        guard let port = NWEndpoint.Port(rawValue: port) else { throw Wire.Failure("Invalid listener port") }
        if host == "all" {
            listener = try NWListener(using: parameters, on: port)
        } else {
            parameters.requiredLocalEndpoint = .hostPort(host: NWEndpoint.Host(host), port: port)
            listener = try NWListener(using: parameters)
        }
        if advertise {
            listener.service = NWListener.Service(name: "Hongguo VSR", type: "_hongguo-sr._tcp")
        }
    }

    func start() {
        listener.stateUpdateHandler = { [update] state in
            switch state {
            case .ready: update("等待手机配对")
            case .failed(let error): update("监听失败 · \(error.localizedDescription)")
            default: break
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            guard let self, self.clients.wait(timeout: .now()) == .success else {
                connection.cancel()
                return
            }
            DispatchQueue.global(qos: .userInitiated).async {
                defer { self.clients.signal() }
                self.handle(Socket(connection))
            }
        }
        listener.start(queue: DispatchQueue(label: "Hongguo.Listener"))
    }

    private func handle(_ socket: Socket) {
        defer { socket.close() }
        do {
            guard try socket.read(5) == Wire.magic else { return }
            switch try socket.read(1)[0] {
            case 1: try acceptControl(socket)
            case 2: try acceptMedia(socket)
            default: break
            }
        } catch {
            fputs("Connection: \(error.localizedDescription)\n", stderr)
        }
    }

    private func acceptControl(_ socket: Socket) throws {
        let provided = try socket.read(32)
        let difference = zip(provided, secret).reduce(UInt8(0)) { $0 | ($1.0 ^ $1.1) }
        guard difference == 0 else { return }
        var random = Data(count: 16)
        let status = random.withUnsafeMutableBytes { bytes in
            SecRandomCopyBytes(kSecRandomDefault, bytes.count, bytes.baseAddress!)
        }
        guard status == errSecSuccess else { throw Wire.Failure("Could not generate stream ticket") }
        let deadline = DispatchTime.now() + 10
        let accepted = lock.withLock {
            guard control == nil, media == nil else { return false }
            ticketDeadline = deadline
            control = socket
            ticket = random
            return true
        }
        guard accepted else { return }
        defer {
            lock.withLock {
                if control === socket {
                    control = nil
                    ticket = nil
                    media?.close()
                }
            }
        }
        try socket.send(random)
        // A paired client must claim its one-use ticket promptly. A stalled
        // control connection must not monopolize the single playback slot.
        DispatchQueue.global().asyncAfter(deadline: deadline) { [weak self, weak socket] in
            guard let self, let socket else { return }
            let expired = self.lock.withLock {
                guard self.control === socket, self.ticket != nil else { return false }
                self.ticket = nil
                self.control = nil
                return true
            }
            if expired { socket.close() }
        }
        _ = try socket.read(1, timeout: nil)
    }

    private func acceptMedia(_ socket: Socket) throws {
        let provided = try socket.read(16)
        let accepted = lock.withLock {
            guard control != nil, media == nil, ticket == provided,
                  DispatchTime.now() < ticketDeadline else { return false }
            ticket = nil
            media = socket
            return true
        }
        guard accepted else { return }
        defer {
            lock.withLock {
                if media === socket {
                    media = nil
                    control?.close()
                }
            }
            update("等待手机重连")
        }
        do {
            try process(socket)
        } catch {
            try? socket.send(Wire.packet(.error, Data(error.localizedDescription.utf8.prefix(200))))
            throw error
        }
    }
}
