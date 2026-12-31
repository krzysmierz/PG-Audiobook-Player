import Foundation
import Testing
@testable import NowPlaying

private let start = Date(timeIntervalSince1970: 1_000)

private func playing(_ positionMs: Int64?, rate: Int = 100, track: Int = 0, after seconds: Double = 0) -> NowPlaying {
    NowPlaying(
        title: "Książka", track: track, trackCount: 3, positionMs: positionMs, durationMs: 100_000, ratePercent: rate,
        isPlaying: true, at: start + seconds)
}

@Test func positionFollowsTheClockAtTheChosenSpeed() {
    #expect(playing(10_000, rate: 150).positionMs(at: start + 10) == 25_000)
    #expect(playing(10_000).stopped().positionMs(at: start + 10) == 10_000)
    #expect(playing(95_000).positionMs(at: start + 60) == 100_000)
    #expect(playing(nil).positionMs(at: start + 10) == nil)
}

@Test func spanCoversTheWholeBookAtTheChosenSpeed() {
    #expect(playing(50_000, rate: 200).span == (start - 25)...(start + 25))
    #expect(playing(50_000, rate: 200).remaining == .seconds(25))
    #expect(playing(50_000).stopped().span == nil)
    #expect(playing(100_000).span == nil)
}

@Test func onlyWhatTheClockCannotExplainIsNews() {
    let earlier = playing(10_000, rate: 200)
    #expect(playing(30_000, rate: 200, after: 10).continues(earlier))
    #expect(playing(29_200, rate: 200, after: 10).continues(earlier))
    #expect(!playing(15_000, rate: 200, after: 10).continues(earlier))
    #expect(!playing(30_000, rate: 200, track: 1, after: 10).continues(earlier))
    #expect(!playing(30_000, rate: 100, after: 10).continues(earlier))
    #expect(!playing(30_000, rate: 200, after: 10).stopped().continues(earlier))
}
