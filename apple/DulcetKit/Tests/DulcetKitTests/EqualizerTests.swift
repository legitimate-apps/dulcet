#if !os(tvOS)
import AVFoundation
import Accelerate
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
            if index == Int32(DulcetEQ.index("Flat")) {
                let reference: [Float] = [-1, -0.999, -0.0, 0, 0.999, 1, 1.1]
                #expect(process(reference, index).map(\.bitPattern) == reference.map(\.bitPattern))
                continue
            }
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
        // Compare identical filtered signals at two levels, with only the
        // louder right channel driving the limiter.
        func render(_ level: Float) throws -> [Float] {
            let index = Int32(DulcetEQ.index("Rock"))
            let dsp = try #require(EQPrepare(44100, 2, 1, DulcetEQ.values, Int32(DulcetEQ.presets.count)))
            defer { EQDestroy(dsp) }
            var samples = [Float](repeating: level / 16, count: 2 * 9000)
            samples[6001] = -4 * level
            samples.withUnsafeMutableBytes { bytes in
                let buffer = AudioBuffer(mNumberChannels: 2, mDataByteSize: UInt32(bytes.count), mData: bytes.baseAddress)
                var list = AudioBufferList(mNumberBuffers: 1, mBuffers: buffer)
                EQProcess(dsp, index, &list, 9000)
            }
            return samples
        }
        let samples = try render(1)
        let reference = try render(0.125).map { $0 * 8 }
        let gain = samples[6001] / reference[6001]
        #expect(samples[5999] == reference[5999])
        #expect(abs(samples[6001] + 0.9885531) < 0.000001)
        #expect(abs(samples[6000] / reference[6000] - gain) < 0.000001)
        #expect(abs(samples[10410] / reference[10410] - (1 + gain) / 2) < 0.00001)
        #expect(samples[14820] == reference[14820])
    }

    @Test(arguments: [44100, 48000, 96000])
    func fullScaleBandCenters(rate: Int) throws {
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
                // Discard the first half second for the preset ramp and filter settling.
                let peak = vDSP.maximumMagnitude(samples)
                let rms = samples.withUnsafeBufferPointer { buffer -> Float in
                    var value: Float = 0
                    vDSP_rmsqv(buffer.baseAddress! + rate / 2, 1, &value, vDSP_Length(rate / 2))
                    return value
                }
                let amplitude = Double(rms) * sqrt(2.0)
                let measured = 20 * log10(amplitude / EQScale(render, index))
                #expect(peak <= 1)
                #expect(abs(measured - preset.bands[band]) < 0.1, "\(preset.name) at \(hz) Hz")
            }
        }
    }
}
#endif
