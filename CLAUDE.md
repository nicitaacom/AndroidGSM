# AndroidGSM — CLAUDE.md

## 0. Read first - every task, before any command or doc edit

His words (09.12.2026): _"sometimes you are lazy and don't read it and then create duplicates in docs"_ + _"somewhere at
the beginning specify for yourself what to read or always read doc in full"_.

1. **Open `readme.md` -> its `## 🗺️ Sections` map (top of the file)** - pick every section the task touches from the
   table below, then read each of those sections IN FULL (not a grep hit, not the first 20 lines)
2. **Before writing a new doc section:** `grep -n -i "<topic word>" readme.md` - a hit = extend that section, never
   add a 2nd one. 1 topic = 1 section
3. **A phone step that can reboot it, write a partition or touch /data:** read "⛔ The trap of 09.12.2026" in full
   first - every time, the same chat too

| The task touches | Read these `readme.md` sections in full |
|---|---|
| reboot, recovery, OrangeFox, Magisk, boot image, Format Data, root | ⛔ The trap of 09.12.2026 · AndroidGSM starts again after any stop · A USB cable opens no window |
| AndroidGSM stops / not on the VPS / "No devices connected" | AndroidGSM starts again after any stop · Auto-update · Read the phone's log - no USB |
| Bluetooth link to the laptop, pairing | Bluetooth to the laptop - it connects by itself |
| website mic into a dial, Raspberry Pi, NetHunter, kernels | ⛔ STOP - direct Android PCM injection · The phone abroad - every road · Historical direct Android PCM uplink experiments |
| a dial's audio, recording, volume | GSM call audio paths · Call flow (SERVICE mode) · Gain control · Recording the operator's voice alone |
| a new APK / an update | Install and update AndroidGSM · Auto-update |

## Project overview

Android app (Kotlin) + Node.js backend (server.ts on VPS) + Next.js frontend.
Goal: phone acts as a GSM gateway — browser can initiate calls through the phone over WebSocket audio.

## Architecture

```
Frontend (Next.js, Coolify on the VPS - its own Dockerfile, not Vercel)
  ↕ HTTP polling /api/gsm/status (every 2s)
  ↕ WebSocket /ws/audio (call event frames - forwardToBrowser; no Pusher since 06.11.2026)
  ↕ WebSocket /ws/audio (audio stream)
        ↕
Backend (Node.js on VPS, Docker)
  server.ts — single process, in-memory state (connectedDevices map)
        ↕ /ws/audio (role=android-cmd → cmd channel, else → audio channel)
        ↕ /ws/audio (audio)
Phone (Android, Kotlin)
  GsmService — foreground service; started by the app, BootReceiver, or the root script /data/adb/service.d/androidgsm-keep-running.sh
  CommandWebSocketClient — persistent WS cmd connection
```

## Key files

- `app/src/main/java/com/nicitaacom/androidgsm/GsmService.kt` — main service, handles commands, audio
- `app/src/main/java/com/nicitaacom/androidgsm/CommandWebSocketClient.kt` — persistent WS, 10s event heartbeat, 20s WebSocket ping
- `app/src/main/java/com/nicitaacom/androidgsm/MainActivity.kt` — UI, status display
- `docs/realtime-audio/server.ts` — VPS backend (context-only copy; real file lives in gsm-outreach-tool repo)
- `docs/realtime-audio/useInitGSM.ts` — frontend hook (context-only copy)
- `docs/realtime-audio/nextjs-api-routes/status.ts` — Next.js status route (context-only copy)

> **docs/ files are AI context copies** — changes here must be manually deployed to their real repos.

## Critical timings

| Thing | Value |
|---|---|
| Android event heartbeat | 10s |
| WebSocket ping | 20s |
| Server staleness timeout | 30s |
| Frontend status poll | 2s |

## WebSocket routing (server.ts)

Both cmd and audio share `/ws/audio` path (reverse proxy only forwards `/ws/*`).
Routed by `role` query param:
- `role=android-cmd` → `wsCmd` handler (command channel)
- anything else → `wss` handler (audio channel)

## Service start and command WebSocket

1. MainActivity starts the foreground service after permissions are granted. BootReceiver can start it after reboot when MIUI Autostart is enabled. `START_STICKY` asks Android to start a closed service again, and `/data/adb/service.d/androidgsm-keep-running.sh` (`RootUtils.keepGatewayRunning`, plan-09 task 74) starts it within 30 s of any stop and at every boot.
2. `GsmService.onCreate()` → `ensureRealtimeClientsInitialized()`
3. `CommandWebSocketClient.connect()` → WS handshake
4. `onOpen` → sends `CONNECTED_EXPLICIT`, starts the 10s `CONNECTED` heartbeat, then calls `onConnected`
5. `onConnected` sends the SIM list and enters SERVICE-ready state if inactive; on reconnect it re-announces SERVICE if already active
6. SERVICE-ready state waits for `CALL_STARTED`; it does not open call audio until a call starts
7. Server stores the current state; frontend polls `/api/gsm/status` every 2s

## Deploy workflow

- **"Update" = the AndroidGSM already on the phone gets a newer version.** His words (29.12.2026): _"update means EXISTING version get an update"_. A push does it (readme "Auto-update"). AndroidGSM not on a phone = no install there unless he asks for one.
- **An AndroidGSM install names the Redmi Note 7: `adb -s fac2c97 ...`** - the phone on the cable can change between 2 commands (29.12.2026: an install command with no `-s` went to another phone). Other adb commands on another phone are fine. `~/.claude/hooks/androidgsm-install-guard.py` asks him before any other AndroidGSM install, in every chat.
- APK build command: `./gradlew clean assembleDebug` - the USB commands for the Redmi sit in the readme "Install and update AndroidGSM"
- Logcat command: `adb logcat -s CmdWS:D GsmGateway:D GsmDialer:D AudioWebSocket:D RootUtils:D *:S` - `GsmGateway` is MainActivity.log's tag (every service line: CallController, MusicPlayer, "Unhandled command"). It was `GSM` until 2026-11-02: MIUI's logd drops that tag outright, so none of those lines ever reached logcat.
- Before a test call: `adb logcat -c && adb logcat -G 32M` - the default 8 MiB buffer prunes the chattiest uid first, and during a call that is this app.
- **Never list a deploy step the user has already confirmed deployed.** Only mention pending items.
- `docs/` files must be manually copied to their real repos (`gsm-outreach-tool` for server.ts, frontend repo for useInitGSM.ts). Ask the user to confirm after each deploy before marking done.

## What NOT to do

- **Never reboot this phone into recovery while /data is encrypted, and never tap Magisk's "Requires additional setup".** 09.12.2026: that Magisk dialog rebooted into OrangeFox R12.0 kernel_419 (its notes: "Do not use with MIUI ROMs"), after it MIUI's /data key no longer opened the disk, the phone asked a disk password nobody set -> Format Data. OrangeFox's shell does 32-bit math - compute block offsets on the laptop. Read `readme.md` "The trap of 09.12.2026" (5 rules) before any recovery, boot image or Magisk step.
- Do not add local Android UI buttons for `START_SERVICE` / `START_TEST`. SERVICE-ready state starts when the command WebSocket connects; TEST still starts through the frontend command.
- Do not use `getRunningServices()` to check if GsmService is running — broken on Android 8+
- Do not set `isServiceAudioActive = false` in `handleCallEnded` — phone stays in SERVICE mode between calls
- In long-lived browser WebSocket callbacks, read the current token from `deviceTokenRef.current` instead of capturing an old render's token.
- Do not guard `CALL_ENDED` with only `isCallActive` — also check `audioWsHandler != null` (MIUI may restart the service mid-call resetting the flag)
- Do not route browser mic audio via the cmd WS fallback (`sendCommand AUDIO_CHUNK`) — drop it instead to keep the cmd channel clean
- **HFP call routing is enabled and user-confirmed.** `GsmInCallService.routeToBluetoothIfAvailable()` selects `ROUTE_BLUETOOTH` when Telecom reports an HFP route. The user confirmed a carrier call with the phone paired to the laptop, Phone calls enabled, and a USB mic connected to the laptop; the remote party heard them. The user wants to use the laptop USB mic or headphones, not the phone's built-in mic; do not ask them to switch to it or pair the USB headset to the laptop over Bluetooth. HFP moves downlink off the phone's `VOC_REC_DL` codec tap, so the laptop receives it over Bluetooth and browser capture may be silent. The user reports clipped word endings in both sent and received audio. One host-helper test seemed noticeably better on outgoing audio, but it is subjective (N=1), not perfect, and the user wants 100 tests before drawing a conclusion. The helper only processes outgoing laptop mic audio.
- **Direct Android PCM injection to a live carrier CS call remains a firmware/kernel dead end — do not retry kernel/mixer/tinyplay/host-PCM uplink injection.** The ADSP rejected `VSS_IVPCM_CMD_START_V2` with `ADSP_EUNSUPPORTED` (-38) on a modem-owned VoiceMMode2 call. The prior "slot 1 blocked" and "kvaddr=NULL" diagnoses were misreads (`SOC_SINGLE_EXT` is single-element; `kvaddr=0` was `%pK` under `kptr_restrict=2`). This limit does not rule out the firmware-approved HFP mic route. Host-side DSP before HFP is an outgoing experiment only. The user has reported clipped endings in received HFP audio; do not implement downlink processing yet—the user asked to document that issue only. Keep VoLTE off; the user reports it makes calls worse.
- **Do not rely on the pre-dial `mutePhoneSpeaker()` alone to keep a browser-driven call quiet while it rings.** The HAL rewrites `EAR_S`/`SPK` when it brings up the voice path for the route Telecom picked, a moment after `placeCall()`, so a mute set before the dial is gone by the time the network ringback arrives (2026-11-02: the ringing was heard on the phone itself next to the browser). The quiet state is applied again from `GsmInCallService.onAudioRouteChanged` (the call's first route + every switch) after 0.5 s and 2 s — `CallController.onPhoneRouteChanged()`. A headset paired to the phone (BT / wired) counts as the call's output there: voice volume from the website's "Playback Vol" (`SET_GAIN playbackGain`, 1.0 = max; the website lowers it to its "ringing while music plays" percent while it rings with music on, `CallController.onPlaybackGainChanged()` re-applies it at once), earpiece + loudspeaker muted. The voice volume goes back to the operator's pre-call level in `teardownCall()`, never left at the cue's max. The same headset branch lifts the music stream to its max on the call link (`liftMusicOnCallLink()`): Android keeps a music level per output, the call link's entry was 10/15 and the song came through some 14 dB under the call at "100%" (2026-11-02). That write touches the call link's entry only; the music link between calls keeps its own level.
- **Do not give the phone's music player `USAGE_MEDIA` (or `USAGE_GAME`).** AudioService mutes every player with those usages for the whole call - from Telecom's `MODE_IN_CALL` at the dial until `MODE_NORMAL` (`AudioService.PlaybackActivityMonitor: call: muting piid:<id> uid:10230` in the system log; 2026-11-02: the song went silent the moment a call was placed, and `MUSIC_VOLUME` on the answer did not bring it back). `MusicPlayer.kt` uses `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE`: routed like media (the call's own route during a call and, since 20.11.2026, the headset's call link between calls too - `MusicCallLink.kt`), not on that mute list.
- **Do not open the music's call link as a virtual call** (`startBluetoothScoVirtualCall`, or `startBluetoothSco` without `bluetooth_sco_channel_<headset> = 1`). HeadsetService closes a virtual call the moment a dial starts, the dial opens its own link and the headset switches again - the 2-3 s quiet song plan-03 task 20 removes. `RootUtils.setScoRawMode` sets the raw mode before every open.
- **Do not treat TelephonyManager `OFFHOOK` as "answered".** For an outgoing call Android reports OFFHOOK the moment the call is dialing. It is the trigger for the call audio setup (tinycap, the audio WS - the downlink chunks are held back while the generated ringback plays, since 06.11.2026 one "tyyy" reaches the browser, not the network's own on top), but `CALL_CONNECTED` goes to the browser only from Telecom `Call.STATE_ACTIVE` (`CallController.sendCallConnectedIfAnswered`). Sent on OFFHOOK it lit the website's "answered" at the dial: its ringing phase was 0 s long, so "ringing while music plays" never applied and "keep music on answer at" paused the music at the dial (2026-11-02).
- **Do not set `STREAM_VOICE_CALL` for a Bluetooth headset's call volume.** While a call runs on the Bluetooth call link Android drops every change of that stream (AudioPolicyManager `checkAndSetVolume`: "do not change in call volume if bluetooth is connected") - the website's volume slider changed nothing in the headset until 2026-11-12. The headset's call volume is `STREAM_BLUETOOTH_SCO` (stream 6, hidden in the SDK): `CallController.setHeadsetCallVolume`. A wired headset keeps `STREAM_VOICE_CALL`.
- **Do not send call audio to the website while a headset paired to the phone plays the call** (`AudioWebSocketHandler.isAudioToBrowserOn`, `CallController.applyAudioToBrowser`, 2026-11-12). 2 outputs at once = the operator hears every ringback twice (the headset plays the network's own, the laptop the generated one), and the stream goes over the 2.4 GHz Wi-Fi radio the Bluetooth call link shares. tinycap still has to run - `CallRecorder` takes its chunks from the tee.
- **Do not send `CALL_ENDED` / `CALL_CONNECTED` without the call's `dialId`** (`GsmInCallService.dialIdByCall`, 2026-11-12). The laptop ends its card only for the dial the frame names; an end with no id falls back to a timing rule that a late end of the call before can pass. The id belongs to the Telecom `Call` object, never to "the call that is current right now" - `teardownCall(endedDialId)` gets it from `onCallRemoved`.
- **Do not report a ring the operator ignored as ringing** (`GsmInCallService.ignoredCall`): for Telecom it rings on (the caller keeps hearing it), the laptop's status poll would show its Incoming line again every 4 s.
- **"Mic vol" has nothing to act on for a Bluetooth headset.** Its mic goes from the Bluetooth radio straight into the voice DSP (`VoiceMMode2_Tx Mixer SLIM_7_TX_MMode2`), no mixer volume sits on that road, and Android has no API for the headset's own mic gain. `RootUtils.updateMicVolume` (the codec's `DEC1..5 Volume`) covers the phone's own mic and a wired headset's mic only; `micVolStatus` reports which case it is, the website shows it. Do not add a slider path that pretends otherwise.
- **Keep the bundled `set_mixer_ctl` helper and its fallback in sync.** `GsmService` unpacks `app/src/main/assets/set_mixer_ctl`; `RootUtils` uses it for indexed writes and named reads, and retains `tinymix` fallback behavior if the asset is unavailable. Do not remove the fallback without verifying the packaged binary and the affected root mixer operations. Rebuild the asset with `NDK=/home/kali/android-sdk/ndk/android-ndk-r27c ./native/set_mixer_ctl/build_arm64.sh` when its C source changes. The old claim that a kernel-dropped VoiceMMode2 slot caused the call PCM injection failure was a misdiagnosis; the live CS-call TX tap is rejected by the ADSP.
