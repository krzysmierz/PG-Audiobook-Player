import AppKit
import CoreAudio
import Domain
import IOKit.pwr_mgt

/// What the Mac itself says about playing sound now.
enum MacDevice {
    /// With the lid closed and no external display the sound dies after about 10 s, while the player still reports playing.
    static func refusal() -> SyncRefusal? {
        if isLidClosed, !hasExternalDisplay { return .lidClosed }
        return hasOutput ? nil : .noOutput
    }

    /// A magic packet wakes the Mac only partly, and sound started then stays silent until this request.
    static func requestFullWake() {
        var assertion = IOPMAssertionID(0)
        IOPMAssertionDeclareUserActivity("PG Audiobook" as CFString, kIOPMUserActiveLocal, &assertion)
    }

    @MainActor static func observe(outputChanged: @escaping @MainActor () -> Void, willSleep: @escaping @MainActor () -> Void) {
        var address = outputAddress
        AudioObjectAddPropertyListenerBlock(AudioObjectID(kAudioObjectSystemObject), &address, .main) { _, _ in
            MainActor.assumeIsolated { outputChanged() }
        }
        NSWorkspace.shared.notificationCenter.addObserver(
            forName: NSWorkspace.willSleepNotification, object: nil, queue: .main
        ) { _ in MainActor.assumeIsolated { willSleep() } }
    }

    private static var isLidClosed: Bool {
        let domain = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
        defer { IOObjectRelease(domain) }
        let value = IORegistryEntryCreateCFProperty(domain, "AppleClamshellState" as CFString, kCFAllocatorDefault, 0)
        return value?.takeRetainedValue() as? Bool ?? false
    }

    private static var hasExternalDisplay: Bool {
        var displays = [CGDirectDisplayID](repeating: 0, count: 16)
        var count: UInt32 = 0
        guard CGGetOnlineDisplayList(16, &displays, &count) == .success else { return false }
        return displays.prefix(Int(count)).contains { CGDisplayIsBuiltin($0) == 0 }
    }

    private static var hasOutput: Bool {
        var address = outputAddress
        var device = AudioDeviceID(kAudioObjectUnknown)
        var size = UInt32(MemoryLayout<AudioDeviceID>.size)
        let status = AudioObjectGetPropertyData(AudioObjectID(kAudioObjectSystemObject), &address, 0, nil, &size, &device)
        return status == noErr && device != kAudioObjectUnknown
    }

    private static var outputAddress: AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice, mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain)
    }
}
