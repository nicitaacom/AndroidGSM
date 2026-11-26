#!/usr/bin/env bash
# Linux/PipeWire prototype: processed USB mic as default capture source.
set -euo pipefail
if [[ ${1:-} == --help || ${1:-} == --list ]]; then
  echo 'Usage: tools/hfp_speech_uplink.sh [USB_MIC_SOURCE]'
  echo 'Keep running during the call; Ctrl+C restores the previous default.'
  pactl list short sources
  exit 0
fi
for tool in ffmpeg pactl; do command -v "$tool" >/dev/null || { echo "Missing $tool" >&2; exit 1; }; done
pactl info | grep -q 'Server Name: PulseAudio (on PipeWire' || { echo 'PipeWire PulseAudio server required' >&2; exit 1; }
previous=$(pactl get-default-source)
mic=${1:-$previous}
[[ $mic != *.monitor && $mic != androidgsm_mic ]] || { echo 'Choose a physical USB microphone.' >&2; exit 1; }
pactl list short sources | awk -v src="$mic" '$2 == src {found=1} END {exit !found}' || { echo "Source not found: $mic" >&2; exit 1; }
if pactl list short sinks | awk '$2 == "androidgsm_speech" {found=1} END {exit !found}'; then echo 'Processor already running.' >&2; exit 1; fi
module=''; source_module=''; child=''
cleanup() {
  if [[ $(pactl get-default-source 2>/dev/null || :) == androidgsm_mic ]]; then pactl set-default-source "$previous" || true; fi
  if [[ -n $child ]]; then kill "$child" 2>/dev/null || true; wait "$child" 2>/dev/null || true; fi
  if [[ -n $source_module ]]; then pactl unload-module "$source_module" || true; fi
  if [[ -n $module ]]; then pactl unload-module "$module" || true; fi
}
trap cleanup EXIT
trap 'exit 0' INT TERM
module=$(pactl load-module module-null-sink sink_name=androidgsm_speech sink_properties=device.description=AndroidGSM_Speech channels=1 rate=48000)
source_module=$(pactl load-module module-remap-source master=androidgsm_speech.monitor source_name=androidgsm_mic source_properties=device.description=AndroidGSM_Processed_Mic channels=1)
# Choose default before starting ffmpeg: changing default later can move its input.
pactl set-default-source androidgsm_mic
filters='highpass=f=80,equalizer=f=250:t=q:w=1:g=-3,equalizer=f=2500:t=q:w=1:g=2.5,equalizer=f=3600:t=q:w=1:g=2,equalizer=f=4800:t=q:w=1:g=3,acompressor=mode=upward:threshold=0.06:ratio=2:attack=5:release=300:makeup=1.1:knee=2.5,alimiter=limit=0.88:attack=5:release=120'
ffmpeg -nostdin -hide_banner -loglevel warning -f pulse -sample_rate 48000 -channels 1 -fragment_size 3840 -i "$mic" \
  -af "$filters" -ar 48000 -ac 1 -c:a pcm_s16le -f pulse -name AndroidGSM -stream_name 'Processed USB microphone' -buffer_duration 40 -device androidgsm_speech androidgsm-speech &
child=$!
sleep 2
kill -0 "$child" 2>/dev/null || { echo 'Audio processor failed to start.' >&2; wait "$child"; exit 1; }
echo "USB mic: $mic"
echo 'Default capture source: androidgsm_mic (processed). Keep running during the call.'
echo 'The HFP call stream must actually select this source; verify its link during a live call.'
wait "$child"
