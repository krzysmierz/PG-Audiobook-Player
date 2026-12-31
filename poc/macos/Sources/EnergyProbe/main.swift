// EnergyProbe PID SECONDS [LABEL]: what one process of the same user cost during that time.
import Foundation

guard CommandLine.arguments.count > 2, let pid = pid_t(CommandLine.arguments[1]), let seconds = UInt32(CommandLine.arguments[2])
else { fatalError("EnergyProbe PID SECONDS [LABEL]") }

func usage() -> rusage_info_v6 {
    var info = rusage_info_v6()
    let status = withUnsafeMutablePointer(to: &info) {
        $0.withMemoryRebound(to: rusage_info_t?.self, capacity: 1) { proc_pid_rusage(pid, RUSAGE_INFO_V6, $0) }
    }
    guard status == 0 else { fatalError("No process \(pid)") }
    return info
}

var timebase = mach_timebase_info_data_t()
mach_timebase_info(&timebase)
let before = usage()
let start = ContinuousClock.now
sleep(seconds)
let after = usage()
let took = (ContinuousClock.now - start) / .seconds(1)

let cpu = Double(after.ri_user_time + after.ri_system_time - before.ri_user_time - before.ri_system_time)
    * Double(timebase.numer) / Double(timebase.denom) / 1e6
let energy = Double(after.ri_energy_nj - before.ri_energy_nj) / 1e6
let wakeups = Double(after.ri_pkg_idle_wkups + after.ri_interrupt_wkups - before.ri_pkg_idle_wkups - before.ri_interrupt_wkups)
print(
    String(
        format: "%@\t%.0f s\tCPU %.2f ms/s\t%.2f mW\t%.1f wakeups/s\tfootprint %.1f MB\tpeak %.1f MB",
        CommandLine.arguments.dropFirst(3).first ?? "\(pid)", took, cpu / took, energy / took, wakeups / took,
        Double(after.ri_phys_footprint) / 1_048_576, Double(after.ri_lifetime_max_phys_footprint) / 1_048_576))
