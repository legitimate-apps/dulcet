import Foundation
import Testing
@testable import DulcetKit

struct FLACIndexTests {
    private func metadata(block: Int = 4096, rate: Int = 44100, bits: Int = 16,
                          channels: Int = 2, table: [UInt8]? = nil) -> [UInt8] {
        let word = [UInt8(block >> 8), UInt8(block & 255)]
        var result: [UInt8] = [102,76,97,67,table == nil ? 128 : 0,0,0,34]
        result += word + word
        result += Array(repeating: 0, count: 6)
        var format = UInt64(rate) << 44
        format |= UInt64(channels-1) << 41
        format |= UInt64(bits-1) << 36
        format |= UInt64(block*5000)
        result += withUnsafeBytes(of: format.bigEndian) { Array($0) }
        result += Array(repeating: 0, count: 16)
        if let table {
            result += [131,0,0,UInt8(table.count)]
            result += table
        }
        return result
    }

    @Test func malformedMetadata() throws {
        var bytes = metadata()
        for n in 0..<bytes.count {
            #expect(FLACIndex(Array(bytes.prefix(n)), length: 99999) == nil)
        }
        bytes[11] ^= 1
        #expect(FLACIndex(bytes, length: 99999) == nil)
        bytes = metadata()
        bytes[21] &= 240
        bytes.replaceSubrange(22..<26, with: [0,0,0,0])
        #expect(FLACIndex(bytes, length: 99999) == nil)
        for size in [17,18,36] {
            let garbage = metadata(table: Array(repeating: 255, count: size))
            let index = try #require(FLACIndex(garbage, length: 99999))
            #expect(index.points.count == 1)
            #expect(index.audio == garbage.count)
        }
        var table = [UInt8](repeating: 0, count: 18)
        table[6] = 16
        table[15] = 19
        table[16] = 16
        let index = try #require(FLACIndex(metadata(table: table), length: 99999))
        #expect(index.points.last?.offset == 83)
        #expect(index.points.last?.frame == 1)
    }

    @Test(arguments: [4096,4608,1152])
    func frameChecks(block: Int) throws {
        for (rate,bits,channels) in [(44100,16,2),(48000,24,1),(96000,24,2)] {
            let bytes = metadata(block: block, rate: rate, bits: bits, channels: channels)
            let index = try #require(FLACIndex(bytes, length: 99999))
            #expect(index.pitch >= block * channels * bits / 8)
            let size = UInt8(try #require(FLACIndex.blocks.firstIndex(of: block))) << 4
            func packet(_ number: UInt8) -> [UInt8] {
                var b: [UInt8] = [255,248,size,UInt8(channels-1)<<4,number]
                b.append(UInt8(FLACIndex.crc(b, width: 8, polynomial: 7)))
                b += [0,255,248,0,1]
                let check = FLACIndex.crc(b, width: 16, polynomial: 0x8005)
                return b + [UInt8(check >> 8),UInt8(check & 255)]
            }
            let valid = packet(1) + packet(2)
            #expect(index.find(valid, offset: 99)?.frame == 1)
            for byte in [1,5,8,12] {
                var bad = valid
                bad[byte] ^= 1
                #expect(index.find(bad, offset: 99) == nil)
            }
        }
    }
}
