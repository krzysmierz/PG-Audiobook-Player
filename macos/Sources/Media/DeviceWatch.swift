import AppKit
import CoreAudio
import IOKit

/// Stops the sound before sleep, when the lid closes without another display (D-14) and when the headphones or the disk
/// with the book are gone. It never comes back by itself.
@MainActor public final class DeviceWatch {
    private let output: OutputWatch
    private let player: BookPlayer
    private var observers: [any NSObjectProtocol] = []
    private var lidPort: IONotificationPortRef?
    private var lidNotification = io_object_t()

    /// `volumeChanged` tells about every disk that has come or gone.
    public init(_ player: BookPlayer, volumeChanged: @escaping @MainActor (URL) -> Void) {
        self.player = player
        output = OutputWatch(system: CoreAudioOutputs()) { player.pause() }
        output.start()
        func observe(_ name: Notification.Name, _ act: @escaping @MainActor (URL?) -> Void) {
            observers.append(
                NSWorkspace.shared.notificationCenter.addObserver(forName: name, object: nil, queue: .main) { event in
                    let volume = event.userInfo?[NSWorkspace.volumeURLUserInfoKey] as? URL
                    MainActor.assumeIsolated { act(volume) }
                })
        }
        observe(NSWorkspace.willSleepNotification) { _ in player.pause() }
        observe(NSWorkspace.didMountNotification) { if let volume = $0 { volumeChanged(volume) } }
        // Files open also in a pause would not let the user eject the disk.
        observe(NSWorkspace.willUnmountNotification) { if let volume = $0 { player.lose(volume: volume) } }
        observe(NSWorkspace.didUnmountNotification) { volume in
            guard let volume else { return }
            player.lose(volume: volume)
            volumeChanged(volume)
        }
        watchLid()
    }

    /// Lives as long as the app.
    private func watchLid() {
        lidPort = IONotificationPortCreate(kIOMainPortDefault)
        IONotificationPortSetDispatchQueue(lidPort, .main)
        let domain = IOServiceGetMatchingService(kIOMainPortDefault, IOServiceMatching("IOPMrootDomain"))
        defer { IOObjectRelease(domain) }
        let me = Unmanaged.passUnretained(self).toOpaque()
        IOServiceAddInterestNotification(
            lidPort, domain, kIOGeneralInterest,
            { me, _, _, _ in
                let me = Unmanaged<DeviceWatch>.fromOpaque(me!).takeUnretainedValue()
                MainActor.assumeIsolated { if DeviceWatch.isLidClosed, !DeviceWatch.hasExternalDisplay { me.player.pause() } }
            }, me, &lidNotification)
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
}

@MainActor protocol AudioOutputs {
    var devices: [AudioDeviceID] { get }
    var standard: AudioDeviceID { get }
    /// Older Macs have one device for the speakers and the headphones.
    func hasHeadphones(_ device: AudioDeviceID) -> Bool
    func observe(_ changed: @escaping @MainActor () -> Void)
    func observe(_ device: AudioDeviceID, _ changed: @escaping @MainActor () -> Void)
}

/// Tells a lost output from another one chosen by the user.
@MainActor final class OutputWatch {
    private let system: any AudioOutputs
    private let lost: @MainActor () -> Void
    private let patience: Duration
    private var used = AudioDeviceID(kAudioObjectUnknown)
    private var usedHeadphones = false
    private var watched: Set<AudioDeviceID> = []

    init(system: any AudioOutputs, patience: Duration = .seconds(1), lost: @escaping @MainActor () -> Void) {
        self.system = system
        self.patience = patience
        self.lost = lost
    }

    func start() {
        use(system.standard)
        system.observe { [weak self] in self?.check() }
    }

    private func use(_ device: AudioDeviceID) {
        used = device
        usedHeadphones = system.hasHeadphones(device)
        if watched.insert(device).inserted { system.observe(device) { [weak self] in self?.check() } }
    }

    private func check() {
        let (old, standard, hadHeadphones) = (used, system.standard, usedHeadphones)
        use(standard)
        if !system.devices.contains(old) || old == standard && hadHeadphones && !usedHeadphones { return lost() }
        if old == standard { return }
        // The system can change the output a moment before the old one disappears.
        Task {
            try? await Task.sleep(for: patience)
            if !system.devices.contains(old) { lost() }
        }
    }
}

private struct CoreAudioOutputs: AudioOutputs {
    private static let system = AudioObjectID(kAudioObjectSystemObject)

    private static func address(
        _ selector: AudioObjectPropertySelector, _ scope: AudioObjectPropertyScope = kAudioObjectPropertyScopeGlobal
    ) -> AudioObjectPropertyAddress {
        AudioObjectPropertyAddress(mSelector: selector, mScope: scope, mElement: kAudioObjectPropertyElementMain)
    }

    private static func read(_ object: AudioObjectID, _ address: AudioObjectPropertyAddress) -> [UInt32] {
        var (address, size) = (address, UInt32(0))
        guard AudioObjectGetPropertyDataSize(object, &address, 0, nil, &size) == noErr else { return [] }
        var values = [UInt32](repeating: 0, count: Int(size) / MemoryLayout<UInt32>.stride)
        guard AudioObjectGetPropertyData(object, &address, 0, nil, &size, &values) == noErr else { return [] }
        return Array(values.prefix(Int(size) / MemoryLayout<UInt32>.stride))
    }

    private static func listen(_ object: AudioObjectID, _ address: AudioObjectPropertyAddress, _ changed: @escaping @MainActor () -> Void) {
        var address = address
        AudioObjectAddPropertyListenerBlock(object, &address, .main) { _, _ in MainActor.assumeIsolated { changed() } }
    }

    var devices: [AudioDeviceID] { Self.read(Self.system, Self.address(kAudioHardwarePropertyDevices)) }

    var standard: AudioDeviceID {
        Self.read(Self.system, Self.address(kAudioHardwarePropertyDefaultOutputDevice)).first ?? AudioDeviceID(kAudioObjectUnknown)
    }

    func hasHeadphones(_ device: AudioDeviceID) -> Bool {
        let source = Self.read(device, Self.address(kAudioDevicePropertyDataSource, kAudioObjectPropertyScopeOutput))
        return source.first == 0x6864_706E  // „hdpn”
    }

    func observe(_ changed: @escaping @MainActor () -> Void) {
        Self.listen(Self.system, Self.address(kAudioHardwarePropertyDevices), changed)
        Self.listen(Self.system, Self.address(kAudioHardwarePropertyDefaultOutputDevice), changed)
    }

    func observe(_ device: AudioDeviceID, _ changed: @escaping @MainActor () -> Void) {
        Self.listen(device, Self.address(kAudioDevicePropertyDataSource, kAudioObjectPropertyScopeOutput), changed)
    }
}
