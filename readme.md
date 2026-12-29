# Android GSM Gateway

Android foreground service that exposes **real GSM calls** to a browser via
**WebSocket** (audio + commands + browser-side call state frames). No Pusher since 06.11.2026.

Phone = modem. When the command-channel WebSocket connects (`/ws/audio?role=android-cmd`), the phone enters SERVICE-ready state automatically; the frontend can stop/restart SERVICE and explicitly start TEST.

## 🗺️ Sections

Read the sections your task touches IN FULL - `CLAUDE.md` "0. Read first" maps a task to them. A new topic: grep
this file first, extend the section that has it - 1 topic = 1 section.

- **Before any phone step:** ⛔ STOP - direct Android PCM injection · ⛔ The trap of 09.12.2026 (reboot / recovery /
  Magisk / boot image / Format Data)
- **Keep it running, no USB:** AndroidGSM starts again after any stop · Auto-update · Read the phone's
  log - no USB · The phone's own log on the website (same topic as the one before it - merge pending) · A USB cable
  opens no window
- **Laptop link:** Bluetooth to the laptop - it connects by itself (its last 2 bullets: silent both ways = the laptop's
  stale sound link, and the laptop's yes with no window) · Confirmed laptop USB mic over Bluetooth
- **Website mic without a Pi:** The phone abroad - every road · Historical direct Android PCM uplink experiments ·
  Historical iterations to use website PCM
- **Setup:** First-time setup · Config · Install and update AndroidGSM · In-app setup · Native binaries
- **A dial:** GSM call audio paths · Call flow (SERVICE mode) · Incoming call · Call log on open · TEST mode flow ·
  Gain control · One output for the call's sound · A dial the network sends no "tyyy" for · Recording the operator's
  voice alone · The phone's own call state + dialId · Music during a call · Dual-SIM support · placeCall() "Mobile
  network not available"
- **VPS down - what works, what does not:** Why gsm-outreach-tool is required
- **Reference:** Architecture · Server logs · Known issues & decisions · WebSocket message schemas · Audio format ·
  Docs (frontend integration) · the last section (for an AI)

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
1. ❌ "slot 1 (VoiceMMode2) write silently dropped" — the cited TX control is
   `SOC_SINGLE_EXT` (single-element); the "2 slots" `tinymix` showed for it were a display artifact.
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

Since 08.12.2026 (outreach-tool Dialer plan-09 task 67) the QR also holds `SIM_PINS` `{ "<SIM_LIST id>": "<PIN>" }` once
a SIM PIN is typed under that SIM in the gear menu. The phone keeps it in prefs `androidgsm_sim_pins` (a QR without
`SIM_PINS` keeps the PINs scanned before) and `SimPinEntry` types it after every reboot - see the component list.

Since 09.12.2026 (plan-09 task 76) the gear menu shows NO QR while a SIM with its PIN lock on has no PIN typed under it -
a QR scanned with an empty PIN box left SIM 1 locked after the next reboot ("SIM 1 waits for its PIN - none kept"), and
abroad nobody types it. The lock comes from the phone: SIM_LIST `isPinLockOn` per SIM (`RootUtils.selectPinLockBySlot`
reads `mIccLockEnabled` per slot from `dumpsys activity service com.android.phone`). A SIM with its lock off shows
"PIN off on this SIM", no box. No `isPinLockOn` (an older build, no root) = the PIN is asked.

No scan again for a PIN: 1.5 s after the last digit the gear menu sends `SET_SIM_PINS { simPins }` over the command
socket (`useSendSimPinsToPhone`) -> `ConfigStore.insertSimPins` -> `SimPinEntry.enterNow` (a SIM that waits for its PIN
gets it now) -> SIM_LIST again with `isPinKept` (a PIN kept for that SIM, never refused) -> the box reads "✓ PIN kept on
the phone". Neither the VPS nor the phone logs the PIN - only the count.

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

## Install and update AndroidGSM

**Update = a push.** Every push to `production` -> GitHub Actions `.github/workflows/apk.yml` builds the APK -> the VPS
-> SELF_UPDATE -> the phone installs it as root, nobody at the phone, no USB, no button. ⚙ Logs shows
"⬆️ Updated <old> -> <new>" (works since 08.12.2026 17:06 - see "Auto-update", with the VPS down the phone takes the
GitHub release instead). The new build starts
20 s after the install by itself, screen off too (`RootUtils.installUpdate`, since 08.12.2026 18:00) - before it MIUI
held the start until somebody turned the screen on.

**USB only once:** a phone with no AndroidGSM yet, or a phone whose build was signed with another key. Always `clean`
(an incremental build made a 212 KB APK, 08.12.2026). `pm install` as root skips MIUI's "Install via USB" dialog:

```bash
adb devices -l   # fac2c97 = the Redmi Note 7 - the install names it, another phone may be on the cable
./gradlew clean assembleDebug
cat $(ls -t app/build/outputs/apk/debug/*.apk | head -n1) | adb -s fac2c97 shell "cat > /data/local/tmp/androidgsm-usb.apk"
adb -s fac2c97 shell "su -c 'pm install -r -d /data/local/tmp/androidgsm-usb.apk'"
```

A phone with no root yet: `adb install -r <apk>` and tap "Install" on the phone.

## Read the phone's log - no USB (since 08.12.2026)

Every line AndroidGSM logs reaches the VPS (`PhoneLogForwarder`, see "The phone's own log on the website"):

- **/dialer -> ⚙ -> Logs:** the VPS lines + the phone's lines as `📱 [dd.mm HH:mm:ss] <line>` (the phone's own time)
- **The laptop (outreach-tool repo):** `python3 .claude/tools/gsm-logs.py --from "08.12 17:30" --to "08.12 17:45"`,
  `--grep "Update"`, `--tail 200`
- **Android's own log** (Bluetooth, dials, MIUI - other processes, root reads them): POST `/api/commands`
  `GET_PHONE_LOGCAT { lines, grep }` -> `🪵` lines in the same Logs
- **The version the phone runs:** each connect line - "event: CONNECTED_EXPLICIT from <device> (AndroidGSM <versionName>)"
- **The phone offline:** its lines wait in `phone-log-unsent.txt` on the phone and arrive at the next connect

`adb logcat -s GsmGateway:D CmdWS:D` still works with a cable (not `GSM` - MIUI's logd drops that tag), but the phone's
logcat keeps ~20 min only.

## Bluetooth to the laptop - it connects by itself (plan-09 tasks 66, 72, 73, 81)

The laptop is the phone's headset: a dial's uplink is the laptop's mic over the Bluetooth call link (HFP). The phone keeps
that link up by itself, nobody taps "pair" or "connect" on the phone (`BluetoothTrust`, every GsmService start):

```
the laptop asks to pair (or pairs again)
   ▼
BluetoothTrust pairingReceiver ──▶ RootBluetooth "confirm" as root ──▶ paired, no dialog, no code
   ▼  BOND_BONDED
trust(device): bluetooth_headset_priority_ + bluetooth_a2dp_sink_priority_<address> = 1000 ──▶ calls + music, no confirm
BluetoothBondBackup.keep: the pairing's key copied to the phone's own file, 5 s after the bond
   ▼
every 60 s with no call link: Bluetooth on (turned on if off) ──▶ BluetoothHeadset.connect(the last call link device)
   ▼
"🔵 Bluetooth: call link to kali asked for" in ⚙ Logs, the laptop's card shows the phone (pactl list cards: bluez_card)
```

- **A pairing lost at a reboot** (Android 10 drops it when the laptop knocks in the 1st second): the copy goes back,
  Bluetooth restarts ~5 s - "the pairing with <address> was gone after a reboot - put back from the phone's own copy"
- **The laptop holds a newer key** (its "connect" fails the key check): Android deletes the pairing, the laptop pairs
  again, the phone confirms it by itself, the new key is copied. The old copy stays out while the device pairs fresh
  (`FRESH_PAIRING_MS`) - 08.12.2026 17:41:28 it went back in the middle of a new pairing
- **[CALL] test:** `MusicCallLink` opens the call link as a virtual call (`startBluetoothScoVirtualCall`) - with no dial on,
  Android 10 turns the raw-mode link down ("isScoAcceptable: rejected SCO, inCall=false", 08.12.2026 17:41:56)
- **No link:** the laptop's log `journalctl -u bluetooth` "Hands-Free unit failed connect: Permission denied" = the
  phone refused the key - read the phone's `GET_PHONE_LOGCAT` with grep `40:1A:58` for the minute
- **A link left open with no dial** (outreach-tool plan-09 task 81): the website hangs up a dial ~3 s in, while Telecom
  still retries the link -> Telecom keeps it up after the call (`going to AudioConnected`), the laptop's PipeWire sends
  its mic into it (`journalctl --user`: "sco-sink: mSBC/LC3 buffer overrun, dropping data" every 256 ms) -> the next
  dial on it is silent both ways (Telecom: "HFP audio already on. Skipping connecting."). `CallLinkRepair` asks
  `BluetoothTrust.reconnectCallLink` (disconnect + connect) at 3 checks:

```
onCallEnded + 3 s      the link's sound up, no call, no song on the link   ──▶ reconnect
onDialStarting         the same, 1.5 s+ after the last call ended          ──▶ reconnect while it rings
onRouteChanged         the dial rings on EARPIECE, BLUETOOTH in the mask   ──▶ reconnect (once per dial)
   ▼
"🔵 Bluetooth: call link to kali opened again - <why>" in ⚙ Logs ──▶ GsmInCallService.routeCallToBluetooth()
```

- the link's state is checked after the disconnect: a link never dropped logs "not dropped", never "opened again"
- connect is asked twice when the 1st one gives no link in 4 s - the laptop may knock on its own in the same second
- "⚠️ Bluetooth: the call link's sound is up again with no dial" 1 s after a reconnect = Telecom opened the link again
  by itself - the next dial's checks reconnect it
- **The laptop's mic in a dial** (outreach-tool plan-09 task 82): the call link is a mono capture stream on the laptop
  (`media.role` Communication). WirePlumber remembers its mic: `easyeffects_source`, the raw Fifine T683 while
  EasyEffects is down (the next mic by priority, 2009 - the muted built-in mic is 2000). 09.12.2026 16:18 the lead heard
  nothing: `easyeffects_source` stood at 27% (-33.69 dB) - your voice reached the phone ~50x quieter. The laptop's fix
  (`~/Documents/txt/setup.txt`, EasyEffects step):

```
mic-volume-guard.service   pactl subscribe ──▶ easyeffects_source back to 100% after any change (a page's auto gain)
easyeffects.service        Restart=always, 3 s ──▶ a crash = the raw Fifine for ~3 s, then EasyEffects again
                           journalctl --user -u easyeffects ──▶ the crash's signal ("status=11/SEGV")
EasyEffects chain          rnnoise -> equalizer -> autogain (back 09.12.2026 17:59, his pick: "results was a bit
                           better when it was autogain" - the 2 crashes were never tied to it, a crash costs ~3 s)
   ▼
the phone after the hang-up: "🎙 your voice: loudest 0.5 s -NN dBFS" (VoiceLevel) - a ⚠️ under -50 dBFS
```

- **Silent both ways - the laptop's Bluetooth holds a stale sound link** (09.12.2026, his words: _"leads don't hear me
  and I don't hear them"_). Signs, all at once: the lead hears nothing, the laptop gets no "tyyy" / no voice, ⚙ Logs
  "🔈 DIAL rang ... loudest 9634" (the phone heard the network) + "⚠️ 🎙 your voice reached the lead near silent: -96
  dBFS". The laptop's kernel log (`journalctl -k | grep hci0`) holds "Ignoring HCI_Sync_Conn_Complete event for existing
  connection" at the start (15:38, 15:44) and "SCO packet for unknown connection handle" at every dial after it - the
  Realtek RTL8852BU drops the dial's sound as a link it never opened. Measured on the laptop during a 3311 dial (`parec`
  on `easyeffects_sink.monitor`): zeros / a flat -44 dB hiss, on mSBC and CVSD alike. Not the cause (each tested
  09.12.2026): the codec, the phone (a phone reboot changed nothing), WirePlumber, `bluez_input` volume (100%)

```
the fix (laptop, no dial on)      bluetoothctl power off ; bluetoothctl power on
   ▼
the phone lost the laptop pairing -> BluetoothBondBackup puts it back -> the phone pairs again
   ▼
the laptop's yes, no window       bt-auto-connect.service (~/.local/bin/bt-auto-connect.py, setup.txt Bluetooth step):
                                  BlueZ's default agent, yes to 20:F4:78:DB:0F:60 only, no to every other device
   ▼
3311 dial: the robot -10..-15 dB on the laptop, the phone's "🎙 your voice" a number again (17:35, 09.12.2026)
```

- **"I heard nothing" on 1 dial - which half** (10.12.2026, his words: _"+4930887163333 today at 11:45 I heared
  nothing"_). That dial: "🔈 DIAL rang 12 s ... loudest 9594" (the ringing came), "🎙 your voice: loudest 0.5 s -15
  dBFS", route `BLUETOOTH` the whole 21 s, the phone's Android log at the answer = a normal HFP `AudioOn` to the laptop,
  the laptop's links = the same as the dials before and after it that he heard. Nothing measured what the lead's end
  sent after the answer - DialQualityLog now does, on the same tap the ringing came through:

```
the answer   ──▶ DialQualityLog.start ──▶ AudioWebSocketHandler.startLeadVoiceLevel (not while a "both voices"
                                          recording has VOC_REC_UL on MultiMedia1 - his voice is in the tap then)
the hang-up  ──▶ "🔉 lead's voice: loudest 0.5 s -NN dBFS"
                 "⚠️ 🔉 lead's voice reached the phone near silent" (under -50 dBFS) = the lead's end sent nothing
                 a voice here + he heard nothing = the phone -> Bluetooth -> laptop part lost it
```

- **Never, while he dials:** `systemctl --user restart wireplumber` - 3 restarts 17:00-17:04 (09.12.2026) and the phone
  lost the laptop pairing, ~3.5 min with no link. **Never** a codec switch (mSBC / CVSD) for silence - both gave the same
  silence. Test with no lead: a 3311 dial through the VPS + the `parec` level above - the robot's voice peaks above -20 dB


## The phone abroad - every road for the website mic without a Raspberry Pi (08.12.2026)

His ask 08.12.2026: _"think about wrokarounds here and all possible ways to call from other wifi other country but phone
still picks up mic from website without having to have raspberry pi"_ + _"maybe I can use VPS in order to "trick" phone to
believe that it's kali linux on raspbery pi"_. Nothing below is built or tested - each road names its first test.

**The rule every road has to pass** (the STOP section at the top): this phone's voice DSP takes a dial's mic only from a
hardware route - its own mic, a wired / USB headset mic, a Bluetooth HFP mic. PCM pushed in by software (AudioTrack,
tinyplay, a kernel TX tap) is refused (`ADSP_EUNSUPPORTED`). So every road either IS one of those routes, or makes the
phone believe one is plugged in.

**Why the VPS can never be the Bluetooth headset:** Bluetooth is a radio link between 2 radios ~10 m apart. On this phone
the headset's call audio does not even pass through Android: the Bluetooth radio -> SLIMbus (`SLIM_7_TX`) -> voice DSP. No
software layer of the phone sees it, so no software (VPS, NetHunter, a virtual controller like AOSP's rootcanal) can feed
it - the DSP would read silence from the radio. NetHunter on the same phone shares that 1 radio, and a radio never pairs
with itself.

**Why USB is the layer that CAN be faked:** a USB headset's mic passes through the phone's own Linux kernel
(snd-usb-audio) and the audio HAL hands it to the DSP - that hand-over is the approved USB route. Linux can create a USB
device that exists only in software. So the phone can believe a USB headset is plugged in, and that headset's mic plays
the website mic that already arrives over `/ws/audio`.

```
1. VIRTUAL USB HEADSET INSIDE THE PHONE  - 0 hardware, the cleanest sound, needs a custom kernel
   website mic -> /ws/audio -> AndroidGSM -> ALSA playback of a UAC2 gadget (f_uac2)
                                              -> dummy_hcd (a USB host + device inside 1 kernel)
                                              -> snd-usb-audio: "a USB headset with a mic is plugged in"
                                              -> audio HAL routes the dial's mic to USB -> DSP -> SIM -> the lead
   needs:   CONFIG_USB_DUMMY_HCD + CONFIG_USB_CONFIGFS_F_UAC2 - the MIUI kernel has neither, a custom lavender kernel
            (same Android 10 base) builds them; flashed once through root
   1st test: a USB-C headset on the phone in a dial -> the lead hears its mic (proves the USB route on this HAL),
            then the kernel

2. LOOPBACK CABLE  - a ~3 EUR TRRS cable + 2 resistors (line level -> mic level), no other device
   website mic -> AndroidGSM plays it as media on the headphone jack -> the cable feeds it back into the jack's own
   mic pin -> the phone sees a wired headset, its mic = the website mic
   needs:   tinymix routing - the lead's voice muted on HPHL/HPHR, the media on them; the echo filter takes its
            reference from the lead's voice only, so it leaves the media alone
   1st test: the cable + any music played during a dial -> does the lead hear the music

3. SPEAKER NEXT TO THE PHONE'S MIC  - 0-10 EUR, the roughest sound, the easiest test
   website mic -> AndroidGSM plays it on a small Bluetooth speaker taped to the mic (A2DP, music only - no call link),
   or on the phone's own loudspeaker with tinymix -> the phone's own mic picks it up
   risk:    room sound, the noise filter clips words, ~0.3-0.5 s delay
   1st test: today's dial already showed the mic hears a voice through a wall at -15 dBFS - 1 cm is far easier

4. VOWIFI IN SOFTWARE  - no phone audio at all, the SIM only signs in
   the laptop or VPS opens Telekom's Wi-Fi calling (IKEv2 to the ePDG, then SIP + RTP to IMS); the SIM answers the
   EAP-AKA challenges, relayed by AndroidGSM through root (getIccAuthentication)
   risk:    Telekom may accept only listed devices, a large build (open source start: SWu-IKEv2), the tariff needs WLAN Call
   1st test: does this SIM's tariff show "WLAN Call" in the Telekom app

5. NO PHONE AT ALL  - the dial leaves from a number that is not this SIM
   a) a USB LTE modem with voice over USB audio (Quectel EC25 / SIMCom SIM7600) holds the SIM and plugs into the
      laptop - the SIM travels with the laptop (EU roaming), the laptop mic goes in as a USB sound card
   b) a VoIP number (sipgate / Telnyx) in the browser over WebRTC - the caller ID is a VoIP number, KYC applies
```

Ranking by "no Raspberry Pi, the SIM stays in this phone at home": 1 (best sound, kernel work) > 2 (cheapest, routing
work) > 3 (quickest test, worst sound) > 4 (largest build).

**Tested 09.12.2026 - roads 1 and "the DSP proxy port" are closed on this phone:**
- Road 1 (virtual USB headset): `/vendor/etc/audio_platform_info.xml` sets `SND_DEVICE_IN_VOICE_USB_HEADSET_MIC
  interface="USB_AUDIO_TX"` = USB offload (`CONFIG_SND_USB_AUDIO_QMI=y`) - the DSP takes a dial's USB mic straight from
  the phone's own USB controller, a dummy_hcd device has none. The kernel (Predator Stormbreaker) also refuses unsigned
  modules (`CONFIG_MODULE_SIG_FORCE=y`). NetHunter adds no route - its USB functions face another computer
- DSP proxy port (pcm 6 "AFE-PROXY RX"): the driver (`msm-pcm-afe-v2.c`) gets "write done" from the DSP at once, so a
  feeder has to pace itself (a paced NDK helper played 12 s in 12 000 ms). Listener test with a 2nd phone (SIM 1 dialed
  SIM 2): `VoiceMMode1_Tx Mixer AFE_PCM_TX_MMode1` and `PROXY_TX_MMode1` (+ `PROXY_RX_Voice Mixer VoiceMMode1`) both =
  silence at the other end, the dial stays up. Moving the dial mic off Bluetooth and back = `btfm_slim_enable_ch`
  ADSP_EFAILED, no Bluetooth mic for the rest of that dial
- Left without a Raspberry Pi: road 2 (loopback cable), road 3 (speaker at the mic), road 4 (VoWiFi in software) A Raspberry Pi Zero 2 W as the HFP headset stays the road with
the least new code - the same BlueZ + PipeWire road this laptop already proved (26.11.2026).

## Auto-update (outreach-tool Dialer plan-09 task 68) - works since 08.12.2026 17:06

His words 08.12.2026: _"so when it will be in another country I don't need to fly there just to reinstall"_ +
_"no necessery to have a button"_ + _"web socket since we decided to use only that"_. A push updates the phone by itself,
nobody at the phone, no USB, no button. 2 roads, both start at the same push:

| road | when the phone updates | needs the VPS |
|---|---|---|
| **VPS** | seconds after GitHub Actions is done (47 s on 08.12.2026) | yes |
| **GitHub release** (29.12.2026) | 1 min after every GsmService start, then every 24 h - 1 h after a check that failed | no |

His words 29.12.2026: _"expected that it will check for updates every day and update from latest package"_. That day the
VPS sent no response on any port, and the APK existed on the VPS only - a phone abroad had no road to a new build.

**An update does not need gsm-outreach-tool, a dial does** (see "Why gsm-outreach-tool is required"). Road 1 is only the
faster one: gsm-outreach-tool is down = the phone takes the same build from GitHub on road 2.

**"OUTDATED" next to the version in the AndroidGSM app** = the public GitHub repo has a newer release than this phone.
`MainActivity.onResume` reads the newest release at every open of the app. No VPS in it. No response from GitHub = the
version alone, with no "OUTDATED". Until 29.12.2026 it compared the build's date with today, so the newest build showed
"OUTDATED" 1 day after its push.

### Road 1 - the VPS

```
git push (AndroidGSM, production)
   │
   ▼
GitHub Actions  .github/workflows/apk.yml
   │  ./gradlew clean assembleDebug, signed with the keystore of the GitHub secret ANDROID_DEBUG_KEYSTORE_B64,
   │  passed by name (-Pandroid.injected.signing.store.file) - another key and Android refuses the update
   ▼
PUT https://gsm.nexgem.studio/api/apk   (GitHub secret APK_UPLOAD_TOKEN = the VPS env var of the same name)
   │  body = gsm-v.<versionName>.apk, header X-Version = versionName
   ▼
gsm-outreach-tool  keeps the newest APK on disk (os.tmpdir()/androidgsm-latest.apk), then SELF_UPDATE { version }
   │  to every phone on /ws/audio?role=android-cmd - and to a phone that connects later, at its connect
   ▼
AndroidGSM  GsmService.handleCommand("SELF_UPDATE") -> SelfUpdater
   │  0. its own versionName or an older one -> skips; a dial in Android's own call list (TelecomManager.isInCall) -> logs
   │     "⏳ ... waits" and waits for a free line, never mid-dial. Never callController.isCallActive: it stayed
   │     true after a dial on 08.12.2026 and held the update from 16:31 to the reinstall
   │  1. GET <BACKEND_URL>/api/apk with its own bearer -> filesDir/update.apk
   │  2. su: a root shell outside AndroidGSM (setsid) starts a 20 s timer, then pm install -r -d update.apk at once
   │     (-r keeps the mobile build's data)
   │  3. Android stops the old process. The new one starts: MY_PACKAGE_REPLACED -> BootReceiver -> GsmService (MIUI
   │     holds that broadcast while the screen is off) + the root shell's am start-foreground-service GsmService, 20 s
   ▼
GsmService.onCreate  ──▶  ConfigReader: SharedPreferences "androidgsm_config" (the QR scanned once:
   │                       BACKEND_URL + bearer = your outreach-tool userId + device name) - kept by "-r"
   ▼
/ws/audio?role=android-cmd connects with the same userId  ──▶  SIM_LIST, SERVICE_STARTED
   ──▶  the dialer shows "Ready" again, the heartbeat sends the new versionName, the Logs box: "⬆️ updated to <versionName>"
```

### Road 2 - the GitHub release

```
GitHub Actions  .github/workflows/apk.yml, step "GitHub release" (before "Send to the VPS" - a VPS that is down fails
   │                                        that step only)
   │  gh release create v<versionName> gsm-v.<versionName>.apk --latest
   ▼
github.com/nicitaacom/AndroidGSM/releases   (public, like the repo - the APK holds no bearer, that comes from the QR)
   ▲
   │  SelfUpdater.start (GsmService.onCreate): 1 min after the start, then every 24 h
   │  GET https://api.github.com/repos/nicitaacom/AndroidGSM/releases/latest - no token, no bearer sent
   ▼
SelfUpdater.isNewerBuild(tag, BuildConfig.VERSION_NAME)
   │  no  -> "⬆️ GitHub check: <versionName> is up to date"
   │  yes -> the .apk of that release -> the same steps 0-3 as road 1: waits for a free line, pm install -r -d, restart
   ▼
the QR + the SIM PINs stay, GsmService connects again
```

**Which build wins:** the newer day + commit count of `<yy-MM-dd>-<count>.<commit>`. A tie (the same day + count,
another commit) goes to the GitHub release only. Both roads used to take every name that differs: a VPS that still
holds an older APK would put it back over the GitHub build, and the 2 builds would swap forever.

**Back to an older build:** `git revert` + push = a new build with a newer name. An older APK by hand: USB only.

What makes the phone re-scan the QR: an uninstall, "Clear data", or a build with another signing key - never an
auto-update. Every phone of every EA gets the same APK from GitHub Actions, so they all share 1 key; a phone with
a laptop build updates only when that laptop signs with the same keystore. Every step logs to /dialer ⚙ Logs
(see "The phone's own log on the website"), e.g. `⚠️ Update ... not installed: ... INSTALL_FAILED_UPDATE_INCOMPATIBLE`.

Code: `.github/workflows/apk.yml`, `SelfUpdater.kt`, `RootUtils.installUpdate`, `BootReceiver` (MY_PACKAGE_REPLACED),
gsm-outreach-tool `PUT` / `GET /api/apk` + `sendSelfUpdate`. Set once: the GitHub secrets
`ANDROID_DEBUG_KEYSTORE_B64` (`base64 -w0 <keystore>`) + `APK_UPLOAD_TOKEN`, the same `APK_UPLOAD_TOKEN` in the VPS env.

## The phone's own log on the website (outreach-tool Dialer plan-09 task 72, 08.12.2026)

His words: _"fix this issue so it logs so here"_ + _"so you never again need to aske me "hey plug USB""_.

```
MainActivity.log(line)  ──▶  PhoneLogForwarder.add  ──▶  every 1 s: PHONE_LOG { lines } on /ws/audio?role=android-cmd
                                                            │ not sent (boot, Wi-Fi off, a VPS redeploy)
                                                            ▼
                                     filesDir/phone-log-unsent.txt  ──▶  sent first at the next send that goes through
a crash  ──▶  the queue + the stack trace go to that file before the process stops
gsm-outreach-tool  ──▶  1 serverLog line each: "📱 [dd.mm HH:mm:ss] <line>" (the phone's own time)
               ──▶  /dialer ⚙ Logs + outreach-tool .claude/tools/gsm-logs.py, per EA (the log lines live per bearer)
CONNECTED_EXPLICIT  ──▶  "event: CONNECTED_EXPLICIT from <device> (AndroidGSM <versionName>)" - the version, no USB
```

Android's own log (bluetoothd, telecom, MIUI), which only root reads: POST `/api/commands`
`{ deviceToken, commands: { type: "GET_PHONE_LOGCAT", data: { lines: 5000, grep: "bluetooth" } } }` -> `🪵` lines in
the same Logs.

## A USB cable opens no window (outreach-tool Dialer plan-09 task 73, 08.12.2026)

His words: _"remove that UI that appears every time I plug in USB"_ + _"debugging should be allowed by default
including making phone calls"_ + _"should work for everyone with android 10+ with root"_.
`RootUtils.trustUsbCable` at every GsmService start: `persist.sys.usb.config mtp,adb` (File transfer + debugging from
the plug on), MIUI's "Use USB for" window off (`pm disable` `MiUsbService` - it opens `Settings$UsbDetailsActivity` at
each plug - + `UsbModeChooserReceiver`), `persist.security.adbinput 1`
(adb dials + taps), and `/data/adb/post-fs-data.d/androidgsm-adb-no-confirm.sh` (`resetprop ro.adb.secure 0` before
adbd starts - no "Allow USB debugging?" for any computer from the next boot). A part the phone lacks (no MIUI, no
resetprop) is skipped. Cost: any computer on the cable gets adb with no tap.

## AndroidGSM starts again after any stop (outreach-tool Dialer plan-09 task 74, 09.12.2026)

His words: _"now fix it so I never need to fly to another country again just for you to "plug in usb""_ + _"It should
always work"_.
08.12.2026 23:24:59 MIUI's `com.miui.powerkeeper` fired "AutoLockOffClean in night" (its `night_clean_process`, from
23:00) and closed AndroidGSM with 13 other processes - a foreground service at adj 200 too. Android planned its own 1 s
restart, `START_NOT_STICKY` dropped it: 9 h with no VPS link and the laptop pairing gone with no copy put back.

```
any stop (MIUI night clean, a crash, low memory, pm install)
  -> GsmService.onStartCommand returned START_STICKY -> Android starts GsmService again (MIUI may hold it)
  -> /data/adb/service.d/androidgsm-keep-running.sh, every 30 s: pidof com.nicitaacom.androidgsm empty
     -> am start-foreground-service GsmService (ACTION_START_SERVICE) -> socket up -> SERVICE -> "Ready"
boot -> Magisk starts service.d in the background -> the same loop, no wait for MIUI to let BOOT_COMPLETED through
```

- `RootUtils.keepGatewayRunning` at every GsmService start: the asset `androidgsm-keep-running.sh` -> service.d
  (a changed script stops its old copy first) -> started now, so no reboot is needed after an update
- 1 copy at a time: `/data/adb/androidgsm-keep-running.pid`. Its own wake lock (`androidgsm_keep_running`, 45 s,
  renewed every 30 s) - with AndroidGSM closed nothing else keeps the phone awake. AndroidGSM removed = the script ends
- `RootUtils.trustGateway` sets MIUI's battery saver to "No restrictions" (`content insert` powerkeeper `userTable`
  `bgControl noRestrict`)
- See it: `adb shell su -c 'cat /data/adb/androidgsm-keep-running.pid'`, `logcat -s AndroidGSMKeepRunning`

## ⛔ The trap of 09.12.2026 - OrangeFox locked MIUI's disk for good (outreach-tool Dialer plan-09 task 75)

His words: _"how you even got here?"_ + _"why phon is not starting properly"_ + _"document it so we don't get into this
trap later"_.

```
09.12 08:38  my reboot test: Android starts with no password (MIUI disk lock = FDE, built-in password)
             AndroidGSM does not start in 100 s - /cache/magisk.log "Magisk environment incomplete, abort":
             /data/adb/magisk empty since May, so Magisk starts NO boot script (service.d, post-fs-data.d)
08:41:37     I tap Magisk's "Requires additional setup" -> OK over USB
             -> Magisk reboots into RECOVERY (not Android) -> the recovery on this phone = OrangeFox R12.0 kernel_419
08:42        OrangeFox tries to unlock MIUI's disk: "FBE setup failed. Trying FDE... Unable to decrypt with default password"
09:41 on     Android: "To start Android, enter your password" - default_password -> "Wrong password"
             the disk key header (forceencrypt=footer: the last 16 KB of userdata) was intact: D0B5B1C4, type 1
             (built-in password), aes-xts, 5 failed tries - the key inside it no longer opened the disk
10:20        his decision: Format Data, /data without encryption (fstab.qcom encryptable=footer)
```

- **OrangeFox R12.0 kernel_419 is not for MIUI:** its own release notes - "Do not use with MIUI ROMs", for Android 13-16
  with v4.19 kernels. It reports Android `99.87.36` / security date `2127-12` and a disk table for FBE custom ROMs
  (f2fs first, `/metadata` = p57). The R11.3 notes (v4.4 kernels): "Do not use with MIUI ROMs" as well
- **Why the key stopped working:** not proven - between 08:38 (unlocked) and 09:41 (locked) only OrangeFox touched
  the disk. Leading suspect: OrangeFox's keymaster re-stamped the key to its own date `2127-12`; a 2127-dated boot
  image alone did not unlock it (09:57) - Android's own security date props were still 2021-08
- **My wrong read, 10:13:** "the header is gone" - OrangeFox's shell does 32-bit math, `$(( (S-16384)/512 ))` with
  S = 117155282432 wrapped to ~1.19 GB, so I read the middle of the disk. Compute every offset on the laptop
  (`python3 -c`) and pass the number; the 1st format of 10:21 hit the same wrap (1.19 GB fs) before the full one
- **May 2026 root guide:** Format Data + `no-verity` in OrangeFox -> the `system` line lost its `verify` flag, but
  `/data` kept `forceencrypt=footer` (vendor `fstab.qcom` md5 `7539d173f91588ae8cecd8bb2d24471e`) -> MIUI encrypted
  /data again at the 1st boot

Rules so it never happens again:

1. **Never let OrangeFox see an encrypted /data:** no recovery visit while `getprop ro.crypto.state` = `encrypted`
2. **Never tap Magisk's "Requires additional setup" on this phone:** it reboots into recovery - fill
   `/data/adb/magisk` as root instead (Magisk's own lib folder -> `fix_env`)
3. **After any Format Data:** `getprop ro.crypto.state` must read `unencrypted` before the phone leaves the house
   (`fstab.qcom`: `forceencrypt=footer` -> `encryptable=footer`) - then no recovery can lock the disk
4. **Boot image copies on the laptop:** `/home/kali/androidgsm-backups/redmi-lavender-boot-original-2021-08.img`
   (sha256 `b6703184...487b`, in use until 09.12) + `redmi-lavender-boot-2127-12.img` (`ea432258...a295`)
5. **A remote phone + a dialog that reboots it:** read where it reboots first (Magisk "Recovery Mode", a recovery
   that matches the ROM) - here the answer was "into a recovery built for another Android"

## To take a screenshot (so you don't transfer it via USB)

```bash
adb exec-out screencap -p 2>/dev/null | convert - -resize 360x -quality 70 /tmp/gsm_small.jpg && echo "jpg: $(wc -c < /tmp/gsm_small.jpg) bytes"

```

## In-app setup (first run)

1. Grant all permissions when prompted
2. Phone connects to backend via `/ws/audio?role=android-cmd`; the service enters SERVICE-ready state and the phone shows `Status: Ready` in green
3. Use the **website** to start TEST mode or stop/restart SERVICE — the phone UI updates accordingly
4. Use the website to make/end calls

---

## Why gsm-outreach-tool is required

**In short:** /dialer (the browser) and the phone never talk to each other directly. gsm-outreach-tool is the layer
between them. It is down = no GSM dial from /dialer. AndroidGSM still updates itself, that needs GitHub only.

gsm-outreach-tool = 1 Node server (`gsm-outreach-tool/src/server.ts`) on the VPS, address `gsm.nexgem.studio`.

```
/dialer in the browser                 gsm-outreach-tool (VPS)                  AndroidGSM on the phone
[Call] ── POST /api/gsm/call-started ──▶ /api/commands ── CALL_STARTED ──▶ GsmDialer dials over the SIM
"Calling..." -> "Connected" ◀── gsm:call-connected ── /ws/audio ◀── CALL_CONNECTED ── the lead picked up
"Ready" ◀── GET /api/gsm/status, every 2 s ── lastSeen + SIMs ◀── CONNECTED, every 10 s ── "I am here"
```

**Why the browser does not open a connection to the phone itself:**

- The phone has no public address. It is behind a Wi-Fi router or a mobile operator, a connection from outside stops
  there. In another country too
- A browser tab takes no connection from outside either
- So both open a connection OUT, to 1 address that is always the same: gsm-outreach-tool. It passes on what each sends
- outreach-tool's own `/api/gsm/*` routes answer 1 request and end. The phone needs a connection that stays open, or a
  [Call] click has no way to reach it

**What works while gsm-outreach-tool is down:**

| what | works? | why |
|---|---|---|
| [Call], hang up, keypad tones, auto dial on GSM | no | each one is a command that goes through it. /dialer shows "Not ready" + `VPS "gsm-outreach-tool" is down` |
| incoming call on the laptop with [Ignore] [Answer] | no | the phone itself still rings, answer it there |
| SIM list, call log, ⚙ Logs, music on the phone, a recording's upload | no | the command or the event goes through it |
| an SMS from outreach-tool through the phone's SIM | no | `POST /api/sms/send` is one of its routes |
| a GSM dial that is already on | yes | the call runs over the SIM. Hang up on the phone |
| the sound of that dial, phone on the laptop's Bluetooth | yes | Bluetooth, no internet in it |
| the sound of that dial on the laptop, no Bluetooth | no | the lead's voice reaches the browser through `/ws/audio` |
| a dial typed on the phone by hand | yes | Android + the SIM |
| a Twilio dial from /dialer | yes | browser -> Twilio, no phone in it |
| auto-update + the "OUTDATED" label | yes | both read the public GitHub repo's releases, see "Auto-update" road 2 |

**After it is back:** nothing to do on the phone. `CommandWebSocketClient` tries again 5 s after every failed try, with
the same QR config. /dialer goes from "Not ready" to "Ready".

## Architecture

### Call state to the browser (no Pusher since 06.11.2026)

Browser-facing phone event frames go over each browser's `/ws/audio` socket as
`{ type: "gsm:<event>", deviceToken, ...data, timestamp }` (server `forwardToBrowser`).
The current app has no Pusher client: Android events go to the command-channel WebSocket
(`/ws/audio?role=android-cmd`);
the server forwards selected events over `/ws/audio`, updates status for polling, or resolves
the corresponding request as appropriate.

The command and audio channels share the physical `/ws/audio` path. The Android command
client adds `role=android-cmd`; the server routes that role to its command handler. Older
notes may call this logical channel `/ws/cmd`, but there is no separate `/ws/cmd` URL in the
current Android client.

| What | Where |
|------|-------|
| Selected call/device/music/SMS events (including CONNECTED_EXPLICIT) | `/ws/audio` frame → browser |
| SERVICE_STARTED/STOPPED and heartbeat state | Server device state → `/api/gsm/status` polling |
| Android commands and heartbeats | `/ws/audio?role=android-cmd` command-channel WebSocket |
| Audio | `/ws/audio` WebSocket |

Before 06.11.2026, the browser also listened for some call events through Pusher. That path failed on 02.11.2026
when the server published `CALL_CONNECTED` but the browser had no Pusher subscriber. The current hook receives
phone events as frames forwarded by the server over `/ws/audio`; GSM call/device events no longer use Pusher.

### Service lifecycle

`GsmService` starts as a foreground process and opens the command channel at `/ws/audio?role=android-cmd`. When that socket connects,
`onConnected` automatically enters SERVICE-ready state if the phone is not already active;
after a reconnect it re-announces SERVICE if needed. This state waits for `CALL_STARTED`
and does not open call audio by itself. The frontend can also send `START_SERVICE` and
`STOP_SERVICE`; TEST mode (the website's [CALL] mic test) is started explicitly with `START_TEST` and
runs while SERVICE stays on - a `CALL_STARTED` or an `ANSWER_CALL` ends it first.

State sync is dual-path:
1. **Immediate**: `SERVICE_STARTED` retries for up to 10s, polling connection readiness every 300ms. `SERVICE_STOPPED` is sent once.
2. **Periodic fallback**: A `CONNECTED` event heartbeat every 10s carries `isServiceActive`, `isTestActive`, and current Telecom call state via `stateProvider`, correcting server state if an event was missed.

Frontend polls `/api/gsm/status` every 2s — returns `isServiceActive` and `isTestActive` so the UI reflects real phone state.
The phone UI shows `Status: Ready` in SERVICE and `Status: Test Active` in TEST; both active
states render green (`brand_green`) even when another health check reports an error.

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
                    │  WS /ws/audio?role=android-cmd ◄── Android cmd WS ──────────┐│
                    │    heartbeat → update lastSeen + service/test/call state       ││
                    │    SERVICE_STARTED/STOPPED → update connectedDevices          ││
                    │    commands → deliver to Android over this WS                 ││
                    │  WS /ws/audio ◄──── Android audio WS ────────────────────────┘│
                    │    relay browser ↔ android PCM16 audio                        │
                    │  POST /api/commands → sends command over command channel     │
                    │  GET  /api/logs     → serves per-bearer log buffer (10k max) │
                    │  POST /api/gsm/call-started → send CALL_STARTED to phone     │
                    │  POST /api/gsm/call-ended   → send CALL_ENDED to phone       │
                    │  POST /api/gsm/send-dtmf    → send SEND_DTMF to phone        │
                    │  GET  /api/gsm/status       → { isAuthorized, deviceToken,    │
                    │                                  sims[], isServiceActive,      │
                    │                                  isTestActive, call }          │
                    └────────────────────────────────────────────────────────────────
                                         ↕ WS /ws/audio?role=android-cmd  (persistent command channel)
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
                        Connects to /ws/audio with role=android-cmd and enters SERVICE-ready state when connected,
                          unless already active. This does not open call audio by itself.
                        TEST mode is explicit; SERVICE can also be stopped/restarted by
                          frontend commands. No Pusher client is used.

CommandWebSocketClient  Persistent WS to /ws/audio?role=android-cmd. Stays connected while the service runs.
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
                        TEST mode: standard AudioRecord from the mic a dial would use (the headset's phone
                          link or the phone's own mic), no "Mic vol" on the headset's mic.
                        Playback: Channel<ShortArray>(capacity=64) single-consumer coroutine.
                        AudioManager mode changes are gated on !isCallActive to avoid
                          overriding CallController's MODE_IN_CALL setup and Telecom's selected route.

WebSocketAudioClient    OkHttp WS; sends registration packet on open; routes command
                        messages (type="command") to onCommand callback.
                        While its socket is down (a Wi-Fi drop) sendAudioChunk keeps the newest
                          100 chunks (2 s) in heldChunks; the socket is back after 0.5 s, then
                          1 s / 2 s / 4 s / 5 s, and onOpen sends the held chunks in order - the
                          website plays them at double speed (outreach-tool Dialer plan-09 task 15).

RootUtils               su -c with a 3 s timeout (120 s for installUpdate) + stream-draining threads.
                        Uses the bundled set_mixer_ctl helper for named mixer reads and
                          indexed writes (including multiple values in one ioctl); retains
                          tinymix fallback when the native helper is unavailable.
                        VOC_REC_DL and Incall_Music helper methods remain in source, but
                          Android PCM injection is disabled in live CS-call playback.
                        nativeBinDir: set by GsmService.onCreate() after unpacking asset.

BluetoothTrust          (plan-09 task 66) every paired device: bluetooth_headset_priority_<address> +
                          bluetooth_a2dp_sink_priority_<address> = 1000 through root, so the laptop's call link
                          connects with no confirm on the phone. Bluetooth on at the start + every 60 s; no call link
                          up (10 s after the start, then every 60 s) -> BluetoothHeadset.connect to the device of the
                          last call link (prefs "bluetoothTrust" lastCallLinkAddress), none saved = each paired computer.
                        A new pairing: ACTION_PAIRING_REQUEST (priority 999) -> RootUtils.runRootBluetooth "confirm" ->
                          RootBluetooth.main as uid 0 (Android's own java runner) -> setPairingConfirmation(true) -> the
                          broadcast is aborted, the pair dialog never opens. A root answer that failed -> the dialog opens.
                        reconnectCallLink(why): BluetoothHeadset disconnect -> STATE_DISCONNECTED -> connect, 2 asks ->
                          STATE_CONNECTED. isCallLinkSoundOn: a connected device's sound link (SCO) is up.

CallLinkRepair          (plan-09 task 81) a call link left open with no dial - CallController calls it at 4 moments
                          (onCallEnded, onDialStarting, onRingAnswered, onRouteChanged), a left-over link gets
                          BluetoothTrust.reconnectCallLink, then the dial on goes onto it (routeCallToBluetooth).

VoiceLevel              (plan-09 task 82) the loudest 0.5 s of 16-bit PCM in dBFS. CallRecorder feeds it the "your
                          voice only" recording -> "🎙 your voice: loudest 0.5 s -NN dBFS" after the hang-up, under
                          -50 dBFS "⚠️ ... reached the lead near silent". VoiceLevelTest holds its 5 cases.
                          DialQualityLog feeds it the downlink tap from the answer on -> "🔉 lead's voice: loudest
                          0.5 s -NN dBFS" (10.12.2026).

BluetoothBondBackup     (plan-09 task 66) Android 10 deletes a pairing when the laptop reconnects in the same second the
                          phone's Bluetooth turns on after a boot (the key check fails). A pairing -> its section of
                          bt_config.conf copied into AndroidGSM's files/bluetooth_bond_<address>.conf (root). The last
                          call link device not paired at a look -> svc bluetooth disable -> the section back -> enable.
                          A removal on purpose (BOND_STATE_CHANGED reason 9) drops the copy. Never under a call.

SimPinEntry             (plan-09 task 67) at the service start + every SIM_STATE_CHANGED: a slot in PIN_REQUIRED with a
                          kept PIN (ConfigStore SIM_PINS, by ICCID) and 2+ tries left -> RootSim "unlock" as uid 0
                          (ITelephony.supplyPinReportResultForSubscriber) -> still locked after 10 s = the PIN is wrong,
                          never sent again. RootSim "attempts" = an empty PIN, the tries left, none used.

CallScreenUpright       (plan-09 task 69) GsmInCallService's 1st call -> accelerometer_rotation 0 + user_rotation 0,
                          the last call's end -> the 2 values from before the call. Auto-rotate turned on in a call ->
                          kept for after it, off again at once (ContentObserver). Every screen, MIUI's own too.

RootUtils.trustGateway  (plan-09 task 66) at every service start: pm grant of every asked permission, Doze whitelist,
                          appops RUN_IN_BACKGROUND / RUN_ANY_IN_BACKGROUND / MIUI autostart 10008, hidden_api_policy 1,
                          MIUI battery saver "No restrictions" (task 74).

RootUtils.keepGatewayRunning (plan-09 task 74) at every service start: assets/androidgsm-keep-running.sh ->
                          /data/adb/service.d -> started now + at every boot. Every 30 s: AndroidGSM not running ->
                          am start-foreground-service GsmService. GsmService.onStartCommand returns START_STICKY.
                        While the laptop drives the phone (GsmService.serviceActive) the phone's screen stays black: no
                          CallActivity, no screen wake lock on a dial. MainActivity + CallActivity are portrait only.

SelfUpdater             (plan-09 task 68) SELF_UPDATE { version } -> waits for a free line -> GET /api/apk ->
                          RootUtils.installUpdate (pm install -r). The newest GitHub release every 24 h too, no VPS
                          needed. See "Auto-update".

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

The Android app's **Mic Source** toggle only changes a legacy browser/phone PCM source flag.
It does not select the laptop microphone or the Bluetooth HFP route. Telecom and the
connected Bluetooth system select the active call microphone; for the tested setup, that is
the USB mic attached to the laptop.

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

### AudioContext playback scheduler

Incoming chunks are scheduled against the AudioContext clock rather than started by an
interval. The hook schedules immediately when a frame arrives and also drains on a 20 ms
heartbeat, so delayed frames can be picked up even if the arrival path did not schedule them:

```
if nextPlayTime == 0 or nextPlayTime < ctx.currentTime:
    nextPlayTime = ctx.currentTime + 0.4s
src.start(nextPlayTime)
nextPlayTime += chunkDuration
schedule while nextPlayTime < ctx.currentTime + 0.5s
```

The current re-anchor buffer is 400 ms and the scheduler fills up to 500 ms ahead. During a
large receive backlog, the hook plays chunks at 2x until it approaches live audio again.

---

## Call flow (SERVICE mode)

```
1. GsmService connects `CommandWebSocketClient` to `/ws/audio?role=android-cmd`
   → onOpen sends CONNECTED_EXPLICIT and starts the 10s CONNECTED event heartbeat
   → onConnected sends SIM_LIST and enters SERVICE-ready state if inactive
   → SERVICE_STARTED updates the server; phone UI shows `Status: Ready`
   → no call audio socket is opened until a call starts

2. An optional START_SERVICE command is idempotent while SERVICE is already active.
   STOP_SERVICE turns it off; a later command WebSocket reconnect enters SERVICE-ready again.
   START_TEST starts TEST with SERVICE still on (none during a call); START_SERVICE stops TEST first.

3. Frontend call() → POST /api/gsm/call-started { num, deviceToken, simAccountId, simComponentName }
   → server forwards gsm:call-started to the browser and sends { type:"command", cmdType:"CALL_STARTED", data:{number, simAccountId} } over the command channel
   → GsmService.handleCommand("CALL_STARTED") → CallController.handleCallStarted()
   → GsmDialer.startCall(number, simAccountId, simComponentName)
   → TelecomManager.placeCall() with correct PhoneAccountHandle (dual-SIM aware)
   → on success, CallController opens/reuses `/ws/audio` and streams generated ringback while dialing

4. Call setup enables the phone-codec capture path and reuses the ringback audio socket if it is
   connected (otherwise it opens a fresh `/ws/audio` socket). The call is dialing → TelephonyCallback
   fires OFFHOOK (OFFHOOK = dialing, active or on hold: for an outgoing call it comes right after
   placeCall(), NOT at the answer); Telecom STATE_ACTIVE also sets up audio on devices/calls where
   OFFHOOK is not reported.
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
   The phone rings with no sound and no vibration: GsmService.onCreate -> muteRingAndNotifications sets STREAM_RING +
   STREAM_NOTIFICATION to 0 (Android's vibrate mode - an SMS is silent too), RootUtils.disablePhoneVibration sets
   ring_vibration_intensity + notification_vibration_intensity 0. Until 09.12.2026 MIUI's ringtone played on the phone's
   own loudspeaker next to the laptop's card (outreach-tool Dialer plan-09 task 78)

2. [Answer] on the laptop → POST /api/gsm/commands ANSWER_CALL → command channel ANSWER_CALL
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
   → command channel GET_CALL_LOG → CallController.handleGetCallLog → CallLogReader.select(50) (CallLog.Calls, newest first)
   → CALL_LOG { rows } → server: gsm:call-log → the browser inserts them (the same id twice = one row)
   no READ_CALL_LOG → CALL_LOG { error } / CALL_REPORT { error } - the browser shows "allow it in Android settings"
```

## TEST mode flow

```
Frontend clicks [CALL] in the gear menu (outreach-tool plan-09 task 71 - "what the lead hears"):
  → POST /api/gsm/commands { type: "START_TEST" }
  → server sends { type:"command", cmdType:"START_TEST" } over the command channel
  → GsmService.handleWsCommand("START_TEST") → startTestMode (a call on = TEST_AUDIO_STOPPED, nothing starts)
  → MusicCallLink.updIsMicTestOn(true): a Bluetooth headset with a phone link (the laptop) → the link opens,
    up to TEST_LINK_WAIT_MS; no headset → no link
  → AudioWebSocketHandler (callActive=false) → /ws/audio
  → startAudioCapture() (AudioRecord, not tinycap): the headset's mic over the link, else the phone's own mic
  → CommandWebSocketClient.sendEvent("TEST_AUDIO_STARTED")
    → server: gsm:test-audio-started frame over the browser's /ws/audio → browser
      → browser plays the phone's PCM16 - the phone plays nothing, the browser sends no mic

Frontend clicks [CALL] again / closes the gear menu / dials:
  → POST /api/gsm/commands { type: "STOP_TEST" } (a CALL_STARTED / ANSWER_CALL stops it too)
  → GsmService stops the capture, MusicCallLink.updIsMicTestOn(false), sends TEST_AUDIO_STOPPED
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

The phone's own sounds are none of the call's (plan-09 tasks 78 + 79, 09.12.2026):

```
the dial / the hang-up of a browser-driven call → the website plays start-call.mp3 / end-call.mp3, the phone no clip
  (CallSounds = a call dialed or answered on the phone itself only)
a ring → the laptop's card; ringtone + notification sound at 0, no vibration (GsmService.muteRingAndNotifications,
  RootUtils.disablePhoneVibration)
```

The phone log of 09.12.2026: 14:05:52 `MiuiAsyncRingtonePlayer: Play ringtone, looping` on a ring the laptop showed;
13:37:04 `end_call` routed like media right after the call link closed; 13:37:07 an SMS woke the screen.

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
paired to it: `MusicPlayer.kt`, an Android `MediaPlayer` streaming the song's signed link. Commands over the command channel:
`MUSIC_PLAY { songUrl, positionSec, volumePercent, title }` / `MUSIC_SEEK` / `MUSIC_PAUSE` / `MUSIC_VOLUME { percent }`
/ `MUSIC_STOP` / `MUSIC_RESUME` (the player that holds this songUrl plays on at once, else a play). A `callLogId` in
`MUSIC_PLAY` / `MUSIC_RESUME` = a call recording: the phone's own copy is played, `MusicCallLink` is not asked for the phone
link (its switch was 2-3 s of silence, 25.11.2026) - outreach-tool sends none since plan-09 task 70 (08.12.2026: a
recording plays on the website only). The phone reports `MUSIC_STOPPED { reason }` when it stops on its own (slow internet, an error, a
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
| the hang-up | no end cue from the phone on a browser-driven call - the website plays its own end sound (outreach-tool Dialer plan-09 task 79). Until 09.12.2026 `teardownCall` played `end_call` routed like media after Telecom closed the call link: the phone's own loudspeaker whenever the laptop held no music link. The browser resumes a pause it made / sends the "volume" percent again; Telecom closes the call link, `MusicCallLink` opens it again 0.5 s after the call is gone (`afterCall` from `teardownCall` + the SCO broadcast) | a call still on = it looks again every 0.5 s for 15 s; 5 closes in 30 s = the song stays on A2DP |

Two things that looked like "the phone ignores the slider" and were not:
- the player's usage: a `USAGE_MEDIA` player is muted by AudioService for the whole call (`PlaybackActivityMonitor:
  call: muting piid`) - `MusicPlayer.kt` is `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`
- the service's log tag was `GSM`, which this MIUI logd drops outright - every `MusicPlayer` line was invisible until
  the tag became `GsmGateway`

---

## Server logs

Server keeps a per-bearer circular buffer of up to 10,000 log lines (meaningful events only, not audio chunks) - the
phone's own lines (`📱 [dd.mm HH:mm:ss] ...`, `🪵` logcat) included since 08.12.2026, see "Read the phone's log - no USB".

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

Telekom / Congstar / fraenk / 1&1: *135# (shows your actual number)

```
SIM table number (SubscriptionManager)  ──empty (MIUI hands an empty list)──▶  SimNumberReader.select (SharedPreferences)
                                                                                 ──empty──▶ ""
on connect, no call active ──▶ SimNumberReader.readMissing ──▶ own-number USSD per SIM without a number,
                               one SIM at a time (*135# Telekom, *#100# Vodafone, 20 s timeout)
                           ──▶ digits in the reply ──▶ SharedPreferences by the SIM's account id ──▶ SIM_LIST again
```

Each SIM also holds `isPinLockOn` (true / false) - the SIM asks its PIN at a boot or not, by the SIM table's real slot
(on Android 10 `simSlotIndex` is the position in the list), missing when the phone has no answer - and `isPinKept`
(the phone holds a PIN for it the SIM never refused). See "Config".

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

> This archive records old experiments and interpretations, some of which were later
> disproven. In particular, the cited TX control is a single-element `SOC_SINGLE_EXT`
> control, so the old "slot-1 write blocked" diagnosis was a misread. Do not generalize that
> correction to other mixer controls. The tested direct PCM path failed because the ADSP
> returned `ADSP_EUNSUPPORTED`; see the correction at the top. Current code returns before
> starting the legacy call PCM writer. Bluetooth HFP is a separate approved mic route and
> is confirmed working with a laptop USB mic.

tinyplay writing to pcmC0D19p is the VoiceMMode2 **RX** playback device — it plays audio
to the phone's earpiece/speaker, NOT into the GSM TX uplink. The `VoiceMMode2_Tx Mixer`
has no entry for any MM/VOIP/pcmC0D19 source — only physical mic interfaces (INT3_MI2S_TX etc.).

Full mixer dump during active call confirms: all `VoiceMMode2_Tx Mixer` entries are Off.
The only active route is `INT0_MI2S_RX_Voice Mixer VoiceMMode2 On Off` (earpiece downlink).

Several historical `Incall_Music` mixer and tinyplay experiments produced silence at the
remote end. Those tests did not establish a general kernel mixer-write defect. The verified
blocker for direct PCM injection is the ADSP rejection of a TX tap on the modem-owned call
session.

**Known dead ends for browser mic → remote party TX:**
1. `AudioTrack(USAGE_MEDIA)` + `Incall_Music Audio Mixer` experiments → no working direct injection; the old VoiceMMode1/VoiceMMode2 slot interpretation was not established
2. `Incall_Music Audio Mixer` experiments → no working direct injection; do not infer a general kernel write defect
3. tinyplay to pcmC0D19p → RX playback device, not TX; remote party hears nothing
4. `VoiceMMode2_Tx Mixer` has no MM/software source — only physical mics

**Iterations 7–8 — historical mixer/tinyplay experiments**
White noise and a 1 kHz tone were tried through several PCM devices and mixer settings; the
remote party heard silence. One cited TX control was incorrectly interpreted as having a
blocked VoiceMMode2 slot; it is single-element. The other experiments are retained as
historical observations and do not establish a general mixer-write cause. The later live-call
test identified the ADSP's `ADSP_EUNSUPPORTED` response as the direct-injection failure.

**Corrected conclusion:** direct Android userspace PCM injection to the modem TX path is
unsupported on this device because the ADSP rejects the live-call TX tap. The earlier
slot-1/kernel diagnosis in these notes was incorrect (see the correction at the top).
This conclusion does not apply to firmware-approved external mic routes: Bluetooth HFP
with a USB mic connected to the laptop is confirmed to carry speech to the remote party.

### Obsolete kernel-patch proposal (superseded; do not follow)

An earlier proposal blamed `msm-pcm-routing-v2.c` and suggested forcing an ADM matrix update
for a supposed VoiceMMode2 slot. That diagnosis was based on the disproven two-slot reading
and was never validated. A kernel patch cannot make the closed ADSP accept a TX tap on a
modem-owned CS call; do not use that proposal as an implementation plan.

**Current status:** direct PCM injection remains blocked; the confirmed CS uplink route for
the laptop mic is Bluetooth HFP. No kernel patch is expected to enable direct PCM injection.

---

## Known issues & decisions

**REMOTE_SUBMIX silence**
GSM audio on sdm660 never enters AudioFlinger during a call. REMOTE_SUBMIX consistently
returns RMS ~0.000044 (silence). For the legacy phone-codec downlink capture route, tinycap
via ALSA MultiMedia1 was the working path tested. HFP downlink is delivered directly to the
laptop over Bluetooth and does not use that capture path.

**Historical direct-PCM and mixer diagnosis (superseded)**
`Incall_Music Audio Mixer MultiMedia1` was tried first for downlink — it injects MM1 playback
INTO the call uplink TX, not the reverse. The correct downlink control is `MultiMedia1 Mixer VOC_REC_DL`.
`Incall_Music Audio Mixer` was investigated as a possible uplink control, but the live CS
call does not accept that browser/AudioTrack PCM route. Do not treat it as an active uplink
implementation; use the firmware-approved HFP mic route for the laptop USB microphone.

**Mixer helper and corrected TX-control diagnosis**
An earlier note incorrectly treated the cited TX control as having VoiceMMode1/VoiceMMode2
slots and attributed the direct-injection failure to a dropped slot-1 write. That control is
`SOC_SINGLE_EXT` (single-element); the displayed “two slots” were a diagnostic
misinterpretation. This correction is specific to that control. The actual direct-PCM failure
is the ADSP rejection described at the top.
The bundled `set_mixer_ctl` helper supports named reads (`--get`) and indexed writes
(`--set <index> <value...> -- <control name...>`); `RootUtils` retains a `tinymix` fallback
when the helper is unavailable.
`RootUtils.enableIncallMusicCapture()` still requests indices 0 and 1 for
`MultiMedia1 Mixer VOC_REC_DL` in its legacy phone-codec capture path. Those indices are
array element requests; they do not map to VoiceMMode1/VoiceMMode2 sessions, and this path
does not carry HFP downlink audio.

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
The current Android app sends events over the command channel; the server forwards browser-facing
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
That launch-time dispatch was removed. Current behavior: when the command-channel socket connects,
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

The example rate is for browser-to-Android TEST or duplex-validation microphone packets. Android-to-browser
phone-codec capture packets use 16 kHz. HFP call downlink is delivered to the laptop by
Bluetooth and is not represented by these Android PCM packets.

### Command-channel WebSocket (Android only: `/ws/audio?role=android-cmd`)

Android → server:
```json
{ "type": "event", "eventType": "CONNECTED_EXPLICIT|CONNECTED|SERVICE_STARTED|SERVICE_STOPPED|TEST_AUDIO_STARTED|TEST_AUDIO_STOPPED|CALL_STATE|CALL_CONNECTED|CALL_ENDED|INCOMING_CALL|INCOMING_CALL_ENDED|CALL_REPORT|CALL_LOG|DIAL_QUALITY|MUSIC_STOPPED|MUSIC_DROPS|MIC_SOURCE_CHANGED|RECORDING_UPLOADED|RECORDING_FAILED|SMS_OPT_OUT|...", "deviceToken": "...", "data": { "isServiceActive": true, "isTestActive": false } }
```

Server → Android:
```json
{ "type": "command", "cmdType": "CALL_STARTED|CALL_ENDED|ANSWER_CALL|IGNORE_CALL|REJECT_CALL|GET_CALL_LOG|UPLOAD_RECORDING|SET_RECORDING|SET_MIC_MUTED|SET_MIC_SOURCE|SEND_DTMF|START_SERVICE|STOP_SERVICE|START_TEST|STOP_TEST|SET_GAIN|SET_SIM_PINS|REBOOT_PHONE|MUSIC_PLAY|MUSIC_RESUME|MUSIC_SEEK|MUSIC_PAUSE|MUSIC_VOLUME|MUSIC_STOP|SEND_SMS", "data": { "number": "...", "simAccountId": "...", "limit": 50, "playbackGain": 0.7, "songUrl": "...", "positionSec": 0, "volumePercent": 100, "percent": 100 } }
```

`MAKE_CALL` and `CALL_START` are aliases for `CALL_STARTED`. `AUDIO_CHUNK` is a legacy
command-channel type; current audio uses `/ws/audio`.

## Audio format

| Direction / path | Format in the current code |
|---|---|
| Android → browser, phone-codec capture | Mono PCM16 little-endian, 16 kHz; 320 samples per 20 ms chunk |
| Browser → Android, TEST / duplex-validation mic | Mono PCM16 little-endian, downsampled to 8 kHz; the 512-sample ScriptProcessor callback is about 32 ms at the 16 kHz AudioContext rate, producing about 256 samples per packet |
| Carrier-call HFP downlink | Delivered by Bluetooth to the laptop; it does not use the Android `/ws/audio` PCM playback path |

Audio packets carry base64 PCM in JSON frames. The `sampleRate` field is direction-dependent (8 kHz or 16 kHz).
`AudioWebSocketHandler` currently does not read the incoming `sampleRate` or resample the decoded PCM. In TEST mode,
the Android `AudioTrack` is configured for 16 kHz, while the browser sends 8 kHz; this is a code-level rate mismatch
and its audible effect has not been measured here. The optional duplex-validation browser stream also sends 8 kHz,
but it does not enable carrier-call PCM injection. The legacy 8 kHz carrier-call PCM writer is disabled, so this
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
1689  BOOL 2  Incall_Music Audio Mixer MultiMedia1   On  Off
1691  BOOL 2  Incall_Music Audio Mixer MultiMedia5   On  Off
1877  BOOL 2  INT0_MI2S_RX_Voice Mixer VoiceMMode2   Off On
2021  BOOL 2  VoiceMMode2_Tx Mixer INT3_MI2S_TX_MMode2  On Off
```

The former VoiceMMode2 interpretation for the cited TX control was disproven: it is a
single-element control, despite the apparent two-value `tinymix` display. Do not infer a
VoiceMMode2 session slot or call routing from that value. The other listed controls have
their own shapes and must be interpreted separately.

### Disproven historical theory: tinymix cannot set a second slot

A former explanation blamed MIUI's `mixer_ctl_get_array()` implementation and claimed it
left the cited TX control's second slot Off. That conclusion depended on the incorrect
two-slot reading; the control is single-element. Do not use this theory to explain the
PCM-injection failure or generalize it to other mixer controls.

### Historical proposed mixer workaround (not a fix for call PCM injection)

The old proposal was to use `SNDRV_CTL_IOCTL_ELEM_WRITE` directly via ioctl — read the current
value, set a target element, and write it back. Source: `native/set_mixer_ctl/set_mixer_ctl.c`.
The helper is bundled for supported mixer operations; it does not enable direct call-PCM
injection.

**Current status: built, in `app/src/main/assets/set_mixer_ctl`.** GsmService unpacks it again whenever the build's
copy differs (AndroidGSM's files stay on the phone across `adb install -r`). Since 19.11.2026 it takes more values
after `<elem_idx>` in 1 call - "Voice Rx Gain" needs { step, session, ramp } at once. Without it
`RootUtils.setMixerElem()` falls back to tinymix element 0 only.

To rebuild:
```bash
NDK=/home/kali/android-sdk/ndk/android-ndk-r27c ./native/set_mixer_ctl/build_arm64.sh
# then rebuild the APK: ./gradlew clean assembleDebug (an incremental build after the rename makes a 160 KB APK)
```

### Approaches tried and failed

1. **Historical `AudioTrack(USAGE_MEDIA)` + mixer interpretation (retracted)** — an earlier
   note attributed silence to routing into VoiceMMode1 instead of VoiceMMode2. That diagnosis
   relied on the disproven two-slot interpretation and is not a current finding.

2. **Historical attempts to mute TX with guessed control names** — the named controls did not
   exist on this device. The actual control names and current route are documented above;
   this old attempt is not evidence about the Bluetooth HFP mic.

3. **tinymix with multiple value syntax** — `tinymix 1689 1 1`, `tinymix 1689 On On` — all rejected.
   The broken `mixer_ctl_get_array` is called before any write attempt regardless of syntax.

4. **Objective-C / low-level binary patching** — explored writing raw ARM64 shellcode to call ioctl
   directly. Rejected: no compiler available on device, no NDK installed at the time, no busybox.

5. **Historical `set_mixer_ctl` interpretation (retracted)** — an apparent second value for
   the cited TX control was treated as an ignored slot write. That control is single-element;
   this did not prove a kernel routing defect. The bundled helper remains in the app for its
   supported mixer operations, but this finding does not explain direct PCM injection.

6. **Historical `pcmC0D19p` uplink claim (retracted)** — an old note said the PCM writer was
   working and browser PCM simply was not arriving. That was not established: the direct
   modem TX tap was rejected by the ADSP. The current code does not start this legacy writer
   during carrier calls.

7. **Historical tinycap downlink theory (superseded)** — earlier silence tests were attributed
   to an allegedly disabled `VOC_REC_DL` element. This was a separate historical inference;
   it is not the current HFP downlink path or a diagnosis of received HFP clipping.

8. **Historical browser mic start theory (superseded)** — earlier notes blamed a browser
   start-after-first-downlink dependency. The corresponding Pusher and tinycap account does
   not describe the current HFP call path; it is not a current next step.

### Superseded historical next steps (do not execute)

Old proposals to trigger browser mic capture from a call event or to find another tinycap
route came from an obsolete Pusher/downlink design. They are not current work items for the
Bluetooth HFP route.

### Correct TX mute control names (confirmed from live dump)

```
VoiceMMode2_Tx Mixer INT3_MI2S_TX_MMode2  (numid 2022) BOOL single-element control — hardware mic TX
```
Setting its element 0 = 0 disconnects phone mic from VoiceMMode2 TX uplink.
Restore on call end: set element 0 = 1.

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
  server.ts              Express + WebSocket server (VPS). Routes /ws/audio by role to audio or command handlers and forwards state frames to the browser.
                         Circular log buffer (10,000 lines per bearer). GET /api/logs, POST /api/commands.
  useInitGSM.ts          React hook: device discovery, WebSocket event frames and audio,
                         call/hangup/DTMF, SIM picker, service/test control, gain, logs.
  nextjs-api-routes/
    call-started.ts      POST /api/gsm/call-started → sends CALL_STARTED over command channel
    call-ended.ts        POST /api/gsm/call-ended   → sends CALL_ENDED over command channel
    send-dtmf.ts         POST /api/gsm/send-dtmf    → sends SEND_DTMF over command channel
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
- All `MainActivity.log()` calls go to logcat tag `GsmGateway` AND to the VPS log (⚙ Logs, `.claude/tools/gsm-logs.py`)
  — read them there, no USB (see "Read the phone's log - no USB")
- High-frequency events (audio chunks) must use `Log.d()` not `MainActivity.log()` — the latter posts to UI thread and
  sends every line to the VPS
- Primary audio path: `AudioWebSocketHandler` via `/ws/audio`. `AudioStreamHandler` is legacy — do not use.
- Android commands come via `CommandWebSocketClient` on `/ws/audio?role=android-cmd`, not Pusher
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
