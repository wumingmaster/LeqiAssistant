import CryptoKit
import Foundation

nonisolated struct TimelapseCleanupReceipt: Codable {
    struct Photo: Codable {
        let id: Int64
        let digest: String

        init(id: Int64, data: Data) {
            self.id = id
            digest = TimelapseCleanupReceipt.hex(SHA256.hash(data: data))
        }
    }

    let device: String
    let videoDigest: String
    var photos: [Photo]

    static func digest(of file: URL) async throws -> String {
        try await Task.detached(priority: .utility) {
            let handle = try FileHandle(forReadingFrom: file)
            defer { try? handle.close() }
            var hash = SHA256()
            while let chunk = try handle.read(upToCount: 1_048_576), !chunk.isEmpty {
                hash.update(data: chunk)
            }
            return hex(hash.finalize())
        }.value
    }

    private static func hex(_ digest: SHA256.Digest) -> String {
        digest.map { String(format: "%02x", $0) }.joined()
    }
}
