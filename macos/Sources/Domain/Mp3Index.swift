import Foundation

/// Contiguous frames starting at `offset`. A file has more than one run only when it holds damaged or foreign bytes.
public struct FrameRun: Equatable, Sendable {
    public let frame: Int
    public let offset: Int
}

/// Time reference for one MP3 file, the same on both platforms (D-13). Time is the number of preceding frames,
/// without trimming the encoder delay, so `declaredFrames` from a Xing or VBRI header never changes it.
public struct Mp3Index: Sendable {
    public let sampleRate: Int
    public let samplesPerFrame: Int
    public let frames: Int
    public let declaredFrames: Int?
    public let runs: [FrameRun]

    public var durationMs: Int64 {
        (Int64(frames) * Int64(samplesPerFrame) * 1000 + Int64(sampleRate / 2)) / Int64(sampleRate)
    }
}

/// Bytes of a file read in parts. Mapping it into memory would end the app when its disk is unplugged.
public final class ByteWindow {
    public let count: Int
    /// The bytes that could not be read count as zeros, so the result is worthless then.
    public private(set) var error: (any Error)?
    private let read: (_ offset: Int, _ count: Int) throws -> Data
    private var part: [UInt8] = []
    private var start = 0
    private static let size = 1 << 20

    public init(count: Int, read: @escaping (_ offset: Int, _ count: Int) throws -> Data) {
        self.count = count
        self.read = read
    }

    subscript(at: Int) -> UInt8 {
        if at >= start, at < start + part.count { return part[at - start] }
        guard error == nil else { return 0 }
        // The parser looks back by less than one frame.
        start = max(0, at - 4096)
        do {
            part = Array(try read(start, min(Self.size, count - start)))
            if at < start + part.count { return part[at - start] }
            throw CocoaError(.fileReadCorruptFile)
        } catch {
            self.error = error
            part = []
            return 0
        }
    }
}

/// Nil when the data is not MPEG Layer III audio or changes its sample rate, so one frame number cannot mean one time.
/// Reads every frame header, never the declared length.
public func indexMp3(_ data: ByteWindow) -> Mp3Index? { Mp3Parser(data: data).parse() }

private struct FrameHeader {
    let stream, sampleRate, samplesPerFrame, size, infoOffset: Int
}

private let sampleRates = [44_100, 48_000, 32_000]
private let bitratesMpeg1 = [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320]
private let bitratesMpeg2 = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160]

/// A first frame further into the file means some other format.
private let startLimit = 64 * 1024

private struct Mp3Parser {
    let data: ByteWindow
    private var end: Int { data.count }

    func parse() -> Mp3Index? {
        // Sound inside WAV and MP4 can look like MP3 frames.
        if matches(0, "RIFF") || matches(0, "RF64") || matches(4, "ftyp") { return nil }
        let afterTags = skipId3()
        guard var at = findFrame(from: afterTags, limit: min(end, afterTags + startLimit)),
            let first = header(at)
        else { return nil }
        let info = infoFrame(at, first)
        if info != nil { at += first.size }

        var runs: [FrameRun] = []
        var frames = 0
        var expected = -1
        while true {
            guard let header = header(at), header.stream == first.stream else {
                guard let next = findFrame(from: at, limit: end) else { break }
                guard self.header(next)?.stream == first.stream else { return nil }
                at = next
                continue
            }
            if header.size > end - at { break }
            if at != expected { runs.append(FrameRun(frame: frames, offset: at)) }
            frames += 1
            at += header.size
            expected = at
        }
        guard frames > 0 else { return nil }
        return Mp3Index(
            sampleRate: first.sampleRate, samplesPerFrame: first.samplesPerFrame, frames: frames,
            declaredFrames: info?.frames, runs: runs)
    }

    private func skipId3() -> Int {
        var at = 0
        while end - at >= 10, matches(at, "ID3") {
            let size = (6...9).reduce(0) { $0 << 7 | Int(data[at + $1] & 0x7F) }
            let footer = data[at + 5] & 0x10 != 0 ? 10 : 0
            at = min(end, at + 10 + size + footer)
        }
        return at
    }

    /// Two matching headers in a row, because a single one also occurs in ordinary data.
    private func findFrame(from: Int, limit: Int) -> Int? {
        guard from < limit else { return nil }
        return (from..<limit).first { at in
            guard let found = header(at) else { return false }
            return found.size < end - at && header(at + found.size)?.stream == found.stream
        }
    }

    private func header(_ at: Int) -> FrameHeader? {
        guard end - at >= 4, data[at] == 0xFF else { return nil }
        let second = Int(data[at + 1])
        let third = Int(data[at + 2])
        let version = second >> 3 & 3
        let rateIndex = third >> 2 & 3
        let bitrateIndex = third >> 4
        // Layer III only. Index 0 is a free bitrate, whose frame size the header does not tell.
        guard second & 0xE0 == 0xE0, version != 1, second >> 1 & 3 == 1 else { return nil }
        guard rateIndex != 3, bitrateIndex != 0, bitrateIndex != 15 else { return nil }
        let mpeg1 = version == 3
        let sampleRate = sampleRates[rateIndex] >> (mpeg1 ? 0 : version == 2 ? 1 : 2)
        let bitrate = (mpeg1 ? bitratesMpeg1 : bitratesMpeg2)[bitrateIndex] * 1000
        let samples = mpeg1 ? 1152 : 576
        let mono = data[at + 3] >> 6 == 3
        let sideInfo = mpeg1 ? (mono ? 17 : 32) : (mono ? 9 : 17)
        return FrameHeader(
            stream: version << 2 | rateIndex, sampleRate: sampleRate, samplesPerFrame: samples,
            size: samples / 8 * bitrate / sampleRate + (third >> 1 & 1), infoOffset: 4 + sideInfo)
    }

    private struct Info { let frames: Int? }

    /// The first frame can hold a Xing, Info or VBRI table instead of sound.
    /// LAME writes it at the same offset with and without a checksum.
    private func infoFrame(_ at: Int, _ header: FrameHeader) -> Info? {
        let xing = at + header.infoOffset
        let vbri = at + 36
        if matches(xing, "Xing") || matches(xing, "Info") {
            return Info(frames: int(xing + 4).map { $0 & 1 == 1 } == true ? int(xing + 8) : nil)
        }
        return matches(vbri, "VBRI") ? Info(frames: int(vbri + 14)) : nil
    }

    private func matches(_ at: Int, _ text: StaticString) -> Bool {
        text.utf8CodeUnitCount <= end - at
            && (0..<text.utf8CodeUnitCount).allSatisfy { data[at + $0] == text.utf8Start[$0] }
    }

    private func int(_ at: Int) -> Int? {
        end - at < 4 ? nil : (0...3).reduce(0) { $0 << 8 | Int(data[at + $1]) }
    }
}
