# Android GSM Gateway

Android foreground service that exposes **real GSM calls** to a browser via
**WebSocket** (audio + commands + browser-side call state frames). No Pusher since 06.11.2026.

Phone = modem. A connected `/ws/cmd` socket enters SERVICE-ready state automatically; the frontend can stop/restart SERVICE and explicitly start TEST.

---

## ⛔ STOP — direct Android PCM injection into a live CS call is a FIRMWARE DEAD END

> This warning covers WebSocket/AudioTrack/tinyplay PCM injected directly into the modem
> uplink. It does **not** rule out the firmware-approved Bluetooth HFP mic route below.
> Read this before touching kernel/mixer/host-PCM injection again.
> Confirmed on hardware 2026-05-30. Device: Redmi Note 7 (lavender, sdm660, MIUI A10).

**Direct path that does NOT work:** feeding website/WebSocket PCM into a live carrier CS
call through Android AudioTrack, tinyplay, or a kernel TX tap. The modem firmware does
not accept arbitrary software PCM on this call path. This does not mean the phone can
only use its built-in mic: wired/USB headset mics and a Bluetooth HFP mic are
firmware-approved call input routes.

**Where the wall actually is:** the closed **ADSP firmware**, one layer *below* the
kernel. It is signed/encrypted — you cannot read, modify, or override it from the OS.

**Two earlier diagnoses were WRONG (both misreads — do not chase them again):**
1. ❌ "slot 1 (VoiceMMode2) write silently dropped" — the control is `SOC_SINGLE_EXT`
   (single-element); the "2 slots" tinymix shows is a display artifact.
2. ❌ "kvaddr=NULL ION timing bug" — `kvaddr=0` in dmesg is `%pK` printing zeros under
   `kptr_restrict=2`, NOT a real NULL. `msm_audio_ion_alloc()` errors out if vaddr is
   truly NULL, so it can't succeed with NULL. ION mapped fine (`mem_handle=0x24`).

**The real, final failure** (kernel injector flashed, live VoiceMMode2 call):
```
vmm2_inj: ADSP memory mapped, mem_handle=0x24            ← kernel side SUCCEEDED
voc_send_cvp_start_vocpcm: DSP returned error[ADSP_EUNSUPPORTED]
vmm2_inj: start_vocpcm failed -38                        ← FIRMWARE refused (-38 = ENOSYS)
```
The only software TX-injection the firmware supports (VSS_IVPCM host-PCM tap) is
accepted **only on a session created as host-PCM** (the dormant
`msm-pcm-host-voice-v2.c` driver). A live carrier CS call set up by the modem/RIL is a
different session and the firmware refuses to retrofit a TX tap onto it. Enabling that
dormant driver would only inject into its *own* host-PCM session, not the carrier call.
**No kernel patch can make the DSP say yes.**

### Android-side PCM injection limit and the HFP route

Direct Android software PCM injection is blocked by the ADSP on a live carrier call. A
firmware-approved Bluetooth HFP microphone route is a working exception for external
audio; the failure below applies to injection into the modem call path itself.

#### Android AudioFlinger virtual mic
The Android AudioFlinger software layer is bypassed by this CS-call modem path. This
includes the tempting idea of a **"virtual mic"**:

> ❌ An Android AudioFlinger virtual mic is not read by this CS call's modem path.
> That does not prevent a laptop from processing its USB mic in PipeWire and sending it
> to the phone as the Bluetooth HFP headset mic.

The accepted CS-call inputs are firmware-approved mic routes: the phone mic, wired/USB
headset mic, and Bluetooth HFP/SCO mic. HFP carries digital audio; it is not an analog
mic connection. The user has confirmed that a USB mic on the laptop reaches the remote
party through the phone's HFP route.

#### Alternative architecture (not the current route)
A VoIP/SIP call can expose audio to app-level processing, but AndroidGSM's current call
path is the carrier SIM call plus Bluetooth HFP. No VoIP provider, SIP trunk, modem, or
gateway route is implemented here. Do not treat browser/WebSocket PCM as connected to the
live carrier-call uplink.

#### Confirmed laptop USB mic over Bluetooth HFP (2026-11-26)

The current working external-mic route is: pair the **phone to the laptop** over Bluetooth,
enable **Phone calls** for that pairing, and speak into a USB microphone/headset connected
to the laptop. Telecom routes the carrier call over HFP, and the remote party hears the
laptop mic. This was confirmed in a live call. Keep the USB headset connected to the
laptop by USB; it does not need to be paired to the laptop over Bluetooth.

On this Linux laptop, `tools/hfp_speech_uplink.sh` can apply host-side DSP to the USB mic
before PipeWire sends it over HFP. That is an outgoing-only prototype, not a WebSocket
bridge and not Android call-PCM processing. The user reported one subjective improvement
after a helper run (N=1); effectiveness is not established. Windows 10 endpoint behavior
and a packaged cross-platform DSP route are not verified.

When HFP is selected, the laptop receives call downlink over Bluetooth. Android's
`VOC_REC_DL` capture is a separate codec path and is not the source of that HFP audio;
the app suppresses duplicate browser playback for headset routes. Earlier plans for a
remote Raspberry Pi/BlueZ HFP bridge are not implemented and are not the current setup.

## Confirmed laptop USB mic over Bluetooth and current tests (2026-11-26)

The user confirmed that pairing the phone to the laptop, enabling **Phone calls**,
and speaking into a USB microphone/headset connected to the laptop carries their
voice to the remote party. Quiet word endings and consonants still get cut off: for
example, “sometimes” may be heard as “sometime” or “sometim”. Testing the app mic
gain at 0%, 50%, and 100% did not fix this. Keep VoLTE off, as the user reports it
sounds worse.

In one subsequent test after the host DSP helper was started, the user thought the
remote party heard them noticeably better, but not perfectly. The user is unsure whether
the helper caused the change and considers this one subjective test only (N=1); they
want 100 tests before treating improvement as established. There is no controlled A/B
result or 100-test result yet.

The user has now also reported a separate **received-audio/downlink** problem: when the
remote person says “sometimes”, the user hears “sometim”; word endings and some words
are cut off. This is the opposite direction from the laptop-mic uplink. The helper below
does not process incoming HFP audio, and no receive-side fix has been applied.

`tools/hfp_speech_uplink.sh` is a **Linux-only PipeWire test helper**. It processes the
selected USB mic with FFmpeg, writes it to a temporary PipeWire sink, and exposes that
sink's monitor as the virtual default capture source `androidgsm_mic`.
Its current test curve uses an 80 Hz high-pass, a -3 dB cut at 250 Hz, +2.5 dB at
2.5 kHz, +2 dB at 3.6 kHz, +3 dB at 4.8 kHz, 2:1 upward compression with a 300 ms
release, and a limiter. It has no gate or denoiser; quiet sounds and room noise will
both be raised. The 300 ms value is compressor release time, not 300 ms of added audio
latency; end-to-end latency has not been measured. The helper sets `androidgsm_mic` as
the default source and, on Ctrl+C, restores the previous default and unloads its
temporary modules. Use `tools/hfp_speech_uplink.sh --list` to select the USB mic, then
run `tools/hfp_speech_uplink.sh <USB_MIC_SOURCE>` during a call. A PipeWire graph
snapshot showed the processed virtual mic connected to the phone's HFP output node, but
the reported quality change is still only one subjective test. This helper processes
uplink only; it does not change Android call audio or the incoming HFP stream. Windows
10 or product integration has not been verified. After that test, the helper was stopped
with Ctrl+C and the previous default USB microphone source was restored.

## Phone call clarity test (2026-11-26)

- **Keep VoLTE off.** The user has compared it both ways and reports that VoLTE makes the
  call sound worse. Do not recommend enabling it as a voice-clarity fix. The setting was
  briefly enabled for diagnosis and restored to off (`volte_vt_enabled=0`).
- The remote party hears the user, but reports missing speech at the beginning and end
  (about 0.4 seconds each) and lost consonants. Reported examples: “Bekommen Sie viele
  Emails?” sounds like “ekommen e iele emais?”; “Sind Sie Inhaberin?” sounds like
  “ind i Ihanbe”. The /t/ and /l/ are especially hard to hear. Slowing down at the ends
  of sentences makes the voice quieter, and those quiet tails are then dropped. In an
  earlier raw-path test, “Es geht um die Emails” lost the final /s/ in three attempts
  and was heard as “Es geht um die Email”. A later single host-helper test was reported
  as noticeably better but still imperfect; see the N=1 status above.
- This points toward low-level speech being suppressed (voice activity detection or noise
  reduction is a possibility, not yet confirmed). An 18 kHz boost is outside telephone
  speech bandwidth: narrowband handsets use about 300–3400 Hz, while wideband handsets
  extend to roughly 8 kHz ([ITU-T P.310](https://www.itu.int/dms_pubrec/itu-t/rec/p/T-REC-P.310-200906-I%21%21SUM-HTM-E.htm),
  [ITU-T P.311](https://www.itu.int/rec/dologin_pub.asp?id=T-REC-P.311-201103-I%21%21PDF-E&lang=e&type=items)).
  The current host helper covers 2.5–4.8 kHz and does not use a gate or denoiser. One
  observed HFP session used mSBC; codec negotiation may vary between calls.
- The live carrier-call uplink uses the phone/headset microphone through the Qualcomm
  voice DSP. The Kotlin high-pass filter in `AudioWebSocketHandler` is on the app's
  separate AudioRecord/test path; it does not process this carrier-call uplink. An EQ or
  compressor added only to that PCM path will not fix these calls.
- **Never ask the user to use the phone's built-in microphone.** The user will use the
  laptop mic or headphones and has explicitly rejected handset-mic testing. Keep VoLTE
  off; the user reports it makes calls worse.
- The browser PCM over WebSocket is not connected to the live carrier-call uplink. The
  Android code disables that injection path because direct PCM injection crashed this
  device, and the recorded investigation found the live CS voice DSP rejected a TX tap.
  DSP applied only to browser PCM therefore cannot improve what the recipient hears on
  the current call route.
- The installed `Mic vol` change affects codec handset/wired-mic controls only; it does
  not affect a Bluetooth HFP headset mic. The user tested with laptop/headset audio and
  reports no improvement, so do not treat that build as an audio-quality fix.
- AndroidGSM asks Telecom to use the Bluetooth call route when an HFP route is
  available. The user confirmed a live call with the phone paired to the laptop and the
  laptop's USB mic carrying their voice to the remote party. The HFP route works; the
  user has reported clipped word endings in both sent and received speech.
- This app-side change selects the HFP mic; it does not process that mic's PCM. The modem
  accepts the HFP mic as a firmware-approved physical source, while the app cannot insert
  WebSocket PCM into the live CS uplink. Uplink DSP must run before the laptop sends its
  mic over HFP; downlink DSP would need to process audio after the laptop receives it.
  The Linux-only prototype in `tools/hfp_speech_uplink.sh` is not a
  Blueman requirement or a Windows solution; the intended cross-platform DSP/endpoint
  integration belongs in outreach-tool and still needs to be specified and verified.
- Pair the **phone** to the laptop and enable **Phone calls** for that device. Keep the USB
  headset connected to the laptop as its mic; do not pair the USB headset to the laptop
  over Bluetooth. The Crusher headset is not part of the laptop-mic path.
- Routing a live call to HFP also moves downlink audio away from the phone's `VOC_REC_DL`
  earpiece capture. The browser's current downlink stream can therefore go silent while
  the laptop receives the call audio over Bluetooth; the outreach-tool integration must
  account for that if browser playback is required.
- Host check on 2026-11-26: Kali has PipeWire 1.2.6 and FFmpeg PulseAudio/PipeWire I/O.
  The route is confirmed on this Linux laptop. Windows 10 endpoint behavior remains
  unverified.
- The mic-gain path now reads and writes the codec's `DEC1..DEC5 Volume` controls with
  the bundled `set_mixer_ctl` helper; the earlier `tinymix` calls did not reliably work
  in the rooted MIUI shell. This is a controllable gain path, not a confirmed audio
  quality fix. Bluetooth mic gain remains outside the phone's codec controls.
- Installed via ADB on 2026-11-26 at 19:52:53: debug build
  `26-11-26-1.1c3` (`versionCode=26112601`). The app process started and logged that
  `set_mixer_ctl` was ready; VoLTE remained off (`volte_vt_enabled=0`). The user later
  confirmed the HFP laptop/USB-mic route. The one subjective improvement report was
  after the host helper, not an Android DSP change. This APK selects the route and does
  not process either HFP audio direction.

---

## First-time setup (Kali / no Android SDK)

```bash
chmod +x install-android-sdk.sh
./install-android-sdk.sh
source ~/.zshrc
```

## Config

Since 06.11.2026 the phone reads its config from a QR code: on the laptop open /dialer -> the gear menu -> the QR
(`BACKEND_URL` = the VPS, `BACKEND_BEARER` = the signed-in user's userId) -> on the phone tap **SCAN CONFIG** -> the
service restarts as that user. The scan lives in SharedPreferences (`ConfigStore.kt`) and wins over the json below.

A build without a scan reads `app/src/main/assets/androidgsm.config.json` instead (a dev shortcut):

```bash
cp app/src/main/assets/androidgsm.config.example.json app/src/main/assets/androidgsm.config.json
```

```json
{
  "BACKEND_URL": "https://your-backend.com",
  "BACKEND_BEARER": "<your userId>"
}
```

> `androidgsm.config.json` is gitignored — never committed.
> `DEVICE_TOKEN` is auto-generated from `{manufacturer}_{model}` at runtime.

## Build & run on phone

```bash
adb devices   # must show device, not unauthorized

# Always clean to avoid INSTALL_PARSE_FAILED
adb shell am force-stop com.nicitaacom.androidgsm \
  ; ./gradlew clean assembleDebug \
  && adb install -r $(ls -t app/build/outputs/apk/debug/*.apk | head -n1) \
  && adb shell am start -n com.nicitaacom.androidgsm/.MainActivity

# Live logs
adb logcat -s GSM:D AudioWebSocket:D WebSocketAudio:D CmdWS:D RootUtils:D
```

## To take a screenshot (so you don't transfer it via USB)

```bash
adb exec-out screencap -p 2>/dev/null | convert - -resize 360x -quality 70 /tmp/gsm_small.jpg && echo "jpg: $(wc -c < /tmp/gsm_small.jpg) bytes"

```

## In-app setup (first run)

1. Grant all permissions when prompted
2. Phone connects to backend via `/ws/cmd`; the service enters SERVICE-ready state and the phone shows it as active
3. Use the **website** to start TEST mode or stop/restart SERVICE — the phone UI updates accordingly
4. Use the website to make/end calls

---

## Architecture

### Call state to the browser (no Pusher since 06.11.2026)

Every phone -> browser event goes over the browser's own `/ws/audio` socket as a frame
`{ type: "gsm:<event>", deviceToken, ...data, timestamp }` (server `forwardToBrowser`, to every browser socket of the
phone). The current app has no Pusher client: Android events go to the server over `/ws/cmd`,
and the server forwards browser-facing event frames over `/ws/audio`.

| What | Where |
|------|-------|
| Call state (started/connected/ended), device ready state (CONNECTED_EXPLICIT), MUSIC_STOPPED, SMS_OPT_OUT | `/ws/audio` frame → browser |
| Android commands (CALL_STARTED, CALL_ENDED, START_SERVICE, etc.) | `/ws/cmd` WebSocket |
| Android heartbeats | `/ws/cmd` WebSocket |
| Audio | `/ws/audio` WebSocket |

Before 06.11.2026, the browser also listened for some call events through Pusher. That path failed on 02.11.2026
when the server published `CALL_CONNECTED` but the browser had no Pusher subscriber. The current hook receives
phone events as frames forwarded by the server over `/ws/audio`; GSM call/device events no longer use Pusher.

### Service lifecycle

`GsmService` starts as a foreground process and opens `/ws/cmd`. When that socket connects,
`onConnected` automatically enters SERVICE-ready state if the phone is not already active;
after a reconnect it re-announces SERVICE if needed. This state waits for `CALL_STARTED`
and does not open call audio by itself. The frontend can also send `START_SERVICE` and
`STOP_SERVICE`; TEST mode is started explicitly with `START_TEST` and is mutually exclusive
with SERVICE.

State sync is dual-path:
1. **Immediate**: Android sends `SERVICE_STARTED`/`SERVICE_STOPPED` events over `/ws/cmd` with a retry loop (10s deadline, 300ms poll) to handle WS not yet open
2. **Periodic fallback**: A `CONNECTED` event heartbeat every 10s carries `isServiceActive`, `isTestActive`, and current Telecom call state via `stateProvider`

Frontend polls `/api/gsm/status` every 2s — returns `isServiceActive` and `isTestActive` so the UI reflects real phone state.

### System diagram

```
┌──────────────────────────────────┐
│        Next.js Frontend          │
│  useInitGSM hook                 │
│  ┌──────────────────────────┐    │
│  │ startService/stopService │ ── POST /api/gsm/commands ─────────────────────────┐
│  │ startTest/stopTest       │ ── POST /api/gsm/commands ─────────────────────────┤
│  │ setMicGain/setPlayback   │ ── POST /api/gsm/commands ─────────────────────────┤
│  │ call() / hungUp()        │ ── POST /api/gsm/call-started|ended ───────────────┤
│  │ sendDTMF()               │ ── POST /api/gsm/send-dtmf ────────────────────────┤
│  │ fetchLogs()              │ ── GET  /api/gsm/logs ─────────────────────────────┤
│  │ mic audio (PCM16)        │ ── WS /ws/audio (dir=toAndroid) ──────────────┐    │
│  │ speaker playback ◄───────│─── WS /ws/audio (dir=toBrowser) ◄────────────┤    │
│  └──────────────────────────┘    │                                          │    │
└──────────────────────────────────┘                                          │    │
                                                                              │    │
                    ┌─────────────────────────────────────────────────────────┘    │
                    │   server.ts (VPS / Express)                                   │
                    │  WS /ws/cmd  ◄──── Android persistent cmd WS ───────────────┐│
                    │    heartbeat → update lastSeen + service/test/call state       ││
                    │    SERVICE_STARTED/STOPPED → update connectedDevices          ││
                    │    commands → deliver to Android over this WS                 ││
                    │  WS /ws/audio ◄──── Android audio WS ────────────────────────┘│
                    │    relay browser ↔ android PCM16 audio                        │
                    │  POST /api/commands → sends command over /ws/cmd              │
                    │  GET  /api/logs    → returns last 200 server log lines        │
                    │  POST /api/gsm/call-started → send CALL_STARTED over /ws/cmd  │
                    │  POST /api/gsm/call-ended   → send CALL_ENDED over /ws/cmd    │
                    │  POST /api/gsm/send-dtmf    → send SEND_DTMF over /ws/cmd     │
                    │  GET  /api/gsm/status       → { isAuthorized, deviceToken,    │
                    │                                  sims[], isServiceActive,      │
                    │                                  isTestActive }                │
                    └────────────────────────────────────────────────────────────────
                                         ↕ WS /ws/cmd  (persistent)
                                 ┌──────────────────────┐
                                 │   Android App        │
                                 │                      │
                                 │  GsmService          │
                                 │  GsmDialer           │
                                 │  CommandWebSocketClient
                                 │  AudioWebSocketHandler
                                 └──────────────────────┘
```

### Android components

```
GsmService              Foreground service; owns state and dispatches commands.
                        Connects to /ws/cmd and enters SERVICE-ready state when connected,
                          unless already active. This does not open call audio by itself.
                        TEST mode is explicit; SERVICE can also be stopped/restarted by
                          frontend commands. No Pusher client is used.

CommandWebSocketClient  Persistent WS to /ws/cmd. Stays connected always.
                        Receives CALL_STARTED/CALL_ENDED/START_SERVICE/STOP_SERVICE/
                          START_TEST/STOP_TEST/SET_GAIN commands.
                        Sends CONNECTED heartbeats every 10s with service, test, and
                          Telecom call state; OkHttp also sends a 20s WS-level ping.
                        Sends SERVICE_STARTED/STOPPED/CALL_CONNECTED/CALL_ENDED events.
                        Auto-reconnects on failure.
                        stateProvider lambda: injected by GsmService so heartbeats
                          always carry current audio mode state.

GsmDialer               Registers TelephonyCallback (API 31+) or PhoneStateListener.
                        Places calls via TelecomManager.placeCall(uri, bundle) where bundle
                        contains EXTRA_PHONE_ACCOUNT_HANDLE — resolves to simAccountId match,
                        then default outgoing account, then first available SIM. The 3-arg
                        placeCall form and empty Bundle both fail on this MIUI build.
                        OFFHOOK or Telecom STATE_ACTIVE → sets up call audio; IDLE → teardown.
                        CALL_CONNECTED is reported from Telecom STATE_ACTIVE, not OFFHOOK.

AudioWebSocketHandler   WS duplex audio (/ws/audio).
                        Call mode: root tinycap reads the ALSA MultiMedia1 capture path.
                          It sends raw PCM16 to the browser on the phone-codec route; sending is
                          suppressed while generated ringback plays and when HFP carries the call.
                        TEST mode: standard AudioRecord from mic.
                        Playback: Channel<ShortArray>(capacity=64) single-consumer coroutine.
                        AudioManager mode changes are gated on !isCallActive to avoid
                          overriding CallController's MODE_IN_CALL setup and Telecom's selected route.

WebSocketAudioClient    OkHttp WS; sends registration packet on open; routes command
                        messages (type="command") to onCommand callback.
                        While its socket is down (a Wi-Fi drop) sendAudioChunk keeps the newest
                          100 chunks (2 s) in heldChunks; the socket is back after 0.5 s, then
                          1 s / 2 s / 4 s / 5 s, and onOpen sends the held chunks in order - the
                          website plays them at double speed (outreach-tool Dialer plan-09 task 15).

RootUtils               su -c with 3s timeout + stream-draining threads.
                        Uses the bundled set_mixer_ctl helper for named mixer reads and
                          indexed writes (including multiple values in one ioctl); retains
                          tinymix fallback when the native helper is unavailable.
                        VOC_REC_DL and Incall_Music helper methods remain in source, but
                          Android PCM injection is disabled in live CS-call playback.
                        nativeBinDir: set by GsmService.onCreate() after unpacking asset.

AudioStreamHandler      LEGACY — not used in call path. Kept for reference.
```

---

## GSM call audio paths

This section describes the current phone-codec and Bluetooth HFP routes and the older
browser PCM experiments.

### The problem

GSM call audio on Android routes through the **modem voice DSP**, completely bypassing
Android's AudioFlinger (the normal Java audio system). This means:

- `AudioRecord(VOICE_CALL)` — needs `CAPTURE_AUDIO_OUTPUT` (signature-level, cannot be granted via `pm grant` even with root on MIUI)
- `AudioRecord(REMOTE_SUBMIX)` — taps AudioFlinger output, but GSM audio never goes through AudioFlinger during a call → pure silence (RMS 0.00004)
- Forcing `AudioManager.setSpeakerphoneOn(true)` — can override the HAL/Telecom-selected headset route, including USB-C mic routing

### Current call audio routes

The modem call path is owned by the Qualcomm voice DSP and bypasses Android AudioFlinger.
`AudioRecord(VOICE_CALL)` cannot capture it with ordinary app permissions, and Android
`AudioTrack`/WebSocket PCM is not injected into the live CS uplink.

**Downlink (remote party → operator):**

- With the phone's codec/earpiece route, root `tinycap` reads the MultiMedia1 capture path
  selected by `VOC_REC_DL`, then Android streams captured PCM to the browser.
- With a Bluetooth HFP route, Telecom sends the call audio over Bluetooth to the laptop.
  `CallController.applyAudioToBrowser()` disables the duplicate browser playback path for
  a headset route; the laptop plays the downlink through its selected output device.
  The user reports that this received audio also has clipped word endings. The current
  laptop-mic helper does not process this downlink.

**Uplink (operator → remote party):**

- The modem uses its firmware-selected mic route: phone mic, wired/USB headset, or Bluetooth
  HFP mic. The user confirmed that a USB mic connected to the laptop is carried to the
  remote party when the phone is paired to the laptop with **Phone calls** enabled.
- In live CS-call mode, `AudioWebSocketHandler.startAudioPlayback()` returns before creating
  an `AudioTrack` or tinyplay PCM writer. Direct host-PCM/WS injection is disabled because
  it is firmware-blocked and the attempted tinyplay path panicked this device.
- The Linux-only `tools/hfp_speech_uplink.sh` processes the laptop USB mic before PipeWire
  sends it over HFP. Its quality has one subjective positive report (N=1), not a verified fix.

**Why not `REMOTE_SUBMIX`?**
On Qualcomm sdm660 (Xiaomi Redmi Note 7), GSM audio goes:
```
modem → voice DSP → ALSA kernel → earpiece/speaker
```
It never enters AudioFlinger, so REMOTE_SUBMIX sees nothing. Confirmed via RMS logging
(consistently 0.000044 regardless of tinymix settings).

**Why not speakerphone?**
The app leaves active-call routing to Telecom/HAL. Forcing speakerphone on has overridden
the selected headset route and broken USB-C microphone routing on this device.

**Mixer helper status**
`RootUtils` uses the bundled `set_mixer_ctl` executable to read named controls and write
indexed values. The executable is bundled in `app/src/main/assets` and unpacked by
`GsmService`; a `tinymix` fallback remains for builds where it is unavailable. An earlier
claim that live-call PCM injection failed because the kernel ignored a VoiceMMode2 slot
write was incorrect. The recorded direct-PCM failure is the ADSP rejecting the TX tap;
see the correction at the top of this README.

### Browser playback quality fix (phone-codec capture route only)

The browser creates an `AudioContext` at its default sample rate (48kHz).
`createBuffer(1, chunk.length, 16000)` inside a 48kHz context forces the browser to
upsample 3x using its internal resampler — this caused robotic/crackling artifacts.

Fix: create `AudioContext({ sampleRate: 16000 })` to match the incoming PCM exactly.
No resampling occurs on this browser playback path. This does not affect call audio
received directly by the laptop over Bluetooth HFP.

### Lookahead scheduler (gapless playback)

`setInterval`-based playback fires late due to browser tab throttling, causing gaps.
Instead, incoming chunks are scheduled end-to-end into AudioContext time:

```
nextPlayTime = max(nextPlayTime, ctx.currentTime + BUFFER_S)
src.start(nextPlayTime)
nextPlayTime += chunkDuration
```

150ms initial buffer absorbs network jitter. 250ms lookahead keeps the schedule filled.

---

## Call flow (SERVICE mode)

```
1. GsmService connects `CommandWebSocketClient` to `/ws/cmd`
   → onOpen sends CONNECTED_EXPLICIT and starts the 10s CONNECTED event heartbeat
   → onConnected sends SIM_LIST and enters SERVICE-ready state if inactive
   → SERVICE_STARTED updates the server; phone UI shows service active
   → no call audio socket is opened until a call starts

2. An optional START_SERVICE command is idempotent while SERVICE is already active.
   STOP_SERVICE turns it off; a later command WebSocket reconnect enters SERVICE-ready again.
   START_TEST explicitly starts TEST and stops SERVICE first; START_SERVICE stops TEST first.

3. Frontend call() → POST /api/gsm/call-started { num, deviceToken, simAccountId, simComponentName }
   → server sends { type:"command", cmdType:"CALL_STARTED", data:{number, simAccountId} } over /ws/cmd
   → GsmService.handleCommand("CALL_STARTED") → CallController.handleCallStarted()
   → GsmDialer.startCall(number, simAccountId, simComponentName)
   → TelecomManager.placeCall() with correct PhoneAccountHandle (dual-SIM aware)
   → server: gsm:call-started frame over the browser's /ws/audio (forwardToBrowser) → browser (shows "dialing" state)

4. Call setup enables the phone-codec capture path and opens/reuses `/ws/audio`.
   The call is dialing → TelephonyCallback fires OFFHOOK (OFFHOOK = dialing, active or on hold:
   for an outgoing call it comes right after placeCall(), NOT at the answer)
   → CallController sets MODE_IN_CALL and applies call-volume policy; it does not force speakerphone on,
     so Telecom/HAL can retain the selected wired or Bluetooth headset route
   → AudioWebSocketHandler.connect() → /ws/audio
   → startAudioCapture() → launches tinycap for the phone codec capture route
   → startAudioPlayback() returns in live CS-call mode; it does not create an AudioTrack
     or inject browser PCM into the carrier-call uplink

4b. The other side answers → Telecom Call.STATE_ACTIVE (GsmInCallService; the only signal for MIUI
   service numbers like 3311, where OFFHOOK never fires - then it also does step 4)
   → GsmInCallService selects Bluetooth HFP when Telecom reports it as supported
   → CallController disables duplicate browser audio for headset routes
   → CommandWebSocketClient.sendEvent("CALL_CONNECTED")   (from STATE_ACTIVE only, since 2026-11-02)
   → server: gsm:call-connected frame straight over the browser's /ws/audio (forwardToBrowser)
   → browser updates call state; HFP downlink is heard on the laptop, not through Android PCM capture

5. Audio flows depend on the Telecom route:
   PHONE CODEC ROUTE: tinycap → raw PCM16 → /ws/audio → server → browser AudioContext
   HFP ROUTE DOWNLINK: remote party → phone HFP → laptop Bluetooth audio output
   HFP ROUTE UPLINK: laptop USB mic (optionally processed by the Linux helper) → HFP → phone → remote party
   Browser/WebSocket PCM is not injected into the live carrier-call uplink.

6. Call ends (either side):
   → TelephonyCallback fires IDLE (via GsmDialer.setCallEndedCallback)
   → RootUtils.disableIncallMusicCapture()  (legacy VOC_REC_DL indexed values → Off)
   → RootUtils.disableIncallMusicInjection() clears any legacy mixer injection state
   → RootUtils.unmutePhoneSpeaker()
   → AudioWebSocketHandler stops + disconnects
   → CommandWebSocketClient.sendEvent("CALL_ENDED")
   → server: gsm:call-ended frame over the browser's /ws/audio → browser (stops playout)
   → CallController.reportCall(addedAtMs) (every call, a manual one and a missed waiting one too): polls the phone's
     own call log up to 3 s for the row closest to when Telecom added this call (5 s each side, addedAtByCall - never
     "the newest": a ring in the middle of a talk took the talk's report, 25.11.2026) → CALL_REPORT { id, number, type,
     startedAt, talkSec, hasRecording: false, isRecordingPending } at once
     onCallEnded runs it after teardownCall even when the teardown throws. A recorded call has its own files
     (CallRecorder.Take, pending-<addedAtMs>.pcm / .m4a): takeOf(row) hands it, finish renames it <row id>.m4a → 2nd
     CALL_REPORT { ..., hasRecording: true } or { hasRecording: false, recordingError }. No row in 3 s = the next
     GET_CALL_LOG names it (finishUnreported). MIUI removes a call ended on the phone's screen twice - 1 report
     → server: gsm:call-log-row { row } → the browser's "Recent Calls" row (her number, the talk time) - plan-05
       task 8 (gsm:call-report until 12.11.2026 - the row's own `type` replaced the frame's and no row arrived)
```

## Incoming call (plan-05 task 7, 06.11.2026)

```
1. She dials the SIM → GsmInCallService.onCallAdded with Call.STATE_RINGING
   → CallController.onIncomingCall(number) → CommandWebSocketClient.sendEvent("INCOMING_CALL", { number })
   → server: gsm:incoming-call { number } to every tab of the user ("" = hidden number)
   → the laptop's card: "Incoming · +49..." [Ignore] [Answer] - on /dialer and at the bottom-right of every other page
   The phone rings without vibration: GsmService.onCreate sets ring_vibration_intensity 0 (RootUtils.disableRingVibration,
   25.11.2026)

2. [Answer] on the laptop → POST /api/gsm/commands ANSWER_CALL → /ws/cmd ANSWER_CALL
   → CallController.handleAnswerCall: the pre-dial state of a browser-driven call (voice volume captured, phone quiet,
     callConnectedHandled + callAnsweredSent reset) → GsmInCallService.answerRingingCall (Call.answer)
   → Telecom STATE_ACTIVE → onCallConnected(SOURCE_ANSWERED) → the same audio setup as an outgoing call's step 4 + 4b
   → the browser sent { type: "audio-owner" } on its socket before ANSWER_CALL, so her voice goes to that tab
   Answered on the phone itself → a manual, audible call (browserDrivenCall stays false)

3. [Ignore] → IGNORE_CALL → handleIgnoreCall → the ringer goes silent here, the call rings on for the caller (never
   Call.reject - she would hear "busy"). Ignored in the middle of a talk: silenceIgnoredRing silences it again at 250,
   800 and 2000 ms after the talk - Telecom starts the ringer only then. A hang-up never rejects a ring either:
   GsmDialer.endCall skips a RINGING currentCall (25.11.2026 16:11:13).
   She gives up or the ring times out → onCallRemoved → INCOMING_CALL_ENDED + CALL_REPORT type "missed". The ring set up
   no audio, so teardownCall's CALL_ENDED never comes for it.
   [Answer] after the ring went away → handleAnswerCall sends CALL_ENDED, the laptop drops "Answering..."
   Android dials nothing while a call rings ("can not dial as call state with RINGING", 26.11.2026 10:22:07), so a dial
   due under an ignored ring waits on the laptop: CALL_STATE holds callState "ringing" + ignoredNumber. Its
   [End ring · dial] → REJECT_CALL → handleRejectCall → rejectRingingCall → Call.reject - the caller hears "busy" - the
   only reject, and only on that click (outreach-tool plan-07 task 15)

4. She rings while a call is on (call waiting): onCallAdded keeps the active call as currentCall and holds the new one
   as ringingCall; its end sends INCOMING_CALL_ENDED (never CALL_ENDED) so the active call's audio stays up.
   The active call ends first → onCallRemoved moves ringingCall into currentCall, so it ends / answers like a lone ring.
   The laptop's dial added while a ring is on (she rang a moment before the dial): onCallAdded moves the ring into
   ringingCall, the dial becomes currentCall - the same road, the ring stays on the laptop's card.
   [Answer] on the laptop (plan-05 task 19) → CALL_ENDED + ANSWER_CALL → isAnswerAfterEnd → once Telecom removed the
   active call, onCallEnded runs handleAnswerCall. No hold.
```

## Call log on open (plan-05 task 9)

```
the browser's socket opens → POST /api/gsm/commands GET_CALL_LOG { limit: 50 } (once per session)
   → /ws/cmd GET_CALL_LOG → CallController.handleGetCallLog → CallLogReader.select(50) (CallLog.Calls, newest first)
   → CALL_LOG { rows } → server: gsm:call-log → the browser inserts them (the same id twice = one row)
   no READ_CALL_LOG → CALL_LOG { error } / CALL_REPORT { error } - the browser shows "allow it in Android settings"
```

## TEST mode flow

```
Frontend clicks START TEST:
  → POST /api/gsm/commands { type: "START_TEST" }
  → server sends { type:"command", cmdType:"START_TEST" } over /ws/cmd
  → GsmService.handleWsCommand("START_TEST")
  → AudioWebSocketHandler (callActive=false) → /ws/audio
  → startAudioPlayback() + startAudioCapture() (uses mic, not tinycap)
  → CommandWebSocketClient.sendEvent("TEST_AUDIO_STARTED")
    → server: gsm:test-audio-started frame over the browser's /ws/audio → browser
      → browser starts mic capture + audio playout
        → bidirectional PCM16 audio over /ws/audio

Frontend clicks STOP TEST:
  → POST /api/gsm/commands { type: "STOP_TEST" }
  → GsmService stops test audio, sends TEST_AUDIO_STOPPED
  → server: gsm:test-audio-stopped frame over the browser's /ws/audio → browser
```

---

## Gain control

Both volumes are set from the frontend's gear menu — no phone UI sliders (outreach-tool Dialer plan-09 task 6,
12.11.2026). Direct browser/WebSocket PCM is not injected into the live CS call. A laptop
USB mic can reach the remote party through Bluetooth HFP, but the phone's `Mic vol` control
does not change that Bluetooth mic level; adjust the host mic or host-side processing for
that route.

```
"Output vol" - how loud the operator hears the lead (useGSMStore.outputVol, 0..4 = 0..400%, 70% by default)
  → POST /api/gsm/commands { type: "SET_GAIN", data: { playbackGain } }  (250 ms after the last move of the slider)
  → GsmService.handleWsCommand("SET_GAIN") → AudioWebSocketHandler.playbackGain
  → CallController.onPlaybackGainChanged() → applyPhoneAudibility() → setHeadsetCallVolume():
      a Bluetooth headset → STREAM_BLUETOOTH_SCO (stream 6): 100% and above = its max, 0% = its lowest step
      a wired headset     → STREAM_VOICE_CALL, never under step 1
      no headset          → nothing on the phone: the website plays the call at that gain
  Until 12.11.2026 both headsets got STREAM_VOICE_CALL. While a call is on a Bluetooth headset Android drops every
  change of that stream (AudioPolicyManager "do not change in call volume if bluetooth is connected") - the slider
  changed nothing in the headset.
While it rings with music on, the frontend sends its "ringing while music plays" percent apart:
SET_GAIN { playbackGain: Output vol, ringingGain } (useInitGSM effect 5b), ringingGain 1 again on the answer.
  → a Bluetooth headset's 1 level holds the song too, so lowering it while it rang took the song down with the
    "tyyy" (until 19.11.2026). Now, from the dial until the answer with a song on (AudioManager.isMusicActive), it is
    the max - the song plays at the level it had between dials; the answer sets Output vol first (her voice), then
    the voice path's step back to full
  → no song: the headset is at Output vol from the dial on
  → CallController.applyRingingQuieter: the dial's own sound (the network's "tyyy", later her voice) goes down in the
    voice path - RootUtils.updateVoiceRxStep sets the mixer control "Voice Rx Gain" { step, every session, 20 ms }:
    step = round(5 x (1 - ringingGain)), 0 = full, 5 = the quietest (the audio driver's own sum,
    audio.primary.sdm660.so voice_set_volume -> platform_set_voice_volume). The song joins the headset's link after
    that step, so it keeps its level
  → the answer (STATE_ACTIVE) and the teardown set step 0 again - her first words at full level
  → a wired headset: its voice-call stream is the voice path's own volume, so Output vol x ringingGain while it rings
"Voice Rx Gain" has no read handler and reports its range as 0..-1, so tinymix never takes it (its range check) -
assets/set_mixer_ctl takes all 3 values in one call (`set_mixer_ctl 0 --set 0 <step> -1 20 -- Voice Rx Gain`).

"Mic vol" - how loud the lead hears the operator (useGSMStore.micVol, 0..4, 100% = the phone's own level)
  → SET_GAIN { micGain } → AudioWebSocketHandler.micGain → CallController.onMicGainChanged() → applyMicGain():
      the phone's own mic / a wired headset's mic → RootUtils.updateMicVolume: the codec's "DEC1..5 Volume" controls
        (1 dB a step), each one's own step + 20·log10(micGain) dB; teardownCall sets every step back
      a Bluetooth headset's mic → nothing: its sound goes from the Bluetooth radio straight into the voice DSP, no
        mixer control of the phone sits on that road. micVol = "bluetooth" goes to the website, its slider is off
  100% with nothing changed before is left alone - a call that never touched the slider executes no root command.
  "DEC1..5 Volume" are the sdm660 internal codec's names (the same codec "EAR_S" / "SPK" belong to); a phone without
  them answers micVol = "none" and the website shows that under the slider.
```

## One output for the call's sound (outreach-tool Dialer plan-09 task 5, 12.11.2026)

```
a headset paired to the phone (Telecom route BLUETOOTH / WIRED_HEADSET; before the call has a route: a headset is
connected) → the headset plays the call: the network's own ringback, then the lead's voice
  → AudioWebSocketHandler.isAudioToBrowserOn = false: no generated ringback, no downlink chunk goes to the website
  → tinycap keeps going - CallRecorder's tee still gets every chunk
no headset → the website is the output: the generated ringback while it rings, the downlink after the answer
```

Both outputs at once were the operator's double "tyyy": the headset played the network's ringback, the laptop the
generated one. The stream to the website also went over the phone's 2.4 GHz Wi-Fi, the radio its Bluetooth call link
shares - for the same reason a recording's upload waits for a free line (`CallRecorder.upload`).

## A dial the network sends no "tyyy" for (outreach-tool Dialer plan-09 task 38, 25.11.2026)

```
startAudioCapture → RingingWatch.start - until the answer or the hang-up, every 0.2 s
  AudioWebSocketHandler.lastDownlinkSoundAtMs: a sample of 250+ (of 32767) on the tinycap tap = a sound of the network
  a headset carries the call, the tap brings chunks, 4 s to connect + 6 s with no sound, "ringing while music plays" > 0%
    → RingbackTone.playOnce in the headset, 1 s on, 4 s off - until the network's sound
  only once the tap heard a ringing at this share before (isTapProven_<share>) - no 2nd "tyyy" on every dial
  the end → DIAL_QUALITY "🔈 DIAL rang 24 s · network sound none ... · own "tyyy" played 3 times · ringing share 100% · headset"
```

## Recording the operator's voice alone (outreach-tool Dialer plan-06 task 18, 25.11.2026)

`SET_RECORDING { isRecordEveryCall, isRecordOnlyMyVoice }` - the website sends `isRecordEveryCall: false` with it, so a build
from before records nobody. `CallRecorder.startOwnVoice`: `MultiMedia9 Mixer VOC_REC_UL` (slots 0 + 1) and nothing else, a
tinycap of its own on device 27 (`RootUtils.OWN_VOICE_DEVICE`; MultiMedia4 has no capture). MultiMedia1 stays as it is for the
website. None on the loudspeaker - it plays her voice into the mic. Measured on 3311, no headset: both voices -18 dB, this one
-90 dB with no word of the mailbox.

An uploaded recording goes into `recordings/played/` (the newest 50, `deleteOlderThan` covers them) - a play in the
headphones reads the phone's own copy.

## The phone's own call state + dialId (outreach-tool Dialer plan-09 task 8, 12.11.2026)

```
CALL_STARTED { number, dialId } / ANSWER_CALL { dialId } - the laptop's own id of the call
  → GsmInCallService keeps it per Telecom Call (onCallAdded for a dial, setRingingDialId for an answer)
  → CALL_CONNECTED { dialId } / CALL_ENDED { dialId } name the call they are about - the laptop skips the end of
    another call than the one on its card (a late CALL_ENDED of the call before ended the next dial's card)
CALL_STATE { callState: "idle" | "dialing" | "active" | "ringing", callNumber, callDialId, isRinging, ringingNumber,
             headset: "bluetooth" | "wired" | "none", micVol } - on every Telecom change, and inside every heartbeat
  → the server keeps it, the laptop's status poll reads it: its card ends up on the phone's state even when 1 event
    went missing (a call still on with "Ready" on the laptop, 09.11.2026)
SET_MIC_MUTED { isMuted } - the laptop's [Mute]: Telecom's own mute of the call's mic (the phone's / the headset's)
```

---

## Music during a call (outreach-tool's music panel, 2026-11-02)

The browser's music site plays muted inside outreach-tool and the phone plays the same song on the headphones
paired to it: `MusicPlayer.kt`, an Android `MediaPlayer` streaming the song's signed link. Commands over `/ws/cmd`:
`MUSIC_PLAY { songUrl, positionSec, volumePercent, title }` / `MUSIC_SEEK` / `MUSIC_PAUSE` / `MUSIC_VOLUME { percent }`
/ `MUSIC_STOP` / `MUSIC_RESUME` (the player that holds this songUrl plays on at once, else a play). A `callLogId` in
`MUSIC_PLAY` / `MUSIC_RESUME` = a call recording: the phone's own copy is played, `MusicCallLink` is not asked for the phone
link (its switch was 2-3 s of silence, 25.11.2026). The phone reports `MUSIC_STOPPED { reason }` when it stops on its own (slow internet, an error, a
service restart) and never resumes by itself. No start in 5 s, or 3 buffering stalls in 60 s, is only a wait: the song
goes on while the phone measures its own speed (`SpeedTest.kt`, up to 4 s each half): download on the song link itself,
upload to the VPS's `/api/speed-test`. A measured half below 1 Mbit/s down or 0.5 Mbit/s up, or no half measured at
all, stops it with `MUSIC_STOPPED { reason: "slow_internet", downloadMbps?, uploadMbps?, why }` - a half that failed is
left out. A failed half alone is no slow number: the download half reads the song link, the link that kept the song
waiting. Otherwise the song goes on, no event: on 2026-11-19 11:25 the song link's first answer took 10 s
(`IMediaHTTPConnection` in the system log) and the same link then measured 61.8 Mbit/s; later that day the song link
gave no download number and the upload measured 13.8 Mbit/s - a slow song server, not slow internet.

What a call does to the song, all confirmed on the Redmi with a Bluetooth headset:

| moment | what happens on the phone | why it is this way |
|---|---|---|
| between calls | since 20.11.2026 (`MusicCallLink.kt`, plan-03 task 20): while the song plays, the headset's call link (SCO, mono) - `MODE_IN_COMMUNICATION` + `startBluetoothSco`, opened raw (`RootUtils.setScoRawMode`: `settings put global bluetooth_sco_channel_<headset> 1` for every paired headset from `BluetoothAdapter.bondedDevices` - AudioDeviceInfo gives the call link a placeholder `00:00:00:00:00:00` on Android 10). The phone's EAR_S + SPK stay muted while it holds the link, the headset going away unmutes them. The song paused / stopped = back to A2DP (stereo). No SCO "connected" broadcast within 3 s of the start (`SCO_OPEN_TIMEOUT_MS`, `checkLinkOpened`) = the headset refused the link: `isLinkRefused` -> `closeLink` puts the song on A2DP and unmutes EAR_S + SPK until the next pause or play (a refused link stops the headset's A2DP at the request and the song plays nowhere). Level = the browser's "volume" percent | the dial switched the headset from A2DP to SCO: the link is up in ~60 ms, the headset's own switch kept the song quiet 2-3 s. A virtual-call SCO (the default) is closed by HeadsetService at a dial - raw is the same `connectAudio` Telecom calls, the dial finds it open |
| the dial (OFFHOOK) | the song is on the call link already (was: it moved there here); `liftMusicOnCallLink()` sets the music stream to max there, so 100% is as loud as the call | Android keeps a music level per output and the call link's entry sat at 10/15, 14 dB under the call |
| the ringing | the song keeps playing at its between-dials level (the headset at its max until the answer); only the network ringback drops, in the voice path ("Voice Rx Gain" step from the "ringing while music plays" percent) | the browser's effect 5b, only while `isCalling && !isConnected`; the headset's 1 level holds the song too, so lowering it took the song down as well (until 19.11.2026) |
| the answer (Telecom STATE_ACTIVE) | `CALL_CONNECTED` → the browser's "keep music on answer at": 0 = `MUSIC_PAUSE`, N = `MUSIC_VOLUME N` | OFFHOOK is the dial, not the answer |
| the hang-up | with a headset the end cue plays on the headset only: `teardownCall` keeps the phone muted, sets `MODE_NORMAL` and plays `end_call` routed like media (`CallSounds.play(isHeadsetRoute = true)`) - Telecom has closed the call link by then, the call route was the phone's own speaker. The browser resumes a pause it made / sends the "volume" percent again; Telecom closes the call link, `MusicCallLink` opens it again 0.5 s after the call is gone (`afterCall` from `teardownCall` + the SCO broadcast) | a call still on = it looks again every 0.5 s for 15 s; 5 closes in 30 s = the song stays on A2DP |

Two things that looked like "the phone ignores the slider" and were not:
- the player's usage: a `USAGE_MEDIA` player is muted by AudioService for the whole call (`PlaybackActivityMonitor:
  call: muting piid`) - `MusicPlayer.kt` is `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`
- the service's log tag was `GSM`, which this MIUI logd drops outright - every `MusicPlayer` line was invisible until
  the tag became `GsmGateway`

---

## Server logs

Server keeps a circular buffer of the last 200 log lines (meaningful events only, not audio chunks).

```
Frontend fetchLogs():
  → GET /api/gsm/logs
  → server: GET /api/logs?n=50
  → returns { logs: string[] }  (last 50 lines)
```

---

## Dual-SIM support

On startup, `GsmDialer.getSimAccounts()` queries `TelecomManager.callCapablePhoneAccounts`
and sends the list to the backend via `CommandWebSocketClient.sendEvent("SIM_LIST", ...)`.

Each SIM in that list holds `number` - the laptop shows it under the carrier label (two "Telekom.de" SIMs read the
same without it):

```
SIM table number (SubscriptionManager)  ──empty (MIUI hands an empty list)──▶  SimNumberReader.select (SharedPreferences)
                                                                                 ──empty──▶ ""
on connect, no call active ──▶ SimNumberReader.readMissing ──▶ own-number USSD per SIM without a number,
                               one SIM at a time (*135# Telekom, *#100# Vodafone, 20 s timeout)
                           ──▶ digits in the reply ──▶ SharedPreferences by the SIM's account id ──▶ SIM_LIST again
```

The server stores SIMs per device and returns them in `/api/gsm/status`.
The frontend (`useInitGSM.ts`) auto-selects the first SIM and exposes `simsRef`,
`selectedSimRef`, `selectSim()` for a SIM picker UI.

When `call()` is invoked, `simAccountId` and `simComponentName` are sent to the backend
and forwarded to Android, which passes the correct `PhoneAccountHandle` to `placeCall()`.

---

## placeCall() "Mobile network not available" — iterations

All failures share the same root cause: `TelephonyConnectionService.getPhoneForAccount` returns
null → Telecom immediately disconnects the call with `DisconnectCause(ERROR, "Phone is null, OUT_OF_SERVICE")`.

**Device context:** Xiaomi Redmi Note 7 (sdm660, MIUI Android 10), dual-SIM slot.
Slot 0: ABSENT (subId=1, iccId=...674563). Slot 1: LOADED/active (subId=2, iccId=...622364).
`gsm.sim.state = ABSENT,LOADED`. Default subId resolves to -1 (no default set).

**Iteration 1 — old simState check**
`telephonyManager.simState` checks the default subscription (slot 0 = ABSENT) → call rejected
before `placeCall()` is even called. Fixed: replaced with `callCapablePhoneAccounts.isNotEmpty()`.

**Iteration 2 — GsmConnectionService intercepting placeCall()**
`GsmConnectionService` was registered with `BIND_TELECOM_CONNECTION_SERVICE` intent filter.
When our app is the default dialer, Telecom routed `placeCall()` through our `ConnectionService`
first instead of `TelephonyConnectionService`. Our `GsmConnection.setDialing()` returned a dead
connection with no real modem. Fixed: removed `GsmConnectionService` and `GsmConnection` entirely
from the manifest — they are not needed for the DIALER role. Only `GsmInCallService` is needed.

**Iteration 3 — no PhoneAccountHandle → default subId=-1**
Without `EXTRA_PHONE_ACCOUNT_HANDLE`, Telecom picks the default voice subscription (subId=-1 on
this device) → `getPhoneForAccount` → `chosenPhone=null`. Fixed: always pass an explicit handle.

**Iteration 4 — handle built from callCapablePhoneAccounts has id=ICCID, not subId**
`callCapablePhoneAccounts.firstOrNull()` returns a handle with `id=89490240001956622364` (ICCID).
`TelephonyConnectionService.getPhoneForAccount` on this MIUI build resolves Phone objects by
subId string, not ICCID → still `chosenPhone=null`. Fix attempt: build handle manually with
`id=activeSubId.toString()` using `TelephonyConnectionService` component.

**Iteration 5 — activeSubscriptionInfoList returned wrong SIM (current)**
`activeSubscriptionInfoList.firstOrNull { it.simSlotIndex >= 0 }` returned the absent SIM
(subId=1, simSlotIndex from DB = -1 but list returned it with slot ≥ 0 on this MIUI build).
Result: `handle.id="1"` → wrong SIM → `chosenPhone=null`. Fix: `maxByOrNull { it.simSlotIndex }`
to pick the SIM in the highest slot index (slot 1 = active).

**Iteration 6 — no PhoneAccountHandle at all**
Passing ANY handle causes `TelephonyConnectionService.getPhoneForAccount` to fail on this MIUI
build regardless of what id is used. Solution: pass empty `Bundle()` with no handle — MIUI
resolves the SIM itself. Call connects for single-SIM scenario. ✅ (single SIM) ❌ (dual-SIM)

**Dual-SIM problem with iteration 6:** on a 2-SIM device, an empty Bundle causes Telecom to
enter `SELECT_PHONE_ACCOUNT` state (waiting for a SIM picker). Our `InCallService` never
answers the picker, so the call sits in `SELECT_PHONE_ACCOUNT` for the full "call duration"
then is CANCELED. `mCallState` stays 0 (IDLE), no ADSP voice path is created, tinycap
captures silence. Confirmed via `dumpsys telecom`: call stuck at `SELECT_PHONE_ACCOUNT → DISCONNECTED`.

**Iteration 7 — embed handle via `EXTRA_PHONE_ACCOUNT_HANDLE` in Bundle (WORKING)** ✅
The 3-arg `placeCall(uri, Bundle, PhoneAccountHandle)` form fails (iteration 4–5). But putting
the handle *inside* the Bundle as `EXTRA_PHONE_ACCOUNT_HANDLE` is different — it uses the same
2-arg `placeCall(uri, extras)` form and MIUI resolves it correctly.
`resolvePhoneAccountHandle()` priority: matching `simAccountId`/`simComponentName` → user's
default outgoing account → first available account. Call reaches the modem, ADSP voice path
is created, downlink audio flows.

**Current status: call connects. Dual-SIM selection from frontend works.**

---

## Historical direct Android PCM uplink experiments (HFP route works)

> Archived tests of **direct Android PCM injection** only. The later correction at the
> top of this README establishes that the old "slot-1 write blocked" diagnosis was a
> misread; the actual firmware rejection is `ADSP_EUNSUPPORTED`. Bluetooth HFP is a
> separate approved mic route and is confirmed working with a laptop USB mic.

tinyplay writing to pcmC0D19p is the VoiceMMode2 **RX** playback device — it plays audio
to the phone's earpiece/speaker, NOT into the GSM TX uplink. The `VoiceMMode2_Tx Mixer`
has no entry for any MM/VOIP/pcmC0D19 source — only physical mic interfaces (INT3_MI2S_TX etc.).

Full mixer dump during active call confirms: all `VoiceMMode2_Tx Mixer` entries are Off.
The only active route is `INT0_MI2S_RX_Voice Mixer VoiceMMode2 On Off` (earpiece downlink).

The ONLY path into VoiceMMode2 TX from software is `Incall_Music Audio Mixer MultiMedia*/MultiMedia5`
slot 1 (VoiceMMode2) — which the MIUI CAF kernel silently ignores on ELEM_WRITE (confirmed by
brute-force ioctl scan). Slot 0 (VoiceMMode1) writes succeed but the active call uses VoiceMMode2.

**Known dead ends for browser mic → remote party TX:**
1. `AudioTrack(USAGE_MEDIA)` + `Incall_Music Audio Mixer` slot 0 → routes to VoiceMMode1 (wrong session)
2. `Incall_Music Audio Mixer` slot 1 → kernel ignores ELEM_WRITE silently
3. tinyplay to pcmC0D19p → RX playback device, not TX; remote party hears nothing
4. `VoiceMMode2_Tx Mixer` has no MM/software source — only physical mics

**Iteration 7 — Incall_Music_2 Audio Mixer + tinyplay to MultiMedia1/MultiMedia5/VoiceMMode1/VoIP devices**
Set `Incall_Music_2 Audio Mixer MultiMedia1` slot 0 = On (succeeds, kernel does not block it).
Played white noise and 1kHz tone via tinyplay to pcmC0D0p (MultiMedia1), pcmC0D13p (MultiMedia5),
pcmC0D2p (VoiceMMode1), pcmC0D3p (VoIP), pcmC0D19p (VoiceMMode2). Remote party heard silence on
all devices. Full mixer dump during active call: `VoiceMMode2_Tx Mixer` has zero active entries.
`Incall_Music` controls are set but MultiMedia1 PCM is closed — no audio routed into TX.
Conclusion: `Incall_Music` DSP path does not connect to VoiceMMode2 TX on this MIUI CAF build
regardless of which PCM device or mixer control is used.

**Iteration 8 — confirmed the slot-1 block is systemic (all 2-slot voice TX controls)**
Tested `VoiceMMode2_Tx Mixer INT_BT_SCO_TX_MMode2` (numid 2014):
- slot 0 write → `On` (kernel accepts)
- slot 1 write → stays `Off` (kernel silently drops, same as Incall_Music)

This proves the slot-1 (VoiceMMode2) block is NOT specific to Incall_Music — it affects EVERY
2-element BOOL voice-TX kcontrol. The active call uses VoiceMMode2 = slot 1, so no userspace
write can ever route into it. Single root cause in the kernel ASoC platform driver.

**Corrected conclusion:** direct Android userspace PCM injection to the modem TX path is
unsupported on this device because the ADSP rejects the live-call TX tap. The earlier
slot-1/kernel diagnosis in these notes was incorrect (see the correction at the top).
This conclusion does not apply to firmware-approved external mic routes: Bluetooth HFP
with a USB mic connected to the laptop is confirmed to carry speech to the remote party.

### Obsolete kernel-patch proposal (superseded; do not follow)

This proposal was based on the disproven slot-1 diagnosis. A kernel patch cannot make the
closed ADSP accept a TX tap on a modem-owned CS call.

The slot-1 ELEM_WRITE is dropped in the MSM ASoC routing driver
(`sound/soc/msm/msm-pcm-routing-v2.c`, function `msm_routing_put_audio_mixer` /
`msm_pcm_routing_process_voice` or the matrix update path). The kcontrol write returns success
but the ADM (Audio Device Manager) matrix connection for session index 1 (VoiceMMode2) is never
committed to the ADSP.

To fix permanently:
1. Obtain kernel source for this exact build (Xiaomi lavender / sdm660, kernel 4.x CAF).
2. In `msm-pcm-routing-v2.c`, find where the 2-slot voice mixer writes iterate session indices
   and locate the guard that skips/no-ops index 1 (VoiceMMode2) — likely a session-state or
   `is_custom_stereo`/`voc_session` validity check that fails for the second mode.
3. Force the `adm_matrix_map` / `voice_set_route` call for the VoiceMMode2 session.
4. Build, package as a custom boot image (needs unlocked bootloader), flash.

The proposed `slot 1` fix was never validated and is superseded by the ADSP rejection
evidence above. Do not use this proposal as a current implementation plan.

**Current status:** direct PCM injection remains blocked; the confirmed CS uplink route for
the laptop mic is Bluetooth HFP. No kernel patch is expected to enable direct PCM injection.

---

## Known issues & decisions

**REMOTE_SUBMIX silence**
GSM audio on sdm660 never enters AudioFlinger during a call. REMOTE_SUBMIX consistently
returns RMS ~0.000044 (silence). Only tinycap via ALSA MultiMedia1 works.

**Historical direct-PCM and mixer diagnosis (superseded)**
`Incall_Music Audio Mixer MultiMedia1` was tried first for downlink — it injects MM1 playback
INTO the call uplink TX, not the reverse. The correct downlink control is `MultiMedia1 Mixer VOC_REC_DL`.
`Incall_Music Audio Mixer` was investigated as a possible uplink control, but the live CS
call does not accept that browser/AudioTrack PCM route. Do not treat it as an active uplink
implementation; use the firmware-approved HFP mic route for the laptop USB microphone.

**Mixer helper and corrected slot diagnosis**
The earlier notes below incorrectly treated a control as a two-slot VoiceMMode1/VoiceMMode2
control and attributed the direct-injection failure to a dropped slot-1 write. The control
was `SOC_SINGLE_EXT` (single-element); the displayed “two slots” were a diagnostic
misinterpretation. The actual direct-PCM failure is the ADSP rejection described at the top.
The bundled `set_mixer_ctl` helper supports named reads (`--get`) and indexed writes
(`--set <index> <value...> -- <control name...>`); `RootUtils` retains a `tinymix` fallback
when the helper is unavailable.

**AudioManager mode conflict (corrected)**
`startAudioCapture()` was setting `MODE_IN_COMMUNICATION + speakerphoneOn=false`,
overriding the call's `MODE_IN_CALL` setup just before capture. AudioManager mode changes
in AudioWebSocketHandler are now gated on `!isCallActive`; CallController also avoids
forcing speakerphone on so Telecom/HAL can retain the selected headset route.

**STREAM_VOICE_CALL volume=0 silences capture (fixed)**
REMOTE_SUBMIX taps the post-volume mixer output. Volume=0 yields silence even with the
correct mixer path open. Fixed: set STREAM_VOICE_CALL to max before starting capture.

**AudioContext sample rate mismatch (fixed)**
Browser default AudioContext is 48kHz. `createBuffer(..., 16000)` inside 48kHz context
triggers browser 3x upsampler → robotic/crackling audio. Fixed: `AudioContext({ sampleRate: 16000 })`.

**WS onclose setting isReady=false (fixed)**
`ws.onclose` was calling `setIsReady(false)` on every reconnect (alt+tab, etc.).
Fixed: removed it. The 2s status poll is the only authoritative source for device readiness.

**Audio replay after call ends (fixed)**
`onCallEnded` was not calling `stopPlayoutLoop()`. Buffer kept draining after hangup.
Fixed: `stopPlayoutLoop()` + `resetInboundAudioState()` called in `onCallEnded`.

**Pusher quota (historical fix)**
The old browser Pusher subscription path has been removed for GSM call/device events.
The current Android app sends events over `/ws/cmd`; the server forwards browser-facing
frames over `/ws/audio`. Android sends a 10s event heartbeat and OkHttp sends a separate
20s WebSocket ping; neither uses Pusher.

**SIGABRT in DefaultDispatcher**
Was caused by launching a new coroutine per audio chunk at 50/sec.
Fixed: playback uses `Channel<ShortArray>(capacity=64)` with a single consumer coroutine.
Do NOT revert to `scope.launch` per chunk.

**INSTALL_PARSE_FAILED**
Always use `./gradlew clean assembleDebug`. Do not put inline XML comments after
self-closing tags in `AndroidManifest.xml` — breaks Android 10 manifest parser.

**Log spam from audio loop**
Never call `MainActivity.log()` from the capture/playback loop. Use `Log.d()` only.
`MainActivity.log()` posts to UI thread at 50/sec which locks the ScrollView.

**Phone showing wrong status (earlier fix; lifecycle later changed)**
`requestPermissionsOnLaunchIfNeeded` was auto-dispatching SERVICE start on every launch,
causing phone to always show "Service Active" regardless of frontend state.
That launch-time dispatch was removed. Current behavior: when `/ws/cmd` connects,
`GsmService.onConnected` enters SERVICE-ready state if inactive. This sets the service
status but does not open call audio; call audio starts when a call starts. The frontend
may stop or restart SERVICE, and TEST remains an explicit command.

**SERVICE_STARTED event dropped silently (fixed)**
`cmdWsClient?.sendEvent()` returns early when `!isConnected`. WS not yet open when
service starts. Fixed: retry loop (10s deadline, 300ms poll) waits for `isConnected`.

**connectedDevices dropping isServiceActive on reconnect (fixed)**
Device entry was reconstructed with only `{ deviceToken, lastSeen, sims }` on reconnect,
dropping `isServiceActive`/`isTestActive`. Fixed: spread existing entry first.

**Kotlin trailing lambda bug (fixed)**
`WebSocketAudioClient(... , { packet -> handleAudioPacket(packet) })` — trailing lambda
attaches to the LAST parameter, which was `onCommand`, not `onAudioPacket`.
Fixed: use named argument: `onAudioPacket = { packet -> handleAudioPacket(packet) }`.

---

## WebSocket message schemas

### /ws/audio (audio relay)
```json
{
  "role": "browser | android",
  "deviceToken": "Xiaomi_2109119DG",
  "dir": "toAndroid | toBrowser",
  "codec": "pcm16",
  "seq": 42,
  "ts": 1234567890,
  "sampleRate": 8000,
  "audio": "<base64 PCM16 little-endian>"
}
```

The example rate is for browser-to-Android TEST microphone packets. Android-to-browser
phone-codec capture packets use 16 kHz. HFP call downlink is delivered to the laptop by
Bluetooth and is not represented by these Android PCM packets.

### /ws/cmd (command channel, Android only)

Android → server:
```json
{ "type": "event", "eventType": "CONNECTED_EXPLICIT|CONNECTED|SERVICE_STARTED|SERVICE_STOPPED|TEST_AUDIO_STARTED|TEST_AUDIO_STOPPED|CALL_STATE|CALL_CONNECTED|CALL_ENDED|INCOMING_CALL|INCOMING_CALL_ENDED|CALL_REPORT|CALL_LOG|DIAL_QUALITY|MUSIC_STOPPED|MUSIC_DROPS|MIC_SOURCE_CHANGED|RECORDING_UPLOADED|RECORDING_FAILED|SMS_OPT_OUT|...", "deviceToken": "...", "data": { "isServiceActive": true, "isTestActive": false } }
```

Server → Android:
```json
{ "type": "command", "cmdType": "CALL_STARTED|CALL_ENDED|ANSWER_CALL|IGNORE_CALL|REJECT_CALL|GET_CALL_LOG|UPLOAD_RECORDING|SET_RECORDING|SET_MIC_MUTED|SET_MIC_SOURCE|SEND_DTMF|START_SERVICE|STOP_SERVICE|START_TEST|STOP_TEST|SET_GAIN|REBOOT_PHONE|MUSIC_PLAY|MUSIC_RESUME|MUSIC_SEEK|MUSIC_PAUSE|MUSIC_VOLUME|MUSIC_STOP|SEND_SMS", "data": { "number": "...", "simAccountId": "...", "limit": 50, "playbackGain": 0.7, "songUrl": "...", "positionSec": 0, "volumePercent": 100, "percent": 100 } }
```

`MAKE_CALL` and `CALL_START` are aliases for `CALL_STARTED`. `AUDIO_CHUNK` is a legacy
command-channel type; current audio uses `/ws/audio`.

## Audio format

| Direction / path | Format in the current code |
|---|---|
| Android → browser, phone-codec capture | Mono PCM16 little-endian, 16 kHz; 320 samples per 20 ms chunk |
| Browser → Android, TEST mic | Mono PCM16 little-endian, downsampled to 8 kHz; the 512-sample ScriptProcessor callback is about 32 ms at the 16 kHz AudioContext rate, producing about 256 samples per packet |
| Carrier-call HFP downlink | Delivered by Bluetooth to the laptop; it does not use the Android `/ws/audio` PCM playback path |

Audio packets carry base64 PCM in JSON frames. The `sampleRate` field is direction-dependent (8 kHz or 16 kHz).
`AudioWebSocketHandler` currently does not read the incoming `sampleRate` or resample the decoded PCM. In TEST mode
the Android `AudioTrack` is configured for 16 kHz, while the browser sends 8 kHz; this is a code-level rate mismatch
and its audible effect has not been measured here. The legacy 8 kHz carrier-call PCM writer is disabled, so this
does not change the live HFP call route or the separately reported received-audio clipping.

---

## Historical iterations to use website PCM (direct Android uplink injection)

These archived experiments predate the confirmed laptop USB-mic-over-HFP route and are
not the current call-uplink design. Their direct PCM injection conclusions do not apply
to the Bluetooth HFP mic path.

> The historical notes in this section include a disproven “slot 1 is blocked” diagnosis
> and claims that PCM injection worked end-to-end. Do not use them as current findings:
> the live modem-call TX tap was rejected by the ADSP, and Android's live-call playback
> path now returns before opening the legacy PCM writer. See the corrected summary above.

The following records historical attempts and their former conclusions. It is retained for
context only; see the current call paths and corrected diagnosis above.

### Disproven historical mixer interpretation (archive only; not current findings)

```
1689  BOOL 2  Incall_Music Audio Mixer MultiMedia1   On  Off   ← slot 0 = VoiceMMode1 (ON), slot 1 = VoiceMMode2 (OFF)
1691  BOOL 2  Incall_Music Audio Mixer MultiMedia5   On  Off   ← same
1877  BOOL 2  INT0_MI2S_RX_Voice Mixer VoiceMMode2   Off On    ← this device's call is on VoiceMMode2 (slot 1)
2021  BOOL 2  VoiceMMode2_Tx Mixer INT3_MI2S_TX_MMode2  On Off ← TX mic path is INT3_MI2S_TX
```

The following slot interpretation was part of the disproven diagnosis. The apparent two-slot
display was a `tinymix` artifact for a single-element control; do not infer active call routing
or attempt to enable a VoiceMMode2 slot from this dump.

### Disproven historical theory: why tinymix can't set slot 1

`tinymix` calls `mixer_ctl_get_array()` before writing. MIUI's tinyalsa build has a broken
`mixer_ctl_get_array` that fails on 2-slot BOOL controls — returns error, leaves slot 1 Off.
Confirmed: `tinymix 1689 1 1`, `tinymix 1689 On On`, `tinymix 'Incall_Music...' 1 1` — all fail.

### Historical proposed mixer workaround (not a fix for call PCM injection)

Must use `SNDRV_CTL_IOCTL_ELEM_WRITE` directly via ioctl — reads current value, sets target slot,
writes back. Bypasses `mixer_ctl_get_array` entirely. Source: `native/set_mixer_ctl/set_mixer_ctl.c`.

**Current status: built, in `app/src/main/assets/set_mixer_ctl`.** GsmService unpacks it again whenever the build's
copy differs (AndroidGSM's files stay on the phone across `adb install -r`). Since 19.11.2026 it takes more values
after `<elem_idx>` in 1 call - "Voice Rx Gain" needs { step, session, ramp } at once. Without it
`RootUtils.setMixerElem()` falls back to tinymix slot 0 only.

To rebuild:
```bash
NDK=/home/kali/android-sdk/ndk/android-ndk-r27c ./native/set_mixer_ctl/build_arm64.sh
# then rebuild the APK: ./gradlew clean assembleDebug (an incremental build after the rename makes a 160 KB APK)
```

### Approaches tried and failed

1. **`AudioTrack(USAGE_MEDIA)` + tinymix slot 0** — routes to VoiceMMode1, call is on VoiceMMode2.
   Injection is active but goes to the wrong voice session. Remote party hears nothing.

2. **`VoiceMMode1_Tx Mute` / `VoiceMMode2_Tx Mute` via tinymix** — these control names don't exist
   on this device. `Voice Tx Mute` and `Voice Tx Device Mute` exist but are INT type, not BOOL.
   Hardware mic muting was failing silently — phone mic may still bleed.

3. **tinymix with multiple value syntax** — `tinymix 1689 1 1`, `tinymix 1689 On On` — all rejected.
   The broken `mixer_ctl_get_array` is called before any write attempt regardless of syntax.

4. **Objective-C / low-level binary patching** — explored writing raw ARM64 shellcode to call ioctl
   directly. Rejected: no compiler available on device, no NDK installed at the time, no busybox.

5. **set_mixer_ctl ioctl binary built and tested** — slot 0 writes work. Slot 1 writes return
   OK but value never changes in tinymix. Confirmed: `ELEM_WRITE` for slot 1 is silently ignored
   by this kernel on ALL 2-slot BOOL controls (`Incall_Music`, `VOC_REC_DL`, `VoiceMMode2_Tx Mixer`).
   This is NOT limited to active-call state — tested outside a call too. The kernel simply never
   applies slot 1 writes for these controls on this MIUI CAF build.

6. **Historical claim: direct PCM write to pcmC0D19p made uplink work — disproven**
   Device 19 = VoiceMMode2 (playback+capture). Format: S16_LE, mono, 8kHz.
   `exec tinyplay /proc/self/fd/0 -D 0 -d 19` writes browser mic PCM to the call TX uplink.
   Pipe kept alive with `exec` (replaces su shell so Java app's outputStream stays connected).
   Hardware mic muted via `VoiceMMode2_Tx Mixer INT3_MI2S_TX_MMode2` slot 0 = 0.
   CALL_CONNECTED sent after tinyplay starts → browser receives it → browser starts mic capture.
   **Status: uplink pipeline works end-to-end. Remote party hears silence instead of browser mic
   because browser mic audio is not arriving at Android over /ws/audio.**

7. **Downlink (remote party → browser) still broken** — tinycap on device 0 captures
   MultiMedia1, which requires VOC_REC_DL slot 1 (VoiceMMode2) to be set. Slot 1 is always Off
   (kernel ignores writes). tinycap runs but captures silence (RMS ~0.000).
   pcmC0D19c (VoiceMMode2 capture) is exclusively locked by the modem — can't open from userspace.
   Pre-priming VOC_REC_DL before dialing also doesn't work — slot 1 never sticks regardless.

8. **Browser mic audio not arriving at Android** — CALL_CONNECTED is sent, browser receives
   `gsm:call-connected` via Pusher, sets `isCallActive=true`. `startMicCapture()` fires when
   the first downlink audio packet arrives in `ws.onmessage`. But downlink is silence (see #7),
   so `startMicCapture()` never triggers. Chicken-and-egg: browser waits for downlink audio to
   start mic, but downlink is broken. Fix: `onCallConnected` in useInitGSM.ts must call
   `startMicCapture()` directly instead of waiting for the first audio packet.

### Superseded historical next steps (do not execute)

1. **Frontend fix** (useInitGSM.ts): `onCallConnected` must call `startMicCapture()` directly —
   not wait for first downlink audio packet. The browser currently only auto-starts mic when
   it receives a WS audio packet with `isCallActiveRef.current=true`.

2. **Downlink fix** — tinycap on device 0 captures silence because VOC_REC_DL slot 1 is Off.
   The kernel won't let us set slot 1. The only remaining option not yet tried:
   reading directly from the ALSA PCM device that VoiceMMode2 RX writes to, without going
   through the MultiMedia1 mixer route. Need to find which PCM device (not pcmC0D19c which is
   capture-exclusive) carries the VoiceMMode2 downlink in a readable way.

### Correct TX mute control names (confirmed from live dump)

```
VoiceMMode2_Tx Mixer INT3_MI2S_TX_MMode2  (numid 2022) BOOL slot 0 — hardware mic TX
```
Setting slot 0 = 0 disconnects phone mic from VoiceMMode2 TX uplink.
Restore on call end: set slot 0 = 1.

---

## Native binaries

```
native/set_mixer_ctl/
  set_mixer_ctl.c      Source. Uses sound/asound.h SNDRV_CTL_IOCTL_ELEM_WRITE directly.
  build_arm64.sh       NDK r27 build script. Output → app/src/main/assets/set_mixer_ctl.
                       Run: NDK=/path/to/ndk ./native/set_mixer_ctl/build_arm64.sh
app/src/main/assets/
  set_mixer_ctl        Pre-built arm64 PIE ELF. Bundled in APK. GsmService unpacks to
                       filesDir on first run and sets RootUtils.nativeBinDir.
```

CLI syntax (manual mixer changes are device-specific; this is not a call-uplink path):
```bash
set_mixer_ctl <card> --get <control_name...>
set_mixer_ctl <card> --set <elem_idx> <value...> -- <control_name...>
```

---

## Docs (frontend integration)

The files below are in-repository context copies: `server.ts` and API route copies mirror
the outreach-tool backend, while `useInitGSM.ts` mirrors the frontend. Commits here do not
change those deployed copies.

```
docs/realtime-audio/
  server.ts              Express + WebSocket server (VPS). Handles /ws/audio, /ws/cmd, state frames to the browser.
                         Circular log buffer (200 lines). GET /api/logs, POST /api/commands.
  useInitGSM.ts          React hook: device discovery, WebSocket event frames and audio,
                         call/hangup/DTMF, SIM picker, service/test control, gain, logs.
  nextjs-api-routes/
    call-started.ts      POST /api/gsm/call-started → sends CALL_STARTED command over /ws/cmd
    call-ended.ts        POST /api/gsm/call-ended   → sends CALL_ENDED command over /ws/cmd
    send-dtmf.ts         POST /api/gsm/send-dtmf    → sends SEND_DTMF command over /ws/cmd
    status.ts            GET  /api/gsm/status        → polls device liveness, sims[], isServiceActive, isTestActive
    commands.ts          POST /api/gsm/commands      → generic command proxy to /api/commands
    send-audio-chunk.ts  POST /api/gsm/send-audio-chunk → legacy AUDIO_CHUNK proxy; Android currently ignores this command
    logs.ts              GET  /api/gsm/logs           → proxies last 50 server log lines
```

---

## AI instructions

- Do not create doc files
- Update only the changed parts of code, not full files
- Reply concisely
- Always use `./gradlew clean assembleDebug` for builds targeting a device
- All `MainActivity.log()` calls go to logcat tag `GSM` — use `adb logcat -s GSM:D` to debug
- High-frequency events (audio chunks) must use `Log.d()` not `MainActivity.log()` — the latter posts to UI thread
- Primary audio path: `AudioWebSocketHandler` via `/ws/audio`. `AudioStreamHandler` is legacy — do not use.
- Android commands come via `CommandWebSocketClient` over `/ws/cmd`, not Pusher
- `callEndedCallback` is set once in `GsmService.onCreate` — do not override it in `handleCallStarted`
- Playback channel (`Channel<ShortArray>`) must remain single-consumer — no `scope.launch` per chunk
- AudioManager mode changes in `AudioWebSocketHandler` must be gated on `!isCallActive`
- tinycap WAV header is 44 bytes — always skip before reading PCM
- Use `set_mixer_ctl` through `RootUtils.setMixerElem()` when an indexed element or multiple values are required; retain the `tinymix` fallback for builds without the binary. Do not infer a control's element count from the old tinymix `BOOL 2` display.
- To rebuild set_mixer_ctl: `NDK=/home/kali/android-sdk/ndk/android-ndk-r27c ./native/set_mixer_ctl/build_arm64.sh`
- set_mixer_ctl is unpacked from assets by GsmService.onCreate() — do not hardcode /data/local/tmp paths
- SERVICE-ready state starts when the command WebSocket connects; TEST starts explicitly by frontend command
- `SERVICE_STARTED` event uses retry loop (10s, 300ms poll) — do not remove it
- `stateProvider` lambda in `CommandWebSocketClient` carries live `isServiceActive`/`isTestActive`
- Trailing lambda in Kotlin attaches to the LAST parameter — always use named args for non-last lambdas
