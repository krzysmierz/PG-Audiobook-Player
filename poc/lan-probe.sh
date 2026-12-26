#!/bin/sh
# POC-06 on a phone that runs both probe variants and shares a Wi-Fi network with this Mac.
# Keep the Mac open and on power during "doze".
#   install   builds everything and installs the two test apps
#   doze      connects both apps, then runs the 72 min plan while the phone lies unplugged and locked
#   wake      listens while you put this Mac to sleep and press "Wybudź Maca za 2 minuty" on the phone
#             after a rebuild, first connect once and allow it in any network filter (Little Snitch)
#   collect   copies phone logs and audio hardening entries to the ignored samples/pomiar-lan
#   remove    uninstalls the two test apps
# Needs adb in PATH or sdk.dir in android/local.properties.
set -eu
cd "$(dirname "$0")"
PATH="$PATH:$(sed -n 's/^sdk.dir=//p' android/local.properties 2>/dev/null || true)/platform-tools"
out=../samples/pomiar-lan
probe=macos/.build/out/Products/Release/LanProbe
mkdir -p "$out"

open_apps() {
    interface=$(route -n get default | awk '/interface:/{print $2}')
    host=$(ipconfig getifaddr "$interface")
    # The current address, which differs from the hardware one when macOS uses a private Wi-Fi address.
    mac=$(ifconfig "$interface" | awk '/ether/{print $2}')
    for variant in bez usluga; do
        adb shell am start -n "pg.audiobook.probe.$variant/pg.audiobook.probe.ProbeActivity" \
            --es host "$host" --es mac "$mac" "$@"
        sleep 8
    done
}

case "${1:-}" in
install)
    (cd macos && swift build -c release --arch arm64 --arch x86_64 --product LanProbe)
    (cd android && mise exec -- ./gradlew :probe:assembleDebug)
    for variant in bez usluga; do
        adb install -r "android/probe/build/outputs/apk/$variant/debug/probe-$variant-debug.apk"
        for permission in ACCESS_LOCAL_NETWORK POST_NOTIFICATIONS; do
            adb shell pm grant "pg.audiobook.probe.$variant" "android.permission.$permission"
        done
    done
    ;;
doze)
    adb get-state > /dev/null
    log="$out/doze-$(date +%H%M%S).log"
    echo "Log: $log"
    caffeinate -i "$probe" 3:PING 5:PING 6:PLAY 10:PING 20:PING 55:PING 56:PLAY 57:PING 70:NOTIFY 71:PING > "$log" &
    listener=$!
    trap 'kill "$listener" 2>/dev/null || true' EXIT
    trap 'exit 130' INT TERM
    for variant in bez usluga; do
        adb shell am force-stop "pg.audiobook.probe.$variant"
        adb shell run-as "pg.audiobook.probe.$variant" rm -f files/probe.log
    done
    open_apps --ez connect true
    adb shell input keyevent KEYCODE_SLEEP
    echo "Odłącz telefon w ciągu 2 minut i zostaw go nieruchomo. Koniec za około 72 minuty."
    wait "$listener"
    ;;
wake)
    open_apps
    echo "Odłącz telefon, naciśnij „Wybudź Maca za 2 minuty”, od razu uśpij Maca i nie dotykaj go przez 3 minuty. Ctrl+C kończy."
    "$probe" | tee "$out/wake-$(date +%H%M%S).log"
    ;;
collect)
    adb get-state > /dev/null # Fails before any earlier copy is overwritten.
    for variant in bez usluga; do
        adb exec-out run-as "pg.audiobook.probe.$variant" cat files/probe.log > "$out/telefon-$variant.log"
    done
    audio=$(adb shell dumpsys audio) # A failure stops here, so an empty hardening.log means no entries.
    printf '%s\n' "$audio" | grep "AudioHardening.*pg.audiobook.probe" > "$out/hardening.log" || true
    pmset -g log | grep -E "Entering (Sleep|DarkWake)|DarkWake|Wake from" | tail -200 > "$out/mac-sen.log" || true
    ls -l "$out"
    ;;
remove)
    for variant in bez usluga; do adb uninstall "pg.audiobook.probe.$variant"; done
    ;;
*)
    sed -n '2,10p' lan-probe.sh
    exit 2
    ;;
esac
