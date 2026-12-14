import Foundation
import HongguoWire
import XCTest

final class WireTests: XCTestCase {
    func testParameterSetsAreCompleteAndOrdered() throws {
        let avc = Data([0,0,1,0x68,2,0,0,0,1,0x67,3,0,0,1,0x06,4])
        XCTAssertEqual(try Wire.parameterSets(avc, codec: .avc), [Data([0x67,3]), Data([0x68,2])])
        let hevc = Data([0,0,1,0x42,1,2,0,0,0,1,0x44,1,3,0,0,1,0x40,1,1])
        XCTAssertEqual(try Wire.parameterSets(hevc, codec: .hevc),
                       [Data([0x40,1,1]), Data([0x42,1,2]), Data([0x44,1,3])])
        let repeatedSPS = Data([0,0,1,0x67,2,0,0,1,0x67,3])
        XCTAssertThrowsError(try Wire.parameterSets(repeatedSPS, codec: .avc))
        XCTAssertThrowsError(try Wire.parameterSets(hevc.dropLast(1), codec: .hevc))
        XCTAssertThrowsError(try Wire.parameterSets(avc, codec: .hevc))
    }

    func testRejectsTruncatedNALsAndOverLimitPackets() throws {
        for data in [Data(), Data([0,0,1]), Data([1,0,0,1,7]), Data([0,0,1,0,0,1,7])] {
            XCTAssertThrowsError(try Wire.annexUnits(data))
        }
        XCTAssertThrowsError(try Wire.annexB(Data([0,0,0,0,0])))
        XCTAssertThrowsError(try Wire.packet(.config, Data(count: Wire.maxControl)))
        XCTAssertThrowsError(try Wire.packet(.frame, Data(count: Wire.maxPacket)))
        XCTAssertEqual(try Wire.packet(.ready), Data([0,0,0,1,4]))
        let slice = Data([7,8,0,0,0,2,0x67,2]).dropFirst(2)
        XCTAssertEqual(try Wire.annexB(slice), Data([0,0,0,1,0x67,2]))
    }

    func testFrameMetadataMustBeCompleteAndWellFormed() throws {
        var data = Data([0xff])
        data.appendBigEndian(UInt64(1))
        data.appendBigEndian(UInt64(0))
        data.appendBigEndian(UInt64(41))
        data.append(contentsOf: [1, 0, 0x65])
        XCTAssertEqual(try Wire.Frame(data.dropFirst()).captureNs, 41)
        XCTAssertThrowsError(try Wire.Frame(data.dropFirst().dropLast()))
        data[25] = 2
        XCTAssertThrowsError(try Wire.Frame(data.dropFirst()))
        data[25] = 1
        data[24] = 0
        XCTAssertThrowsError(try Wire.Frame(data.dropFirst()))
    }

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
        XCTAssertEqual(try Wire.Start(payload(2048, fps: 30)).inputWidth, 2048)
        XCTAssertThrowsError(try Wire.Start(payload(2050, fps: 30)))
        var tooManyPixels = Data()
        for value in [UInt32(2), 1, 1440, 1920, 1080, 1920, 30, 24_000_000] {
            tooManyPixels.appendBigEndian(value)
        }
        XCTAssertThrowsError(try Wire.Start(tooManyPixels))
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
