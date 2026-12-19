#!/usr/bin/env bash
# Temporary PipeWire-Pulse output for OBS. Never move other apps' streams.
set -euo pipefail
sink=seoah_obs

exists() {
    pactl list short sinks | awk -v name="$sink" '$2 == name { found=1 } END { exit !found }'
}

case ${1:-} in
    up)
        if ! exists; then
            default=$(pactl get-default-sink)
            pactl load-module module-null-sink sink_name="$sink" rate=48000 channels=2 \
                'sink_properties=device.description=Seoah_OBS priority.session=1' >/dev/null
            if [[ -n $default && $(pactl get-default-sink) == "$sink" ]]; then
                pactl set-default-sink "$default"
            fi
        fi
        exists
        echo "OBS Audio Output Capture: Seoah_OBS ($sink); monitor: $sink.monitor"
        ;;
    test)
        # Explicit destination: no fallback to desktop speakers.
        exists || { echo 'Run up first.' >&2; exit 1; }
        paplay --device="$sink" /usr/share/sounds/freedesktop/stereo/audio-test-signal.oga
        ;;
    down)
        # Only unload the matching null sink, not other virtual devices.
        id=$(pactl list short modules | awk -v arg="sink_name=$sink" '
            $2 == "module-null-sink" { for (i=3; i<=NF; i++) if ($i == arg) print $1 }')
        if [[ -n $id ]]; then pactl unload-module "$id"; fi
        ;;
    *) echo "Usage: bash $0 {up|test|down}" >&2; exit 2 ;;
esac
