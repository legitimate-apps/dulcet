#if !os(tvOS)
import AVFoundation
import DulcetDSP
import Testing
@testable import DulcetKit

struct EqualizerTests {
    @Test
    func preferenceReopensByName() throws {
        let suite = UUID().uuidString
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        #expect(DulcetEQ.saved(in: defaults) == 0)
        #expect(DulcetEQ.label("Increase Treble") == "Treble Booster")
        #expect(DulcetEQ.label("Hip-Hop") == "Hip Hop")
        #expect(DulcetEQ.presets.suffix(3).map(\.name) == ["Treble Booster", "Treble Reducer", "Vocal Booster"])
        defaults.set("Jazz", forKey: DulcetEQ.key)
        let reopened = try #require(UserDefaults(suiteName: suite))
        let index = DulcetEQ.saved(in: reopened)
        try #require(index > 0)
        #expect(DulcetEQ.presets[index - 1].name == "Jazz")
    }

    @Test
    func attenuationCreditsSoundCheckAndBoundsTransients() throws {
        let count = Int32(DulcetEQ.presets.count)
        let plain = try #require(EQPrepare(44100, 1, 1, DulcetEQ.values, count))
        defer { EQDestroy(plain) }
        let leveled = try #require(EQPrepare(44100, 1, 0.5, DulcetEQ.values, count))
        defer { EQDestroy(leveled) }

        func process(_ input: [Float], _ index: Int32) -> [Float] {
            var samples = input
            samples.withUnsafeMutableBytes { bytes in
                let buffer = AudioBuffer(mNumberChannels: 1, mDataByteSize: UInt32(bytes.count),
                                         mData: bytes.baseAddress)
                var list = AudioBufferList(mNumberBuffers: 1, mBuffers: buffer)
                EQProcess(plain, index, &list, Int32(input.count))
            }
            return samples
        }
        let silence = [Float](repeating: 0, count: 22050)
        for index in 1...count {
            #expect(abs(EQScale(leveled, index) - min(1, 2 * EQScale(plain, index))) < 0.000001)
            _ = process(silence, index)
            var impulse = silence
            impulse[0] = 1
            let response = process(impulse, index)
            // Align every impulse contribution at the last sample.
            let worst = response.reversed().map { $0 < 0 ? Float(-1) : Float(1) }
            let result = process(worst, index)
            #expect(result.allSatisfy { abs($0) <= 0.988554 })
            #expect(abs((result.last ?? 0) - 0.9885531) < 0.000001)
        }
    }

    @Test
    func limiterLinksStereoAndReleasesInOneTenthSecond() throws {
        let render = try #require(EQPrepare(44100, 2, 1, DulcetEQ.values, Int32(DulcetEQ.presets.count)))
        defer { EQDestroy(render) }
        var samples = [Float](repeating: 0.25, count: 2 * 9000)
        let peak = 2 * 3000
        samples[peak + 1] = -2
        samples.withUnsafeMutableBytes { bytes in
            let buffer = AudioBuffer(mNumberChannels: 2, mDataByteSize: UInt32(bytes.count), mData: bytes.baseAddress)
            var list = AudioBufferList(mNumberBuffers: 1, mBuffers: buffer)
            EQProcess(render, Int32(DulcetEQ.index("Flat")), &list, 9000)
        }
        #expect(samples[peak - 1] == 0.25)
        #expect(abs(samples[peak + 1] + 0.9885531) < 0.000001)
        #expect(samples[peak] == -samples[peak + 1] / 8)
        #expect(samples[peak + 4410] < 0.25)
        #expect(samples[peak + 8820] == 0.25)
    }

    @Test
    func fullScaleBandCenters() throws {
        let rate = 44100
        let render = try #require(EQPrepare(Double(rate), 1, 1, DulcetEQ.values, Int32(DulcetEQ.presets.count)))
        defer { EQDestroy(render) }
        let frequencies = [32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000]
        for (band, hz) in frequencies.enumerated() {
            let step = 2 * Double.pi * Double(hz) / Double(rate)
            let source = (0..<rate).map { Float(sin(step * Double($0))) }
            for (i, preset) in DulcetEQ.presets.enumerated() {
                var samples = source
                let index = Int32(i + 1)
                samples.withUnsafeMutableBytes { bytes in
                    let buffer = AudioBuffer(mNumberChannels: 1, mDataByteSize: UInt32(bytes.count),
                                             mData: bytes.baseAddress)
                    var list = AudioBufferList(mNumberBuffers: 1, mBuffers: buffer)
                    EQProcess(render, index, &list, Int32(rate))
                }
                var power = 0.0
                var peak: Float = 0
                for (n, sample) in samples.enumerated() {
                    peak = max(peak, abs(sample))
                    if n >= rate / 2 { power += Double(sample) * Double(sample) }
                }
                let amplitude = sqrt(power * 4 / Double(rate))
                let measured = 20 * log10(amplitude / EQScale(render, index))
                #expect(peak <= 1)
                #expect(abs(measured - preset.bands[band]) < 0.5, "\(preset.name) at \(hz) Hz")
            }
        }
    }
}
#endif
