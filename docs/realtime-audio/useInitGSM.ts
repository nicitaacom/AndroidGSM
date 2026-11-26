import type { RefObject } from "react"
import { useEffect, useRef, useState } from "react"
import { usePathname } from "next/navigation"
import { isEqual } from "lodash"
import moment from "moment-timezone"

import type { TCallLog, TCallLogType } from "@/ts/TCallLog"
import type { TGSMSim } from "@/ts/TGSMSim"
import { MUSIC_TAB_ID, useMusicStore } from "@/widgets/MusicPanel/index"
import { uploadRecordingFn } from "../functions/uploadRecordingFn"
import { insertCallLogsFn } from "../functions/insertCallLogsFn"
import { retryUploadFn } from "../functions/retryUploadFn"
import { useCallingSetupStore } from "../store/useCallingSetupStore"
import { useCallLogsStore } from "../store/useCallLogsStore"
import { useRecordings } from "../store/useRecordings"
import { useGSMStore } from "../store/useGSMStore"
import { getGsmRequestHeaders } from "@/utils/getGsmRequestHeaders"
import useAccountsStore from "@/store/useAccountsStore"
import { useToast } from "@/store/shared/useToast"

type AudioPacket = {
  role: "browser" | "android"
  deviceToken: string
  dir: "toAndroid" | "toBrowser"
  codec: "pcm16"
  seq: number
  ts: number
  sampleRate: 8000 | 16000
  audio: string
}

type SimAccount = {
  id: string
  componentName: string
  label: string
  simSlotIndex: number
}

// the laptop's 💻 line of a dial's quality log (10.11.2026, leads answered "Verbindung ist schlecht"): the lead's voice
// from the answer to the hang-up - a gap between 2 chunks = her voice reached the laptop late, a playback hole = the
// schedule emptied before the next chunk came, a silence he heard. It goes to the VPS log next to the phone's 📶 / 🌐
// lines and the VPS relay line (the Logs box in GSMConfig)
type DialRxStats = {
  startedAt: number
  lastChunkAt: number
  chunks: number
  maxGapMs: number
  slowGaps: number
  holeCount: number
}
const SLOW_GAP_MS = 300

// the rows GET_CALL_LOG asks the phone for at every socket open and every phone connect (plan-05 task 9)
const CALL_LOG_ROWS_ON_OPEN = 50
// the ended call's gsm:call-log-row comes 1-5 s after gsm:call-ended (the phone's end cue, then up to 3 s for its call
// log row) - none by then = it went missing, GET_CALL_LOG asks the phone's newest rows again
const CALL_LOG_ROW_WAIT_MS = 8_000
const CALL_LOG_ROWS_AFTER_END = 5
// the phone encodes a recording in a few seconds (a 30-minute call in ~30 s) - none by then = its 2nd row went missing,
// GET_CALL_LOG lists the files it still holds
const RECORDING_READY_WAIT_MS = 60_000
// the status poll: a live Ready dot on /dialer, a light touch on every other page
const STATUS_POLL_MS_ON_DIALER = 2_000
const STATUS_POLL_MS_ELSEWHERE = 10_000
// a dial's first audio (the ringback) comes 1-3 s after the request (11.11.2026 logcat: OFFHOOK 0.7 s and 3 s after it)
const DIAL_FIRST_AUDIO_WAIT_MS = 10_000
// status polls in a row the phone's own call state has to disagree with the card before the card takes it - 1 poll is
// the normal lag of a dial or a hang-up
const PHONE_CALL_MISMATCH_POLLS = 2
// SET_GAIN goes out this long after the last move of "Output vol" / "Mic vol" - a slider drag is 1 command, not 80
const GAIN_SEND_WAIT_MS = 250
// the lead's voice held back while the internet stalls: up to 2 s (100 chunks of 20 ms) wait in the queue, then play at
// x2 until the delay is gone. Above CATCH_UP_START_CHUNKS the x2 starts, at CATCH_UP_STOP_CHUNKS it is back at x1
const MAX_QUEUE = 100
const CATCH_UP_START_CHUNKS = 10
const CATCH_UP_STOP_CHUNKS = 3
// the reason under a disabled [Call] when /api/gsm/status has none of its own - /api/gsm/status counts a phone quiet
// for 30 s as gone
const GSM_PHONE_QUIET_ERROR = "The phone has not answered for 30 s - open GSM Gateway on it and check its internet"
const GSM_NO_PHONE_ERROR = "No phone connected - scan the QR code in ⚙ Settings -> GSM with GSM Gateway on the phone"
// RECORDING_FAILED's reason when the upload link is past its 2 h at the phone's PUT - Supabase Storage answers
// HTTP 400 {"error":"InvalidJWT","message":"\"exp\" claim timestamp check failed"}
const EXPIRED_UPLOAD_LINK_REGEX = /claim timestamp check failed/

// a call log row as the phone sends it (CALL_REPORT / CALL_LOG) -> the store's row; the id comes as a number
function toCallLog(row: Record<string, unknown>): TCallLog {
  return {
    id: String(row.id),
    number: typeof row.number === "string" ? row.number : "",
    type: row.type as TCallLogType,
    startedAt: Number(row.startedAt),
    talkSec: Number(row.talkSec),
  }
}

function countDialRxChunk(stats: DialRxStats | null) {
  if (!stats) return
  const now = Date.now()
  if (stats.lastChunkAt) {
    const gapMs = now - stats.lastChunkAt
    stats.maxGapMs = Math.max(stats.maxGapMs, gapMs)
    if (gapMs > SLOW_GAP_MS) stats.slowGaps++
  }
  stats.lastChunkAt = now
  stats.chunks++
}

// a browser that knows its own connection (navigator.connection) adds it, another browser leaves that part out
function getDialRxLine(stats: DialRxStats) {
  const durationSec = Math.max(1, Math.round((Date.now() - stats.startedAt) / 1000))
  const clock = `${Math.floor(durationSec / 60)}:${String(durationSec % 60).padStart(2, "0")}`
  const { connection } = navigator as Navigator & { connection?: { effectiveType?: string; downlink?: number; rtt?: number } }
  const browserNetwork = connection
    ? ` · browser network ${connection.effectiveType ?? "?"}, ~${connection.downlink ?? "?"} Mbit/s, ${connection.rtt ?? "?"} ms`
    : ""
  return (
    `💻 DIAL ${clock} laptop · ${stats.chunks} chunks, ${(stats.chunks / durationSec).toFixed(1)}/s (50 = real time)` +
    ` · arrival gaps over ${SLOW_GAP_MS} ms: ${stats.slowGaps}, longest ${stats.maxGapMs} ms` +
    ` · playback holes ${stats.holeCount}${browserNetwork}`
  )
}

const UTC_STAMP_REGEX = /^\[(\d{4}-\d{2}-\d{2}T[\d:.]+Z)\]/

// "[2026-11-12T16:27:03.120Z] ..." -> "[12.11 17:27:03] ..." - the VPS stamps every line in UTC, the Logs box shows
// this laptop's own time, so a stop seen at 17:27 is found by searching "17:27"
function toLocalTimeLogLine(line: string) {
  const stamp = UTC_STAMP_REGEX.exec(line)?.[1]
  if (!stamp) return line
  return line.replace(UTC_STAMP_REGEX, `[${moment(stamp).format("DD.MM HH:mm:ss")}]`)
}

// 1 chunk of the lead's voice at x2, pitch kept: under a Hann window, its rising 1st half laid over the falling 2nd half
// of the chunk before (`tail`) - a block half as long. `nextTail` = this chunk's falling 2nd half, for the next chunk
function toDoubleSpeedBlock(chunk: Float32Array, tail: Float32Array | null) {
  const half = chunk.length >> 1
  const block = new Float32Array(half)
  const nextTail = new Float32Array(half)
  // a tail of another length belongs to a chunk of another size - nothing to lay it over
  const sameSizeTail = tail !== null && tail.length === half ? tail : null
  for (let sampleIndex = 0; sampleIndex < half; sampleIndex++) {
    const rise = 0.5 - 0.5 * Math.cos((Math.PI * sampleIndex) / half)
    block[sampleIndex] = chunk[sampleIndex] * rise + (sameSizeTail ? sameSizeTail[sampleIndex] : 0)
    nextTail[sampleIndex] = chunk[half + sampleIndex] * (1 - rise)
  }
  return { block, nextTail }
}

// the 1st chunk back at x1 after the x2 catch-up: it fades in under the falling 2nd half of the last x2 chunk, so the
// switch has no click and no jump in loudness
function toFadedInChunk(chunk: Float32Array, tail: Float32Array) {
  const samples = chunk.slice()
  const fadeLength = Math.min(tail.length, samples.length)
  for (let sampleIndex = 0; sampleIndex < fadeLength; sampleIndex++) {
    const rise = 0.5 - 0.5 * Math.cos((Math.PI * sampleIndex) / fadeLength)
    samples[sampleIndex] = samples[sampleIndex] * rise + tail[sampleIndex]
  }
  return samples
}

/**
 * Utility: Downsample Float32Array audio buffer to 16kHz.
 * WARNING: using website's mic is a hard DSP (microchip) limit - SIM require KYC (that's why I hit KYC on twilio or telnyx)
 * The only workaround I found is to use raspberry PI + rooted android 10 with SIM
 */
function downsampleTo(buffer: Float32Array, inputSampleRate: number, destRate: number): Float32Array {
  if (inputSampleRate === destRate) return buffer
  const ratio = inputSampleRate / destRate
  const newLength = Math.round(buffer.length / ratio)
  const result = new Float32Array(newLength)
  let offsetResult = 0
  let offsetBuffer = 0
  while (offsetResult < result.length) {
    const nextOffset = Math.round((offsetResult + 1) * ratio)
    let accum = 0,
      count = 0
    for (let sampleIndex = offsetBuffer; sampleIndex < nextOffset && sampleIndex < buffer.length; sampleIndex++) {
      accum += buffer[sampleIndex]
      count++
    }
    result[offsetResult] = count > 0 ? accum / count : 0
    offsetResult++
    offsetBuffer = nextOffset
  }
  return result
}

/**
 * Converts a Float32Array of audio samples (range -1..1) to base64-encoded PCM16 (little-endian).
 */
function cleanAndEncodePcm16(downsampled: Float32Array) {
  const pcm16 = new Int16Array(downsampled.length)
  for (let sampleIndex = 0; sampleIndex < downsampled.length; sampleIndex++) {
    const sample = Math.max(-1, Math.min(1, downsampled[sampleIndex]))
    pcm16[sampleIndex] = sample < 0 ? sample * 0x8000 : sample * 0x7fff
  }

  const bytes = new Uint8Array(pcm16.buffer)
  let binary = ""
  for (let byteIndex = 0; byteIndex < bytes.length; byteIndex++) {
    binary += String.fromCharCode(bytes[byteIndex])
  }

  return btoa(binary)
}

/**
 * useInitGSM - Comprehensive GSM calling hook
 * Manages:
 * - Device token discovery and registration
 * - Call state machine (idle -> dialing -> connected -> ended)
 * - Audio capture and playback with jitter buffering
 * - WebSocket connection for bidirectional audio + every phone -> laptop event as a frame on it (no Pusher since 06.11.2026)
 * - DTMF tone sending
 */
export const useInitGSM = (dtmfTimeoutRef: RefObject<NodeJS.Timeout | null>, endSoundRef: RefObject<HTMLAudioElement | null>) => {
  const {
    callingSetup,
    isCalling,
    isConnected,
    isMuted,
    setDTMFTone,
    setIsReady,
    setError,
    setIsConnected,
    setIsCalling,
    setIncomingNumber,
    setPhoneNumber,
  } = useCallingSetupStore()
  // deviceToken has exactly one real reader/writer (this hook) - DialerSetup.tsx only ever touches
  // sims/selectedSim on useGSMStore, never deviceToken - so it stays local useState instead of a
  // zustand field. A whole-store destructure here would still subscribe to every field in
  // useGSMStore (sims, selectedSim), and the status poll updates `sims` every 2s.
  // the bearer the phone and this page meet on is the userId (his pick 06.11.2026) - the status poll and the socket
  // wait for it
  const { userId } = useAccountsStore()
  const isDialerPage = usePathname() === "/dialer"
  const [deviceToken, setDeviceToken] = useState("")
  // call() / hungUp() / sendDTMF() are held by handleCall from the first render - deviceTokenRef lets them read the
  // fresh token. setError/setIsReady are zustand setters (always stable), called directly with no ref
  const deviceTokenRef = useRef(deviceToken)
  // eslint-disable-next-line local-rules/no-ref-mirror-effect -- see comment above
  useEffect(() => {
    deviceTokenRef.current = deviceToken
  })

  // Audio context and WebSocket management
  const audioContextRef = useRef<AudioContext | null>(null)
  const wsRef = useRef<WebSocket | null>(null)
  const mediaStreamRef = useRef<MediaStream | null>(null)
  const processorRef = useRef<ScriptProcessorNode | null>(null)

  // Audio sequence tracking and jitter buffer
  const seqTxRef = useRef(0)
  const rxQueueRef = useRef<Map<number, Float32Array>>(new Map())
  const nextRxSeqRef = useRef(0)
  const rxEnqueueSeqRef = useRef(0)
  const playoutTimerRef = useRef<NodeJS.Timeout | null>(null)
  const isPlayoutRunningRef = useRef(false)

  // Cleanup refs to prevent memory leaks
  const isCleaningUpRef = useRef(false)
  const statusFailureCountRef = useRef(0)
  const wsReconnectTimerRef = useRef<NodeJS.Timeout | null>(null)
  const duplexValidationModeRef = useRef(false)
  const isTestAudioActiveRef = useRef(false)
  const isCallActiveRef = useRef(false) // true between call() and hungUp()/CALL_ENDED
  // the call on the card rang in and he answered it - its "Recent Calls" row at the hang-up reads "incoming"
  const isIncomingCallRef = useRef(false)
  // true from his hang-up until the next dial, answer, connect or test - the phone streams the ringback until the
  // hang-up reaches it, and those late chunks must not play after the end cue
  const isHungUpRef = useRef(false)
  // true from this tab's dial until the phone sends that dial's first audio (its ringback), a connect or a hang-up. A
  // gsm:call-ended names no call, so one in that gap is the call before's late end
  const isDialAudioPendingRef = useRef(false)
  // true from [Answer] on a waiting call (the active call hangs up first) until gsm:call-connected - that frame then
  // makes it this tab's call (number, end cue), the same as an [Answer] with no call on
  const isAnswerAfterHangUpRef = useRef(false)
  // this tab's own id of the call on its card - made at the dial / the answer, sent to the phone, and back on its
  // gsm:call-connected / gsm:call-ended frames. A gsm:call-ended with another id is the call before's late end and
  // never ends this card; null = no call, or a call with no id (made on the phone itself)
  const currentDialIdRef = useRef<string | null>(null)
  // status polls in a row the phone's own call state disagreed with the card (updCallFromPhone)
  const phoneCallMismatchCountRef = useRef(0)
  const simsRef = useRef<SimAccount[]>([])
  const selectedSimRef = useRef<SimAccount | null>(null)
  const isServiceActiveRef = useRef(false)
  const isTestActiveRef = useRef(false)
  const serviceStateSeededRef = useRef(false)
  const triggerCallEndedRef = useRef<() => void>(() => {})
  // the audio cleanup 6 s after an end - the next dial runs it at once, so auto dial's next lead (plan-07) answered in
  // under 6 s keeps its mic and playout
  const endCleanupTimeoutRef = useRef<NodeJS.Timeout | null>(null)
  // the wait for the ended call's gsm:call-log-row - the row clears it, the end of it sends GET_CALL_LOG
  const callLogRowTimeoutRef = useRef<NodeJS.Timeout | null>(null)
  const startMicCaptureRef = useRef<() => Promise<void>>(async () => {})
  const stopMicCaptureRef = useRef<() => void>(() => {})
  const flushEndCleanupRef = useRef<() => void>(() => {})
  // the gain this laptop plays the call at: "Output vol", or its "ringing while music plays" share while it rings
  const playbackGainRef = useRef(1.0)
  // what the phone gets: "Output vol" for the headset paired to it, and the ringing share for the dial's own sound only
  // - the headset's 1 level holds the song too (AndroidGSM CallController.applyRingingQuieter)
  const phoneGainsRef = useRef({ playbackGain: 1.0, ringingGain: 1 })
  // the phone gains SET_GAIN last sent - the same pair twice sends nothing
  const sentPhoneGainsRef = useRef<{ playbackGain: number; ringingGain: number } | null>(null)
  const gainSendTimeoutRef = useRef<NodeJS.Timeout | null>(null)
  // the 💻 line's numbers - set at gsm:call-connected, sent and cleared at the call's end
  const dialRxStatsRef = useRef<DialRxStats | null>(null)
  // the schedule emptied mid-dial - counted once, when the lead's voice plays again
  const isPlayoutHoleRef = useRef(false)
  // x2 playout after a stall: true while the queue is being caught up, and the 2nd half of the last chunk played at
  // x2 (it overlaps the 1st half of the next one)
  const isCatchingUpRef = useRef(false)
  const catchUpTailRef = useRef<Float32Array | null>(null)

  // the laptop's mic goes to the phone in TEST mode only: on a GSM call the remote party hears the phone's own mic /
  // the headset's mic, never this stream (the firmware wall in AndroidGSM/CLAUDE.md) - sent anyway it only takes up
  // the phone's Wi-Fi, the same 2.4 GHz radio its Bluetooth call link uses
  const shouldStreamMic = () => isTestAudioActiveRef.current || duplexValidationModeRef.current

  const isDuplexValidationEnabled = () => {
    if (typeof window === "undefined") return false

    try {
      const fromStorage = window.localStorage.getItem("gsm.duplexValidation")
      if (fromStorage === "1" || fromStorage === "true") return true
    } catch {
      // localStorage can fail in strict browser/privacy modes
    }

    const params = new URLSearchParams(window.location.search)
    const fromQuery = params.get("gsmDuplexValidation")
    return fromQuery === "1" || fromQuery === "true"
  }

  /**
   * 0. INITIALIZE AUDIO CONTEXT — DEFERRED TO FIRST USER GESTURE
   * ⚠️ DO NOT create AudioContext eagerly on mount. Browsers block AudioContexts that are
   * created OR resumed before a user gesture (click/keydown) and emit:
   * "The AudioContext was not allowed to start. It must be resumed (or created) after a user gesture on the page."
   * We register click/keydown listeners and create-or-resume the context lazily on the first event.
   */
  useEffect(() => {
    duplexValidationModeRef.current = isDuplexValidationEnabled()
    if (duplexValidationModeRef.current) {
      console.info(
        "[gsm/duplex-test] enabled (query: ?gsmDuplexValidation=1 or localStorage[gsm.duplexValidation]=1);" +
          " uses the existing socket",
      )
    }

    const initOrResume = () => {
      if (!audioContextRef.current) {
        try {
          // Force 16kHz so createBuffer(…, 16000) is native — no browser resampling artifacts
          const context = new (window.AudioContext ||
            (window as Window & { webkitAudioContext?: typeof AudioContext }).webkitAudioContext)({ sampleRate: 16000 })
          audioContextRef.current = context
          console.info("[gsm] AudioContext created on user gesture", { sampleRate: context.sampleRate })
        } catch (error) {
          console.error("[gsm] failed to create AudioContext", error)
          setError("Audio not available in this browser. Calls have no sound - please reload the page or try another browser")
        }
      } else if (audioContextRef.current.state === "suspended") {
        audioContextRef.current
          .resume()
          .then(() => console.info("[gsm] AudioContext resumed by user gesture"))
          .catch(() => {})
      }
    }

    document.addEventListener("click", initOrResume)
    document.addEventListener("keydown", initOrResume)
    return () => {
      document.removeEventListener("click", initOrResume)
      document.removeEventListener("keydown", initOrResume)
    }
  }, [])
  /**
   * Helper function to decode and queue audio chunks
   */
  const enqueueBase64Audio = (base64Audio: string) => {
    try {
      // Decode base64 to bytes
      const binaryString = atob(base64Audio)
      const bytes = new Uint8Array(binaryString.length)
      for (let byteIndex = 0; byteIndex < binaryString.length; byteIndex++) {
        bytes[byteIndex] = binaryString.charCodeAt(byteIndex)
      }

      // Convert bytes to Int16 explicitly as little-endian PCM16
      const sampleCount = Math.floor(bytes.byteLength / 2)
      const float32Array = new Float32Array(sampleCount)
      const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength)

      const pg = playbackGainRef.current
      for (let sampleIndex = 0; sampleIndex < sampleCount; sampleIndex++) {
        const s16 = view.getInt16(sampleIndex * 2, true)
        float32Array[sampleIndex] = Math.max(-1, Math.min(1, (s16 / 32768.0) * pg))
      }

      // Queue audio with sequence number for ordering
      const seq = rxEnqueueSeqRef.current++
      rxQueueRef.current.set(seq, float32Array)

      // Prevent unbounded queue growth (drop old packets if queue too large)
      if (rxQueueRef.current.size > MAX_QUEUE) {
        const oldestSeq = Math.min(...Array.from(rxQueueRef.current.keys()))
        rxQueueRef.current.delete(oldestSeq)

        // Keep playout cursor in sync with queue drops; otherwise we can stall forever
        // waiting for a sequence number that was already evicted.
        if (nextRxSeqRef.current <= oldestSeq) {
          nextRxSeqRef.current = oldestSeq + 1
        }

        console.warn("[gsm/audio-queue] dropped old packet", oldestSeq, "queue size:", rxQueueRef.current.size)
      }

      // Debug logging
      if (seq % 100 === 0) {
        console.log(
          "[gsm/audio-queue] enqueued packet",
          seq,
          "queue size:",
          rxQueueRef.current.size,
          "samples:",
          float32Array.length,
        )
      }
    } catch (error) {
      console.error("[gsm/audio-decode] failed to decode audio chunk", error)
    }
  }

  const resetInboundAudioState = () => {
    rxQueueRef.current.clear()
    nextRxSeqRef.current = 0
    rxEnqueueSeqRef.current = 0
    isCatchingUpRef.current = false
    catchUpTailRef.current = null
  }

  // Tracks the AudioContext time at which the next chunk should start playing.
  // Scheduling chunks end-to-end eliminates gaps/overlaps caused by setInterval jitter.
  const nextPlayTimeRef = useRef(0)
  // Initial buffering delay before first playback (seconds) — absorbs network jitter
  const PLAYOUT_BUFFER_S = 0.4 // 400ms — enough headroom for re-anchor after silence gap
  // How far ahead the schedule is filled (seconds) - just past PLAYOUT_BUFFER_S: a chunk handed to the AudioContext
  // plays at x1 for good, so what a stall held back stays in rxQueueRef, where the x2 catch-up below reaches it. A
  // longer schedule keeps every stall in the call as a delay of its own length
  const SCHEDULE_AHEAD_S = 0.5
  const playoutCountRef = useRef(0)
  // every chunk already handed to the AudioContext - stopPlayoutLoop leaves them playing, stopScheduledAudio stops
  // them, so the ringback burst scheduled up to SCHEDULE_AHEAD_S ahead does not play after his hang-up
  const scheduledSourcesRef = useRef(new Set<AudioBufferSourceNode>())

  // Drains the rx queue and schedules all available chunks into the AudioContext
  // timeline up to SCHEDULE_AHEAD_S ahead of current time. Called on every new
  // chunk arrival — no polling timer needed.
  const drainAndSchedule = () => {
    const context = audioContextRef.current
    if (!context || !isPlayoutRunningRef.current) return

    if (context.state !== "running") {
      context.resume().catch(() => {})
      return
    }

    // Anchor on fresh start (nextPlayTime===0) OR when the schedule head has fallen
    // behind current time — the latter happens after a ringback silence gap: the silence
    // is NOT sent as PCM, so no chunks arrive for 4s, nextPlayTimeRef stays wherever the
    // last tone chunk ended, and by the time the next tone burst arrives it is in the past.
    // Re-anchoring in that case gives the new burst a clean 150ms buffer start with no click.
    if (nextPlayTimeRef.current === 0 || nextPlayTimeRef.current < context.currentTime) {
      if (nextPlayTimeRef.current !== 0) isPlayoutHoleRef.current = true
      nextPlayTimeRef.current = context.currentTime + PLAYOUT_BUFFER_S
    }

    // Fill the lookahead window with as many queued chunks as are available
    while (nextPlayTimeRef.current < context.currentTime + SCHEDULE_AHEAD_S) {
      const expectedSeq = nextRxSeqRef.current
      let seqToPlay = expectedSeq
      let chunk = rxQueueRef.current.get(seqToPlay)

      // Recover from packet loss/eviction gaps by jumping to the next available chunk.
      if (!chunk && rxQueueRef.current.size > 0) {
        const availableSeqs = Array.from(rxQueueRef.current.keys())
        const minAvailableSeq = Math.min(...availableSeqs)
        if (minAvailableSeq > expectedSeq) {
          console.warn("[gsm/playback] seq gap detected, skipping", { expected: expectedSeq, next: minAvailableSeq })
          seqToPlay = minAvailableSeq
          nextRxSeqRef.current = minAvailableSeq
          chunk = rxQueueRef.current.get(seqToPlay)
          // Gap in getUserMediaResp — reset schedule head so next chunk anchors fresh
          nextPlayTimeRef.current = context.currentTime + PLAYOUT_BUFFER_S
        }
      }

      if (!chunk || chunk.length === 0) break // queue empty — wait for more chunks

      rxQueueRef.current.delete(seqToPlay)
      nextRxSeqRef.current = seqToPlay + 1
      playoutCountRef.current++

      // The internet stalled and then gave everything at once: more than CATCH_UP_START_CHUNKS wait in the queue. They
      // play at x2 until the delay is gone - he hears what the lead said in the stall and is back on live sound
      let samples = chunk
      if (isCatchingUpRef.current || rxQueueRef.current.size > CATCH_UP_START_CHUNKS) {
        isCatchingUpRef.current = rxQueueRef.current.size > CATCH_UP_STOP_CHUNKS
        const { block, nextTail } = toDoubleSpeedBlock(chunk, catchUpTailRef.current)
        samples = block
        catchUpTailRef.current = nextTail
      } else if (catchUpTailRef.current) {
        samples = toFadedInChunk(chunk, catchUpTailRef.current)
        catchUpTailRef.current = null
      }
      // a 1-sample chunk at x2 has no half to play
      if (samples.length === 0) continue

      try {
        const buf = context.createBuffer(1, samples.length, 16000)
        buf.getChannelData(0).set(samples)

        const src = context.createBufferSource()
        src.buffer = buf
        src.connect(context.destination)
        src.start(nextPlayTimeRef.current)
        scheduledSourcesRef.current.add(src)
        src.onended = () => scheduledSourcesRef.current.delete(src)
        nextPlayTimeRef.current += samples.length / 16000
        if (isPlayoutHoleRef.current && dialRxStatsRef.current) dialRxStatsRef.current.holeCount++
        isPlayoutHoleRef.current = false

        if (playoutCountRef.current % 50 === 0) {
          console.log(
            "[gsm/playback] scheduled chunk seq",
            seqToPlay,
            "total:",
            playoutCountRef.current,
            "ahead:",
            (nextPlayTimeRef.current - context.currentTime).toFixed(3) + "s",
          )
        }
      } catch (error) {
        console.error("[gsm/playback] error scheduling chunk", error)
      }
    }
  }

  const ensurePlayoutLoop = () => {
    const context = audioContextRef.current
    if (!context || isPlayoutRunningRef.current) return

    if (context.state === "suspended") {
      context.resume().catch((error: unknown) => console.error("[gsm/playback] resume error", error))
    }

    isPlayoutRunningRef.current = true
    nextPlayTimeRef.current = 0
    playoutCountRef.current = 0
    console.info("[gsm/playback] scheduler started", { state: context.state })

    // Heartbeat timer: fires every 20ms to catch any chunks that arrived between
    // drainAndSchedule() calls (e.g. during a gap recovery). Low overhead since
    // most work is done eagerly in drainAndSchedule() on each ws.onmessage.
    playoutTimerRef.current = setInterval(() => drainAndSchedule(), 20)
  }

  const stopPlayoutLoop = () => {
    if (playoutTimerRef.current) clearInterval(playoutTimerRef.current)
    playoutTimerRef.current = null
    isPlayoutRunningRef.current = false
    nextPlayTimeRef.current = 0
  }

  // his hang-up only - at the answer the same stop would cut her first words
  const stopScheduledAudio = () => {
    scheduledSourcesRef.current.forEach(src => src.stop())
    scheduledSourcesRef.current.clear()
  }

  // the answer (Telecom STATE_ACTIVE on the phone): the gsm:call-connected frame, or the status poll when that frame
  // went missing. dialId = the call the phone answered, null when it names none
  const setCallConnected = (dialId: string | null) => {
    const { isConnected } = useCallingSetupStore.getState()
    if (isConnected) return
    isHungUpRef.current = false
    isDialAudioPendingRef.current = false
    if (dialId !== null) currentDialIdRef.current = dialId
    if (isAnswerAfterHangUpRef.current) {
      isAnswerAfterHangUpRef.current = false
      isCallActiveRef.current = true
      // the hung-up call's late gsm:call-ended set a cleanup 6 s on, in the middle of this call - hungUp did it already
      if (endCleanupTimeoutRef.current) clearTimeout(endCleanupTimeoutRef.current)
      endCleanupTimeoutRef.current = null
      const { incomingNumber } = useCallingSetupStore.getState()
      if (incomingNumber !== null) setPhoneNumber(incomingNumber)
    }
    setIncomingNumber(null)
    setIsCalling(false)
    setIsConnected(true)
    console.info("[gsm/call-connected] fired", { deviceToken: deviceTokenRef.current, dialId })
    const context = audioContextRef.current
    if (context?.state === "suspended") context.resume().catch(() => {})
    // Flush any buffered ringback-tone tail so live call audio starts immediately - the phone sends ~1 s of
    // ringback ahead, and without this the swell keeps playing for up to a second after the remote answers
    resetInboundAudioState()
    nextPlayTimeRef.current = 0
    isPlayoutHoleRef.current = false
    dialRxStatsRef.current = { startedAt: Date.now(), lastChunkAt: 0, chunks: 0, maxGapMs: 0, slowGaps: 0, holeCount: 0 }
    ensurePlayoutLoop()
  }

  // The phone's own call state (the status poll's `call`) is what the card ends up on. One frame that goes missing, or
  // one that comes for another call, leaves the card wrong for good: the lead still on the line under "Ready" with no
  // [Hang Up], or "Calling..." with nothing dialing. PHONE_CALL_MISMATCH_POLLS polls in a row with a disagreement and
  // the card takes the phone's state - a dial or a hang-up on its way settles within 1 poll
  const updCallFromPhone = (phoneCall: API.GSMPhoneCall) => {
    const { isCalling, isConnected, incomingNumber, phoneNumber, callStartedAt } = useCallingSetupStore.getState()
    const isCallOnCard = isCalling || isConnected
    // [Answer] is pressed and the phone has not answered yet - the ring is this card's call
    const isAnswering = isCalling && !isConnected && incomingNumber !== null && incomingNumber === phoneNumber
    const isCallOnPhone =
      phoneCall.callState === "dialing" || phoneCall.callState === "active" || (isAnswering && phoneCall.callState === "ringing")
    // a dial or an answer this tab just sent - the phone takes up to DIAL_FIRST_AUDIO_WAIT_MS to show it
    const isJustStarted = callStartedAt === null || Date.now() - callStartedAt < DIAL_FIRST_AUDIO_WAIT_MS
    const isCallMismatch = isCallOnCard !== isCallOnPhone && !(isCallOnCard && isJustStarted)
    const isAnswerMismatch = isCallOnCard && isCallOnPhone && !isAnswering && isConnected !== (phoneCall.callState === "active")
    const isRingMismatch = phoneCall.isRinging !== (incomingNumber !== null) && !isAnswerAfterHangUpRef.current
    if (!isCallMismatch && !isAnswerMismatch && !isRingMismatch) {
      phoneCallMismatchCountRef.current = 0
      return
    }
    phoneCallMismatchCountRef.current += 1
    if (phoneCallMismatchCountRef.current < PHONE_CALL_MISMATCH_POLLS) return
    phoneCallMismatchCountRef.current = 0
    console.warn("[gsm/status] the card takes the phone's own call state", phoneCall)

    if (isRingMismatch) setIncomingNumber(phoneCall.isRinging ? phoneCall.ringingNumber : null)
    if (isCallMismatch && isCallOnPhone) {
      // a call is on the phone with no card: the card comes back with [Hang Up]
      flushEndCleanupRef.current()
      isCallActiveRef.current = true
      isHungUpRef.current = false
      isDialAudioPendingRef.current = false
      currentDialIdRef.current = phoneCall.callDialId || null
      if (phoneCall.callNumber) setPhoneNumber(phoneCall.callNumber)
      if (phoneCall.callState === "active") setCallConnected(null)
      else setIsCalling(true)
      return
    }
    if (isCallMismatch) {
      // the card shows a call the phone does not have - the same end a gsm:call-ended frame gives it
      currentDialIdRef.current = null
      const endedAt = Date.now()
      queueMicrotask(() => useCallingSetupStore.getState().setCallEndedAt(endedAt))
      triggerCallEndedRef.current()
      return
    }
    if (!isAnswerMismatch) return
    if (phoneCall.callState === "active") setCallConnected(null)
    else {
      setIsConnected(false)
      setIsCalling(true)
    }
  }

  /**
   * 1. DEVICE DISCOVERY & REGISTRATION
   * Polls /api/gsm/status to find connected device and keep it alive
   */
  useEffect(() => {
    async function selectDeviceToken() {
      // not signed in yet = nothing to ask
      const gsmHeaders = getGsmRequestHeaders()
      if (!gsmHeaders) return
      try {
        const response = await fetch("/api/gsm/status", { cache: "no-store", headers: gsmHeaders })
        if (!response.ok) throw new Error(await response.text())
        const data = await response.json()

        const authorized = !!data?.isAuthorized
        const nextDeviceToken = data?.deviceToken as string | undefined

        if (nextDeviceToken) {
          // Avoid token flapping when multiple devices are online
          if (!deviceToken) {
            setDeviceToken(nextDeviceToken)
            queueMicrotask(() => useGSMStore.getState().setPhoneDeviceToken(nextDeviceToken))
            console.info("[gsm] device discovered", { deviceToken: nextDeviceToken })
          } else if (deviceToken !== nextDeviceToken) {
            console.warn("[gsm] multiple devices detected, keeping selected token", {
              selected: deviceToken,
              suggested: nextDeviceToken,
            })
          }
        }

        // Update SIM list whenever status returns it; auto-select first SIM if none selected.
        // ⚠️ Defer store sets via queueMicrotask — calling setSims/setSelectedSim synchronously
        // inside the poll fires Zustand subscribers during React render → "setState during render" warning.
        if (Array.isArray(data?.sims) && data.sims.length > 0) {
          simsRef.current = data.sims as SimAccount[]
          if (!selectedSimRef.current) selectedSimRef.current = data.sims[0]
          queueMicrotask(() => {
            useGSMStore.getState().setSims(data.sims)
            const { selectedSim, setSelectedSim } = useGSMStore.getState()
            // the selected SIM as the phone reports it now - one kept in localStorage from before the phone sent
            // countryIso has none, and a German SIM showed the other countries' recording law
            const sameSim = (data.sims as TGSMSim[]).find(sim => sim.id === selectedSim?.id)
            if (!selectedSim) setSelectedSim(data.sims[0])
            else if (sameSim && !isEqual(sameSim, selectedSim)) setSelectedSim(sameSim)
          })
        }

        const prevTest = isTestActiveRef.current
        isTestActiveRef.current = data?.isTestActive ?? false

        if (prevTest !== isTestActiveRef.current) {
          console.info("[gsm/status] state changed", {
            isTestActive: isTestActiveRef.current,
          })
        }

        statusFailureCountRef.current = 0
        // isReady + error belong to the SELECTED setup - with Twilio picked, a ready phone would show "Ready" over a
        // Twilio line that has no number
        const { callingSetup } = useCallingSetupStore.getState()
        if (callingSetup !== "gsm") return
        const readyNow = authorized && !!nextDeviceToken
        const seedService = readyNow && !serviceStateSeededRef.current
        if (seedService) serviceStateSeededRef.current = true
        // not ready = the reason the card shows under its status: the route's own ("No devices connected"), or ours
        const notReadyError =
          typeof data?.error === "string" ? data.error : nextDeviceToken ? GSM_PHONE_QUIET_ERROR : GSM_NO_PHONE_ERROR
        const nextError = readyNow ? "" : notReadyError
        // the phone's own call state - null from an AndroidGSM / VPS build that sends none
        const phoneCall: API.GSMPhoneCall | null = data?.call ?? null
        const nextPhoneHeadset = phoneCall?.headset ?? null
        const nextPhoneMicVol = phoneCall?.micVol ?? null
        // Same defer as setSims above. These setters notify TradingStyleDialer.
        queueMicrotask(() => {
          setIsReady(readyNow)
          if (seedService) useCallingSetupStore.getState().setIsServiceActive(true)
          // the poll runs every 2 s - the same text again sets nothing (zustand-patterns rule 3)
          const { error } = useCallingSetupStore.getState()
          if (error !== nextError) setError(nextError)
          // what is paired to the phone + where "Mic vol" stands - the gear menu names what each slider acts on
          const { phoneHeadset, phoneMicVol, setPhoneAudio } = useGSMStore.getState()
          const isPhoneAudioSame = phoneHeadset === nextPhoneHeadset && phoneMicVol === nextPhoneMicVol
          if (!isPhoneAudioSame) setPhoneAudio(nextPhoneHeadset, nextPhoneMicVol)
          // an ignored ring reads "ringing" with isRinging false - the card shows none, auto dial waits for its end
          const isRingOnPhone = readyNow && (phoneCall?.callState === "ringing" || phoneCall?.isRinging === true)
          const { isPhoneRinging, setIsPhoneRinging } = useCallingSetupStore.getState()
          if (isPhoneRinging !== isRingOnPhone) setIsPhoneRinging(isRingOnPhone)
          const nextIgnoredRingNumber = readyNow ? (phoneCall?.ignoredNumber ?? "") : ""
          const { ignoredRingNumber, setIgnoredRingNumber } = useCallingSetupStore.getState()
          if (ignoredRingNumber !== nextIgnoredRingNumber) setIgnoredRingNumber(nextIgnoredRingNumber)
          if (readyNow && phoneCall) updCallFromPhone(phoneCall)
        })
      } catch (error) {
        statusFailureCountRef.current += 1
        const { callingSetup } = useCallingSetupStore.getState()
        if (callingSetup !== "gsm") return
        const dropReady = statusFailureCountRef.current >= 2
        const message = String(error)
        queueMicrotask(() => {
          if (dropReady) setIsReady(false)
          setError(message)
        })
        console.error("[gsm/status] error", error)
      }
    }

    selectDeviceToken()
    // the widget sits on every page (plan-05 task 6): 2 s on /dialer for a live Ready dot, 10 s elsewhere - the
    // events come on the socket, the poll only keeps the readiness and the SIMs fresh
    const id = setInterval(selectDeviceToken, isDialerPage ? STATUS_POLL_MS_ON_DIALER : STATUS_POLL_MS_ELSEWHERE)

    // Re-fetch immediately when tab regains focus - the socket may have dropped while hidden
    const onVisible = () => {
      if (document.visibilityState === "visible") selectDeviceToken()
    }
    document.addEventListener("visibilitychange", onVisible)

    return () => {
      clearInterval(id)
      document.removeEventListener("visibilitychange", onVisible)
    }
  }, [deviceToken, userId, isDialerPage])

  /**
   * 2. (was the Pusher binds - gone 06.11.2026, plan-05 task 6: every phone -> laptop event is a frame on the socket of
   * effect 4, "Pusher goes from the GSM road completely")
   */

  // the mic once the socket is open - the answer and a test start both need it, and neither may wait for the first
  // downlink packet (the downlink is silent while VOC_REC_DL slot 1 is off, so that auto-start never fires)
  const startMicWhenWsOpen = (label: string, attemptsLeft = 15) => {
    if (attemptsLeft <= 0) {
      console.error(`[gsm/${label}] WS never opened - mic aborted`)
      return
    }
    if (wsRef.current?.readyState === WebSocket.OPEN) {
      startMicCaptureRef.current().catch(error => console.error(`[gsm/${label}] mic error`, error))
      return
    }
    console.warn(`[gsm/${label}] WS not open, retrying... (${attemptsLeft} left)`)
    setTimeout(() => startMicWhenWsOpen(label, attemptsLeft - 1), 200) // 15 x 200 ms = 3 s max wait
  }

  // a command for the phone: /api/gsm/commands -> the VPS -> the phone's /ws/cmd. Declared before effect 4, which sends
  // GET_CALL_LOG from the socket's open
  const sendCommand = async (type: string, data: Record<string, unknown> = {}) => {
    const tok = deviceTokenRef.current
    if (!tok) {
      console.warn("[gsm/cmd] sendCommand called but deviceToken is empty", { type })
      return
    }
    await fetch("/api/gsm/commands", {
      method: "POST",
      headers: { "Content-Type": "application/json", ...(getGsmRequestHeaders() ?? {}) },
      body: JSON.stringify({ deviceToken: tok, commands: { type, data } }),
    })
  }

  // this tab is the one that hears the call - the VPS sends the phone's audio to the socket that claimed it, the events
  // to every tab (plan-05 edge case 4: two tabs both show the card, only the one that pressed Call / Answer gets audio)
  const claimAudio = () => {
    const ws = wsRef.current
    if (ws?.readyState !== WebSocket.OPEN) return
    ws.send(JSON.stringify({ type: "audio-owner", deviceToken: deviceTokenRef.current }))
  }

  /**
   * 3. AUDIO PIPELINE - Inbound audio decoding
   * Converts base64 PCM16 to Float32 and buffers with sequence tracking
   */

  /**
   * 4. WEBSOCKET CONNECTION - the audio and every phone -> laptop event
   * Establishes WebSocket at /ws/audio for bidirectional audio streaming; the server forwards the phone's events on it
   * as { type: "gsm:<event>", deviceToken, ...data } frames (gsm-outreach-tool forwardToBrowser)
   */
  useEffect(() => {
    if (callingSetup !== "gsm" || !deviceToken) return

    let isUnmounted = false

    console.info("[gsm/ws] init", { callingSetup, deviceToken })

    // one handler per frame type the VPS forwards - the audio packets have no type and take the path below the switch
    const frameHandlers: Record<string, (pkt: Record<string, unknown>) => void> = {
      // the phone's command socket (re)opened - a CALL_REPORT it sent while it was down never arrived, and a
      // GET_CALL_LOG sent then never reached it
      "gsm:device-connected": () => {
        setIsReady(true)
        setError("")
        sendCommand("GET_CALL_LOG", { limit: CALL_LOG_ROWS_ON_OPEN })
        // AndroidGSM started again with its own default volumes - "Output vol" and "Mic vol" go to it once more
        sentPhoneGainsRef.current = phoneGainsRef.current
        sendCommand("SET_GAIN", { ...phoneGainsRef.current, micGain: useGSMStore.getState().micVol })
      },
      // the dial - the phone took CALL_STARTED; a dial from another tab of this user shows here too, with its number
      // and its dialId (this tab's own dial holds the same id already)
      "gsm:call-started": pkt => {
        const { isCalling } = useCallingSetupStore.getState()
        if (!isCalling && typeof pkt.number === "string") setPhoneNumber(pkt.number)
        if (typeof pkt.dialId === "string") currentDialIdRef.current = pkt.dialId
        setIsCalling(true)
        setIsConnected(false)
      },
      // she rings (plan-05 task 7) - the card shows "Incoming · <number>" with [Ignore] [Answer]; an empty number is a
      // hidden one. While a call is on, the line shows under it with [Ignore] [Answer] (call waiting, task 19)
      "gsm:incoming-call": pkt => {
        setIncomingNumber(typeof pkt.number === "string" ? pkt.number : "")
        // false again only from the status poll - [Ignore] ends the card's ring at once, the caller's own goes on
        const { isPhoneRinging, setIsPhoneRinging } = useCallingSetupStore.getState()
        if (!isPhoneRinging) setIsPhoneRinging(true)
      },
      // the ring went away unanswered (she gave up, the ring timed out, or [Ignore] on the phone's own call screen) - the
      // card hides, an active call next to it stays
      "gsm:incoming-call-ended": () => {
        isAnswerAfterHangUpRef.current = false
        setIncomingNumber(null)
      },
      // the row of the call that just ended, from the phone's own call log (plan-05 task 8) - incoming, outgoing,
      // missed and rejected calls alike, with her number and the talk time. The row sits under `row`: flat next to the
      // frame's own `type`, its "outgoing" takes the frame type's place and the frame finds no handler here
      "gsm:call-log-row": pkt => {
        if (callLogRowTimeoutRef.current) clearTimeout(callLogRowTimeoutRef.current)
        callLogRowTimeoutRef.current = null
        if (typeof pkt.error === "string") {
          setError(`${pkt.error} - allow it in Android settings`)
          return
        }
        if (typeof pkt.row !== "object" || pkt.row === null) return
        const row = pkt.row as Record<string, unknown>
        const callLogId = String(row.id)
        // a recorded call's row comes twice: at the hang-up, and once the phone has its file - the 2nd one inserts nothing
        const { callLogs, setRecordingScriptName } = useCallLogsStore.getState()
        const isRowKnown = callLogs.some(callLog => callLog.id === callLogId)
        if (!isRowKnown) insertCallLogsFn([toCallLog(row)])

        const {
          preparingRecordingIds,
          pushPreparingRecordingId,
          removePreparingRecordingId,
          pushPendingRecordingIds,
          setMissingRecordingReason,
        } = useRecordings.getState()
        const isPreparing = preparingRecordingIds.includes(callLogId)
        if (row.isRecordingPending === true) {
          if (!isPreparing) pushPreparingRecordingId(callLogId)
          setTimeout(() => {
            const recordingsState = useRecordings.getState()
            if (!recordingsState.preparingRecordingIds.includes(callLogId)) return
            recordingsState.removePreparingRecordingId(callLogId)
            recordingsState.setMissingRecordingReason(callLogId, "the phone sent no recording within 60 s")
            sendCommand("GET_CALL_LOG", { limit: CALL_LOG_ROWS_AFTER_END })
          }, RECORDING_READY_WAIT_MS)
          return
        }
        if (isPreparing) removePreparingRecordingId(callLogId)
        if (typeof row.recordingError === "string") setMissingRecordingReason(callLogId, row.recordingError)
        // the phone recorded this call (plan-06 task 2) - useUploadPendingRecordings asks its upload link, and the
        // recording keeps the script name typed on the card right now
        const hasRecording = row.hasRecording === true
        if (!hasRecording) return
        pushPendingRecordingIds([callLogId])
        setRecordingScriptName(callLogId)
      },
      // the phone's newest rows, the answer to GET_CALL_LOG at the socket's open (plan-05 task 9) - the calls made while
      // no tab was open land in "Recent Calls" this way, and so do the recordings no tab took (plan-06 3.2)
      "gsm:call-log": pkt => {
        if (typeof pkt.error === "string") {
          setError(`${pkt.error} - allow it in Android settings`)
          return
        }
        if (!Array.isArray(pkt.rows)) return
        insertCallLogsFn(pkt.rows.map(toCallLog))
        if (Array.isArray(pkt.pendingRecordingIds))
          useRecordings.getState().pushPendingRecordingIds(pkt.pendingRecordingIds.map(String))
      },
      // the phone PUT <callLogId>.m4a into the user's bucket and deleted its own copy (plan-06 task 3)
      "gsm:recording-uploaded": pkt => {
        const callLogId = String(pkt.callLogId)
        const { uploadFailCounts, removePendingRecordingId, setUploadFailCount, pushRecording } = useRecordings.getState()
        removePendingRecordingId(callLogId)
        if (uploadFailCounts[callLogId]) setUploadFailCount(callLogId, 0)
        // the row's "uploading" becomes ▶ (plan-06 task 4) - the size comes with the next bucket select
        pushRecording({ callLogId, createdAt: Date.now(), sizeBytes: 0 })
      },
      // the PUT failed (the bucket is full, no internet, no answer in time) - the file stays on the phone, retryUploadFn
      // sends it again. An expired link gets a new one at once
      "gsm:recording-failed": async pkt => {
        const callLogId = String(pkt.callLogId)
        const reason = typeof pkt.reason === "string" ? pkt.reason : ""
        // the link lives 2 h - the phone uploads 1 file at a time, each waits up to 30 min for a free line, so a link
        // made at the start of a dial session can expire in that line: a new link goes to the phone, no toast
        const isLinkExpired = EXPIRED_UPLOAD_LINK_REGEX.test(reason)
        const failReason = isLinkExpired ? await uploadRecordingFn(callLogId, sendCommand) : reason
        if (typeof failReason === "string") retryUploadFn(callLogId, failReason)
      },
      // the answer - Telecom STATE_ACTIVE on the phone, with the dialId of the call that got answered
      "gsm:call-connected": pkt => setCallConnected(typeof pkt.dialId === "string" ? pkt.dialId : null),
      "gsm:call-ended": pkt => {
        // The frame names its call (dialId) when the phone and the VPS know it: the end of the call before, 1-2 s late,
        // has another id than the dial on the card and ends nothing - ending the UI there left the new dial ringing on
        // the phone with no card. The end of this card's own dial counts at once, a dial that fails in its 1st second too
        const frameDialId = typeof pkt.dialId === "string" ? pkt.dialId : null
        if (frameDialId !== null && currentDialIdRef.current !== null && frameDialId !== currentDialIdRef.current) {
          console.info("[gsm/ws] call-ended of another call - skipped", { frameDialId, currentDialId: currentDialIdRef.current })
          return
        }
        // a frame with no dialId (an AndroidGSM / VPS build that sends none, a call made on the phone itself):
        // before this dial's first audio it is the call before's end. 10 s with no audio = the dial never started,
        // its end counts. callStartedAt = the dial (useAutoUpdateCallTimers) - null for the moment before its effect
        const { callStartedAt } = useCallingSetupStore.getState()
        const isWithinDialWait = callStartedAt === null || Date.now() - callStartedAt < DIAL_FIRST_AUDIO_WAIT_MS
        if (frameDialId === null && isDialAudioPendingRef.current && isWithinDialWait) {
          console.info("[gsm/ws] call-ended before this dial's first audio - the call before's end, skipped")
          return
        }
        if (frameDialId !== null) currentDialIdRef.current = null
        console.info("[gsm/ws] call-ended (hangup/reject) - audio stopped", { deviceToken })
        // only the ring this tab answered (its number is in the display) goes - a waiting call still rings after the
        // active call's end, gsm:incoming-call-ended hides it
        const { incomingNumber, phoneNumber } = useCallingSetupStore.getState()
        if (incomingNumber === phoneNumber) setIncomingNumber(null)
        // every frame, the late ones too - the frame names no call, so auto dial waits until they stop
        const endedAt = Date.now()
        queueMicrotask(() => useCallingSetupStore.getState().setCallEndedAt(endedAt))
        triggerCallEndedRef.current()
        // the row of this call in "Recent Calls" never hangs on 1 frame: no gsm:call-log-row within the wait = the
        // phone's newest rows again (gsm:call-log, the same id = one row)
        if (callLogRowTimeoutRef.current) clearTimeout(callLogRowTimeoutRef.current)
        callLogRowTimeoutRef.current = setTimeout(() => {
          callLogRowTimeoutRef.current = null
          console.warn("[gsm/ws] no gsm:call-log-row after the call's end - GET_CALL_LOG")
          sendCommand("GET_CALL_LOG", { limit: CALL_LOG_ROWS_AFTER_END })
        }, CALL_LOG_ROW_WAIT_MS)
      },
      "gsm:test-audio-started": () => {
        isTestAudioActiveRef.current = true
        isHungUpRef.current = false
        const context = audioContextRef.current
        if (context?.state === "suspended") context.resume().catch(error => console.error("[gsm/test] resume failed", error))
        ensurePlayoutLoop()
        startMicWhenWsOpen("test")
      },
      "gsm:test-audio-stopped": () => {
        isTestAudioActiveRef.current = false
        if (!shouldStreamMic()) stopMicCaptureRef.current()
        const { isConnected } = useCallingSetupStore.getState()
        if (!isConnected) {
          stopPlayoutLoop()
          resetInboundAudioState()
        }
      },
      // the phone's MUSIC_DROPS (pauses on the headphones) -> MusicPanel's "Experiencing interruptions? [reboot phone]"
      "gsm:music-drops": () => useMusicStore.getState().setHasMusicDrops(true),
      // the phone stopped the song on its own (slow_internet / error / service_restart) -> MusicPanel's
      // useSubscribeToMusicStopped pauses the iframe and shows the toast (plan-05 task 11)
      // slow_internet holds the phone's own speed (plan-03 task 12) - set before the reason, the toast reads it there
      "gsm:music-stopped": pkt => {
        // the phone's player held a call recording, not a song (plan-06 task 14: an opened recording plays on the
        // phone too) - "music stopped" with no music on read as a false alarm. The recording plays on here on the
        // laptop; the toast names what stopped
        const { isRecordingPlaying } = useRecordings.getState()
        if (isRecordingPlaying) {
          const toast = useToast.getState()
          toast.show(
            "info",
            "The phone stopped playing this recording",
            "It plays on from this laptop - close it and press ▶ again to hear it in the headset paired to the phone",
          )
          return
        }
        const { setPhoneSpeed, setStoppedWhy, setStoppedReason } = useMusicStore.getState()
        setPhoneSpeed({
          downloadMbps: typeof pkt.downloadMbps === "number" ? pkt.downloadMbps : null,
          uploadMbps: typeof pkt.uploadMbps === "number" ? pkt.uploadMbps : null,
        })
        setStoppedWhy(typeof pkt.why === "string" ? pkt.why : null)
        setStoppedReason(typeof pkt.reason === "string" ? pkt.reason : "unknown")
      },
      // the phone's STOP reply -> /dbr's useSubscribeToGsmOptOut runs the opt-out route (plan-05 task 11)
      "gsm:sms-opt-out": pkt => {
        if (typeof pkt.smsToNumber !== "string") return
        useCallingSetupStore.getState().setSmsOptOut({
          smsToNumber: pkt.smsToNumber,
          replyText: typeof pkt.replyText === "string" ? pkt.replyText : "",
          at: Date.now(),
        })
      },
    }

    // the bearer is the userId (his pick 06.11.2026) - the phone connects with the same one after the QR scan
    const bearerToken = useAccountsStore.getState().userId
    const wsBase = process.env.NEXT_PUBLIC_WS_URL
    if (!bearerToken || !wsBase) {
      setError("Calling is not set up on this account. Calls not available - please contact support")
      console.error("[gsm/ws] missing userId or NEXT_PUBLIC_WS_URL")
      return
    }

    const connect = () => {
      if (isUnmounted) return
      if (wsReconnectTimerRef.current) clearTimeout(wsReconnectTimerRef.current)

      console.info("[gsm/ws] connecting", { wsBase, deviceToken })
      const ws = new WebSocket(`${wsBase}/ws/audio?token=${encodeURIComponent(bearerToken)}`)
      wsRef.current = ws

      ws.onopen = () => {
        resetInboundAudioState()
        setError("")
        if (audioContextRef.current?.state === "suspended") audioContextRef.current.resume().catch(() => {})

        if (!deviceToken) {
          console.error("[gsm/ws] no deviceToken on open")
          return
        }

        ws.send(JSON.stringify({ role: "browser", deviceToken, dir: "toBrowser" }))
        // a reconnect in the middle of a call - this tab pressed Call / Answer, the call's audio is still its own
        if (isCallActiveRef.current) claimAudio()
        ensurePlayoutLoop()

        // the phone's newest call log rows at every open, a reconnect too (plan-05 task 9): a CALL_REPORT sent while
        // this socket was down never arrives, the gsm:call-log frame inserts the rows it missed (the same id = one row)
        sendCommand("GET_CALL_LOG", { limit: CALL_LOG_ROWS_ON_OPEN })

        // 1. Re-fetch test state from Android via status endpoint after reconnect
        fetch("/api/gsm/status", { cache: "no-store", headers: getGsmRequestHeaders() ?? {} })
          .then(response => response.json())
          .then(data => {
            if (data?.isAuthorized && shouldStreamMic()) {
              startMicCaptureRef.current().catch(error => console.error("[gsm/ws] mic start failed", error))
            }
          })
          .catch(() => {})
      }

      ws.onerror = event => {
        // the call runs over the SIM and stays on the phone - onclose opens this socket again in 1.5 s, and the audio
        // the VPS held in the meantime comes with it
        setError("Connection to the phone lost. The call stays on the phone, reconnecting - reload the page if this stays")
        console.error("[gsm/ws] error", event)
      }

      ws.onclose = event => {
        // Don't set isReady=false here — device may still be connected,
        // the status poll (every 2s) is the authoritative source for readiness
        console.warn("[gsm/ws] closed", { code: event.code, reason: event.reason })

        if (!isUnmounted) {
          wsReconnectTimerRef.current = setTimeout(() => connect(), 1500)
        }
      }

      ws.onmessage = ev => {
        try {
          const pkt = JSON.parse(ev.data)
          if (pkt.deviceToken !== deviceToken) return

          // an event frame (the phone's own events, forwarded by the VPS) - a frame of another type is a newer
          // server's, nothing to do with it yet
          if (typeof pkt.type === "string") {
            console.info("[gsm/ws] frame", pkt.type)
            frameHandlers[pkt.type]?.(pkt)
            return
          }

          if (pkt.dir !== "toBrowser") return
          if (!pkt.audio) return
          if (isHungUpRef.current) return
          // the phone streams this dial's ringback - the dial is live, its own end counts from here
          isDialAudioPendingRef.current = false

          if (audioContextRef.current?.state === "suspended") audioContextRef.current.resume().catch(() => {})

          // Auto-start mic in TEST mode - a GSM call takes no mic from this page (shouldStreamMic)
          if (!mediaStreamRef.current && isTestAudioActiveRef.current) {
            startMicCaptureRef.current().catch(error => setError(String(error)))
          }

          countDialRxChunk(dialRxStatsRef.current)
          enqueueBase64Audio(pkt.audio)
          ensurePlayoutLoop()
          // straight away, not at the next 20 ms timer - a browser slows the timers of a tab he is not looking at
          drainAndSchedule()
        } catch (error) {
          console.error("[gsm/ws] onmessage parse error", error)
        }
      }
    }

    connect()

    return () => {
      isUnmounted = true
      if (wsReconnectTimerRef.current) clearTimeout(wsReconnectTimerRef.current)
      wsReconnectTimerRef.current = null
      if (callLogRowTimeoutRef.current) clearTimeout(callLogRowTimeoutRef.current)
      callLogRowTimeoutRef.current = null
      wsRef.current?.close()
      wsRef.current = null
      stopMicCaptureRef.current()
      stopPlayoutLoop()
      resetInboundAudioState()
      setIsReady(false)
    }
  }, [callingSetup, deviceToken])

  /**
   * 5. AUDIO PLAYBACK - Jitter buffer processing
   * Dequeues audio in order and plays via AudioContext with gain control
   */
  useEffect(() => {
    if (!isConnected) return
    // Force-restart playout loop on each call connect — stale isPlayoutRunningRef from
    // a previous TEST or call session would otherwise prevent it from starting.
    stopPlayoutLoop()
    resetInboundAudioState()
    ensurePlayoutLoop()
  }, [isConnected])

  // 5b. OUTPUT VOL + RINGING QUIETER WHILE MUSIC PLAYS, 5c. MIC VOL - declared below, after sendCommand exists

  /**
   * 6. MICROPHONE CAPTURE - Outbound audio encoding
   * Captures mic input, converts to PCM16, sends via WebSocket
   */
  const startMicCapture = async () => {
    if (!audioContextRef.current || !deviceToken || isCleaningUpRef.current) return
    if (mediaStreamRef.current && processorRef.current) return
    if (wsRef.current?.readyState !== WebSocket.OPEN) {
      console.warn("[gsm/mic] WS not open, skipping")
      return
    }

    try {
      // Defensive tear-down — protects against a race where two callers (status poll +
      // ws.onmessage + useEffect) all enter startMicCapture concurrently and leak processors.
      stopMicCapture()
      const getUserMediaResp = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: false },
      })
      // After the await, the test may have ended — bail out instead of leaking the getUserMediaResp.
      if (isCleaningUpRef.current || !shouldStreamMic()) {
        getUserMediaResp.getTracks().forEach(track => track.stop())
        return
      }
      mediaStreamRef.current = getUserMediaResp
      const source = audioContextRef.current.createMediaStreamSource(getUserMediaResp)
      // 512 samples = ~32ms chunks at 16kHz → 256 samples at 8kHz after downsample.
      // 4096 was 256ms bursts causing audible cut-off gaps at the remote GSM end.
      const processor = audioContextRef.current.createScriptProcessor(512, 1, 1)
      processorRef.current = processor

      processor.onaudioprocess = e => {
        if (isMuted || isCleaningUpRef.current) return
        if (wsRef.current?.readyState !== WebSocket.OPEN) return
        // Hard gate: only getUserMediaResp while a test is on. Without this,
        // `processor` survives `stopMicCapture()` if disconnect raced with an in-flight
        // `getUserMedia` resolution, and would otherwise keep shipping mic to a disconnected Android peer.
        if (!shouldStreamMic()) return
        try {
          const inF32 = e.inputBuffer.getChannelData(0)
          // GSM uplink is 8kHz narrowband — downsample to 8k so Android plays it natively
          // without the network resampling 16k→8k poorly.
          const downsampled = downsampleTo(inF32, e.inputBuffer.sampleRate, 8000)
          const audio = cleanAndEncodePcm16(downsampled)
          const pkt: AudioPacket = {
            role: "browser",
            deviceToken,
            dir: "toAndroid",
            codec: "pcm16",
            seq: seqTxRef.current++,
            ts: performance.now(),
            sampleRate: 8000,
            audio,
          }
          wsRef.current.send(JSON.stringify(pkt))
          if (pkt.seq % 100 === 0) console.log("[gsm/mic] sent seq", pkt.seq)
        } catch (error) {
          console.error("[gsm/mic] capture error", error)
        }
      }

      source.connect(processor)
      processor.connect(audioContextRef.current.destination)
      console.info("[gsm] microphone capture started")
    } catch (error) {
      console.error("[gsm] mic error", error)
      setError(`Microphone error: ${error instanceof Error ? error.message : String(error)}`)
    }
  }

  const stopMicCapture = () => {
    mediaStreamRef.current?.getTracks().forEach(track => track.stop())
    mediaStreamRef.current = null
    processorRef.current?.disconnect()
    processorRef.current = null
  }

  // the phone's mute ends with its call - the next call's [Mute] starts off, like the phone's own mic
  const setMicUnmuted = () => {
    const { isMuted, setIsMuted } = useCallingSetupStore.getState()
    if (isMuted) setIsMuted(false)
  }

  // the call that just ended as a "Recent Calls" row, at once - the phone's own call log row takes its place 1-5 s later
  // (useCallLogsStore.insertCallLogs). Only this tab's own call, only its 1st end
  const pushEndedCallRow = () => {
    const { phoneNumber, callStartedAt, isConnected } = useCallingSetupStore.getState()
    if (!isCallActiveRef.current || callStartedAt === null) return
    const answeredAt = isConnected ? dialRxStatsRef.current?.startedAt : undefined
    const endedCallRow: TCallLog = {
      id: `dial-${callStartedAt}`,
      number: phoneNumber,
      type: isIncomingCallRef.current ? "incoming" : "outgoing",
      startedAt: callStartedAt,
      talkSec: answeredAt ? Math.round((Date.now() - answeredAt) / 1000) : 0,
    }
    queueMicrotask(() => useCallLogsStore.getState().pushEndedCallRow(endedCallRow))
  }

  const triggerCallEnded = () => {
    pushEndedCallRow()
    // One end cue per call. The server fires gsm:call-ended more than once per hang-up (its own push from
    // /api/commands, the phone's CALL_ENDED, the audio peer drop), and a website hang-up already played the cue
    // on the click (handleHungUp) with hungUp() clearing the flag - so only the first end of a still-active call
    // plays it; the state resets below stay idempotent.
    if (isCallActiveRef.current) endSoundRef.current?.play().catch(() => {})
    isCallActiveRef.current = false
    // the 1st end of an answered dial sends the 💻 line - the later ends find dialRxStatsRef empty. No chunks = the
    // headset paired to the phone played the call, this laptop got no audio to count
    const dialRxStats = dialRxStatsRef.current
    dialRxStatsRef.current = null
    if (dialRxStats && dialRxStats.chunks > 0 && wsRef.current?.readyState === WebSocket.OPEN) {
      const line = getDialRxLine(dialRxStats)
      wsRef.current.send(JSON.stringify({ type: "dial-quality", deviceToken: deviceTokenRef.current, line }))
    }
    // the socket can deliver call-ended while TradingStyleDialer is rendering the click.
    // A store write in that window is the "setState while rendering" warning.
    queueMicrotask(() => {
      setIsConnected(false)
      setIsCalling(false)
      setMicUnmuted()
    })
    // the 2nd and 3rd call-ended of the same hang-up move the cleanup, never stack a 2nd one
    if (endCleanupTimeoutRef.current) clearTimeout(endCleanupTimeoutRef.current)
    endCleanupTimeoutRef.current = setTimeout(runEndCleanup, 6000)
  }

  const runEndCleanup = () => {
    endCleanupTimeoutRef.current = null
    stopMicCapture()
    stopPlayoutLoop()
    rxQueueRef.current.clear()
    nextRxSeqRef.current = 0
    rxEnqueueSeqRef.current = 0
  }

  // a dial or an answer within 6 s of the last end - the old call's cleanup runs now, not in the middle of this call
  const flushEndCleanup = () => {
    if (!endCleanupTimeoutRef.current) return
    clearTimeout(endCleanupTimeoutRef.current)
    runEndCleanup()
  }

  // keep the refs pointing at this render's versions of these functions so earlier-declared
  // callbacks can call the fresh version without needing these functions in their own dep arrays -
  // same shape/reason as deviceTokenRef above: effect 4 (the socket) re-runs on deviceToken only,
  // adding these to its deps would reconnect the WebSocket every render
  // eslint-disable-next-line local-rules/no-ref-mirror-effect -- see comment above
  useEffect(() => {
    startMicCaptureRef.current = startMicCapture
    stopMicCaptureRef.current = stopMicCapture
    triggerCallEndedRef.current = triggerCallEnded
    flushEndCleanupRef.current = flushEndCleanup
  })

  const stopTestAudio = () => {
    isTestAudioActiveRef.current = false
    stopMicCapture()
  }

  /**
   * 7. (no mic start at the answer: a GSM call takes no mic from this page, the phone's own mic / the headset's mic is
   * the uplink; TEST mode starts the mic from its own frame, gsm:test-audio-started)
   */

  /**
   * 8. CALL MANAGEMENT - Initiate or end calls
   */
  const call = async () => {
    // handleCall keeps the first gsmCall. deviceToken and phoneNumber from that render are empty.
    // Read the live values here so typing 3771 after the phone pairs still places the call.
    const token = deviceTokenRef.current
    const number = useCallingSetupStore.getState().phoneNumber
    if (!token || !number.trim()) return
    console.info("[gsm/call] initiating call", { deviceToken: token, phoneNumber: number })
    flushEndCleanup()
    // this tab's own id of the dial - the phone sends it back on gsm:call-connected / gsm:call-ended
    const dialId = crypto.randomUUID()

    try {
      isCallActiveRef.current = true
      isIncomingCallRef.current = false
      isHungUpRef.current = false
      isAnswerAfterHangUpRef.current = false
      isDialAudioPendingRef.current = true
      currentDialIdRef.current = dialId
      setIsCalling(true)
      // ⚠️ Read from store (single source of truth) — selectedSimRef is only updated by selectSim()
      // which is never called from the UI. The UI calls useGSMStore's setSelectedSim directly.
      const sim = useGSMStore.getState().selectedSim
      const response = await fetch("/api/gsm/call-started", {
        method: "POST",
        headers: { "Content-Type": "application/json", ...(getGsmRequestHeaders() ?? {}) },
        body: JSON.stringify({
          phoneNumber: number,
          deviceToken: token,
          dialId,
          ...(sim ? { simAccountId: sim.id, simComponentName: sim.componentName } : {}),
        } satisfies API.GSMCallStartedRequest),
      })

      if (!response.ok) {
        const errorText = await response.text()
        console.error("[gsm/call] failed", { status: response.status, errorText })
        // the catch below takes the card back
        throw new Error(errorText)
      }

      claimAudio()
      // Note: Do NOT set isConnected=true here!
      // Wait for the gsm:call-connected frame on the socket instead
      console.info("[gsm/call] call initiated, waiting for answer...")
    } catch (error) {
      console.error("[gsm/call] error", error)
      // a newer dial's id stays - only this dial's own is dropped
      if (currentDialIdRef.current === dialId) currentDialIdRef.current = null
      isCallActiveRef.current = false
      isDialAudioPendingRef.current = false
      setIsCalling(false)
      throw error
    }
  }

  // [Answer] on the card (plan-05 task 7): the phone answers as a browser-driven call, the audio comes here.
  // [Answer] on a waiting call (task 19, his "I'd hung up and answer another call"): the active call hangs up, the
  // phone answers the waiting one once the active one is gone, the card shows "Incoming" until gsm:call-connected
  const answerCall = () => {
    const token = deviceTokenRef.current
    const { incomingNumber, isCalling, isConnected } = useCallingSetupStore.getState()
    // a 2nd click while the phone still ends the active call - its answer is on the way already
    if (!token || incomingNumber === null || isAnswerAfterHangUpRef.current) return
    console.info("[gsm/call] answering", { deviceToken: token, incomingNumber, isCallOn: isCalling || isConnected })
    // this tab's own id of the answered call - the phone sends it back on gsm:call-connected / gsm:call-ended
    const dialId = crypto.randomUUID()
    if (isCalling || isConnected) {
      hungUp()
      isAnswerAfterHangUpRef.current = true
      isIncomingCallRef.current = true
      // after hungUp, which drops the id of the call it ended
      currentDialIdRef.current = dialId
      claimAudio()
      sendCommand("ANSWER_CALL", { dialId })
      return
    }
    isAnswerAfterHangUpRef.current = false
    flushEndCleanup()
    isCallActiveRef.current = true
    isIncomingCallRef.current = true
    isHungUpRef.current = false
    currentDialIdRef.current = dialId
    setPhoneNumber(incomingNumber)
    setIsCalling(true)
    claimAudio()
    sendCommand("ANSWER_CALL", { dialId })
  }

  // [Ignore] on the card - the ringing call, alone or waiting next to an active one: the card hides and the phone stops
  // ringing, the caller keeps hearing it ring until she gives up - never the "busy" a reject gives her
  const ignoreCall = () => {
    const { incomingNumber } = useCallingSetupStore.getState()
    if (incomingNumber === null) return
    console.info("[gsm/call] ignoring")
    setIncomingNumber(null)
    sendCommand("IGNORE_CALL")
  }

  const hungUp = async () => {
    const token = deviceTokenRef.current
    if (!token) return
    console.info("[gsm/call] hangup requested", { deviceToken: token })
    pushEndedCallRow()

    // Immediate local cleanup. Store sets wait until after the current render —
    // the Hang Up click re-renders TradingStyleDialer, and a sync setIsConnected there warns.
    isCleaningUpRef.current = true
    isCallActiveRef.current = false
    isHungUpRef.current = true
    isDialAudioPendingRef.current = false
    // the dial this hang-up ends - its own gsm:call-ended frames still match nothing after it, a next dial has its own id
    const dialId = currentDialIdRef.current
    currentDialIdRef.current = null
    queueMicrotask(() => {
      setIsConnected(false)
      setIsCalling(false)
      setMicUnmuted()
    })
    stopMicCapture()
    stopPlayoutLoop()
    stopScheduledAudio()
    resetInboundAudioState()

    try {
      const response = await fetch("/api/gsm/call-ended", {
        method: "POST",
        headers: { "Content-Type": "application/json", ...(getGsmRequestHeaders() ?? {}) },
        body: JSON.stringify({ deviceToken: token, dialId } satisfies API.GSMCallEndedRequest),
      })

      if (!response.ok) {
        const errorText = await response.text()
        console.error("[gsm/call] hangup failed", { status: response.status, errorText })
      }
    } catch (error) {
      console.error("[gsm/call] hangup network error", error)
    } finally {
      isCleaningUpRef.current = false
    }
  }

  /**
   * 9. DTMF TONE SENDING
   */
  const sendDTMF = async (digit: string) => {
    const token = deviceTokenRef.current
    if (!token) return
    console.info("[gsm/dtmf] sending", { digit, deviceToken: token })

    try {
      await fetch("/api/gsm/send-dtmf", {
        method: "POST",
        headers: { "Content-Type": "application/json", ...(getGsmRequestHeaders() ?? {}) },
        body: JSON.stringify({ digit, deviceToken: token }),
      })

      if (dtmfTimeoutRef.current) clearTimeout(dtmfTimeoutRef.current)
      setDTMFTone(digit)
    } catch (error) {
      console.error("[gsm/dtmf] error", error)
    }
  }

  // Test audio mode is controlled by the website's START_TEST / STOP_TEST commands; the phone answers with frames
  useEffect(() => {
    return () => {
      stopMicCapture()
    }
  }, [])

  const selectSim = (sim: SimAccount) => (selectedSimRef.current = sim)

  /**
   * 5b. OUTPUT VOL + RINGING QUIETER WHILE MUSIC PLAYS - how loud he hears the lead (plan-09 task 6, plan-03).
   * The gain = useGSMStore.outputVol ("Output vol" in the gear menu); while it rings with music on in this tab, its
   * "ringing while music plays" share. 2 places: playbackGainRef (the call played on this laptop, Output vol x the
   * share) and SET_GAIN { playbackGain, ringingGain } to the phone - Output vol as the headset's level
   * (CallController.setHeadsetCallVolume) and the share apart: the headset's 1 level holds the song too, so the phone
   * lowers only the dial's own sound by it (CallController.applyRingingQuieter). It follows the slider, the music and
   * the call state; the phone gets a changed pair only, GAIN_SEND_WAIT_MS after the last move. Placed here, under
   * sendCommand, so the effect never reads it before its declaration.
   */
  useEffect(() => {
    const applyPlaybackGain = () => {
      const { nowPlaying, ringingWhileMusicPercent, driverTabId } = useMusicStore.getState()
      const isMusicPlayingHere = nowPlaying?.isPlaying === true && driverTabId === MUSIC_TAB_ID
      const isRingingWithMusic = isCalling && !isConnected && isMusicPlayingHere
      const { outputVol } = useGSMStore.getState()
      const ringingGain = isRingingWithMusic ? ringingWhileMusicPercent / 100 : 1
      playbackGainRef.current = outputVol * ringingGain
      phoneGainsRef.current = { playbackGain: outputVol, ringingGain }
      if (gainSendTimeoutRef.current) clearTimeout(gainSendTimeoutRef.current)
      gainSendTimeoutRef.current = setTimeout(() => {
        gainSendTimeoutRef.current = null
        const phoneGains = phoneGainsRef.current
        const sentPhoneGains = sentPhoneGainsRef.current
        const isSent =
          sentPhoneGains?.playbackGain === phoneGains.playbackGain && sentPhoneGains.ringingGain === phoneGains.ringingGain
        if (!deviceTokenRef.current || isSent) return
        sentPhoneGainsRef.current = phoneGains
        sendCommand("SET_GAIN", phoneGains)
      }, GAIN_SEND_WAIT_MS)
    }
    applyPlaybackGain()
    const unsubscribeOutputVol = useGSMStore.subscribe((state, prevState) => {
      if (state.outputVol !== prevState.outputVol) applyPlaybackGain()
    })
    const unsubscribeMusic = useMusicStore.subscribe(
      state => [state.nowPlaying?.isPlaying === true, state.driverTabId, state.ringingWhileMusicPercent] as const,
      applyPlaybackGain,
      { equalityFn: (a, b) => a[0] === b[0] && a[1] === b[1] && a[2] === b[2] },
    )
    return () => {
      unsubscribeOutputVol()
      unsubscribeMusic()
    }
  }, [isCalling, isConnected, deviceToken])

  /**
   * 5c. MIC VOL - how loud the lead hears him (plan-09 task 6). useGSMStore.micVol goes to the phone as
   * SET_GAIN { micGain } once the phone is found and GAIN_SEND_WAIT_MS after every move of the slider; the phone sets
   * it on the mic the call uses (AndroidGSM CallController.applyMicGain).
   */
  useEffect(() => {
    if (!deviceToken) return
    sendCommand("SET_GAIN", { micGain: useGSMStore.getState().micVol })
    let micSendTimeout: NodeJS.Timeout | null = null
    const unsubscribeMicVol = useGSMStore.subscribe((state, prevState) => {
      if (state.micVol === prevState.micVol) return
      if (micSendTimeout) clearTimeout(micSendTimeout)
      micSendTimeout = setTimeout(() => sendCommand("SET_GAIN", { micGain: useGSMStore.getState().micVol }), GAIN_SEND_WAIT_MS)
    })
    return () => {
      unsubscribeMicVol()
      if (micSendTimeout) clearTimeout(micSendTimeout)
    }
  }, [deviceToken])

  const startService = () => {
    sendCommand("START_SERVICE")
    useCallingSetupStore.getState().setIsServiceActive(true)
  }
  const stopService = () => {
    sendCommand("STOP_SERVICE")
    useCallingSetupStore.getState().setIsServiceActive(false)
  }

  const selectLogs = async (): Promise<string[]> => {
    try {
      const response = await fetch("/api/gsm/logs", { cache: "no-store", headers: getGsmRequestHeaders() ?? {} })
      if (!response.ok) return []
      const data: API.GSMLogsResponse = await response.json()
      // the VPS's UTC stamps in this laptop's own time - "17:27" in the box = 17:27 on his clock
      return (data.logs ?? []).map(line => toLocalTimeLogLine(String(line)))
    } catch {
      return []
    }
  }

  return {
    call,
    answerCall,
    ignoreCall,
    hungUp,
    sendDTMF,
    stopTestAudio,
    selectLogs,
    startService,
    stopService,
    isTestAudioActiveRef,
    isServiceActiveRef,
    isTestActiveRef,
    simsRef,
    selectedSimRef,
    selectSim,
    sendCommand,
  }
}
