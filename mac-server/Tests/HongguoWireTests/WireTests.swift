import Foundation
import HongguoWire
import XCTest

final class WireTests: XCTestCase {
    func testTranscodesAnnexBWithMixedPrefixes() throws {
        let annex = Data([0,0,1,0x67,0x11,0,0,0,1,0x68,0x22])
        let length = try Wire.lengthPrefixed(annex)
        XCTAssertEqual(length, Data([0,0,0,2,0x67,0x11,0,0,0,2,0x68,0x22]))
        XCTAssertEqual(try Wire.annexUnits(Wire.annexB(length)), try Wire.annexUnits(annex))
        XCTAssertThrowsError(try Wire.annexB(Data([0,0,0,8,0x67])))
    }

    func testStartRejectsOddSizesAndUnsupportedFrameRates() throws {
        func payload(_ width: UInt32, fps: UInt32) -> Data {
            var bytes = Data()
            for value in [2, 1, width, 960, 1080, 1920, fps, 24_000_000] { bytes.appendBigEndian(value) }
            return bytes
        }
        XCTAssertEqual(try Wire.Start(payload(540, fps: 30)).codec, .hevc)
        XCTAssertThrowsError(try Wire.Start(payload(541, fps: 30)))
        XCTAssertThrowsError(try Wire.Start(payload(540, fps: 60)))
    }

    func testStandardRtxSelectionsAreSharedWithTheRtxServer() throws {
        let tiers: [(UInt32, Wire.Model)] = [(5, .rtxMedium), (6, .rtxHigh), (7, .rtxUltra)]
        var upload = Data()
        upload.appendBigEndian(UInt64(1))
        upload.appendBigEndian(UInt64(0))
        upload.appendBigEndian(UInt64(123))
        upload.append(contentsOf: [1, 0, 0x44])
        let frame = try Wire.Frame(upload)
        for (id, model) in tiers {
            var start = Data()
            for field in [2, id, 540, 960, 1080, 1920, 30, 24_000_000] { start.appendBigEndian(field) }
            XCTAssertEqual(try Wire.Start(start).model, model)
            let returned = try Wire.Frame(frame.replacingVideo(Data([0x55]), key: true, model: model))
            XCTAssertEqual(returned.model, UInt8(id))
        }
    }

    func testReturnedFrameKeepsPhoneClockAndActualModel() throws {
        var metadata = Data()
        metadata.appendBigEndian(UInt64(4))
        metadata.appendBigEndian(UInt64(8765))
        metadata.appendBigEndian(UInt64(312_345_678))
        metadata.append(contentsOf: [1, 0, 0x44])
        let frame = try Wire.Frame(metadata)
        let returned = try Wire.Frame(frame.replacingVideo(Data([0x55]), key: false, model: .rtx))
        XCTAssertEqual(returned.sequence, frame.sequence)
        XCTAssertEqual(returned.pts, frame.pts)
        XCTAssertEqual(returned.captureNs, frame.captureNs)
        XCTAssertEqual(returned.model, 1)
        XCTAssertFalse(returned.key)
        XCTAssertEqual(returned.bytes, Data([0x55]))
    }
}
