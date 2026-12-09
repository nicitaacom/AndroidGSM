package com.nicitaacom.androidgsm

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.core.content.edit
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * plan-06 task 2 - every answered call is recorded on the phone while "record every call" is on (SET_RECORDING from
 * the website's gear menu). The way task 1 proved on hardware (07.11.2026, headset paired over Bluetooth): the tinycap
 * stream the browser gets (her voice) + VOC_REC_UL on top of it (his voice), teed into a .pcm from the answer to the
 * hang-up, then encoded to AAC (16 kHz mono 32 kbps). reportCall renames it <callLogId>.m4a once the phone's own call
 * log row is known.
 * "record only my voice" (plan-06 task 18) takes a capture of its own instead: MultiMedia9 with VOC_REC_UL alone, her
 * voice never reaches the file.
 * 1 recording = 1 pair of files of its own (Take): the next answered dial never touches the one before it.
 */
class CallRecorder(
    private val context: Context,
    private val audioWsHandlerRef: AudioWsHandlerRef,
    private val log: GsmLogger,
    // a call is on right now - an upload waits for the line to be free
    private val isCallOn: () -> Boolean
) {
    // one recorded call from its answer until its file got its call log id. addedAtMs = when Telecom added the call, the
    // call log row's own start. error = why it has no file
    class Take(val addedAtMs: Long, val pcm: File, val m4a: File) {
        @Volatile var error: String? = null
        @Volatile var encodeThread: Thread? = null
        // "record only my voice": the file holds his voice alone, so its level is what the lead heard of him
        @Volatile var isOwnVoice = false
    }

    private val dir: File
        get() = File(context.filesDir, "recordings").also { it.mkdirs() }

    // the newest uploaded recordings stay on the phone, so a play in the headphones needs no download (plan-09 task 37)
    private val playedDir: File
        get() = File(dir, "played").also { it.mkdirs() }

    private enum class Capture { BOTH_VOICES, OWN_VOICE }

    @Volatile private var activeTake: Take? = null
    // what is open right now - closeCapture closes exactly that
    @Volatile private var openCapture: Capture? = null
    @Volatile private var pcmOut: FileOutputStream? = null
    @Volatile private var ownVoiceProcess: Process? = null
    // hung up, not renamed yet - reportCall takes the one of its row
    private val endedTakes = mutableListOf<Take>()
    private val uploadExecutor = Executors.newSingleThreadExecutor()

    init {
        // the service restarted: an encoded file waits for its row again, raw audio without an end gets encoded, anything
        // older than PENDING_MAX_AGE_MS goes
        dir.listFiles { file -> file.name.startsWith(PENDING_PREFIX) }?.forEach { file ->
            val addedAtMs = file.nameWithoutExtension.removePrefix(PENDING_PREFIX).toLongOrNull()
            val isOld = System.currentTimeMillis() - file.lastModified() > PENDING_MAX_AGE_MS
            if (addedAtMs == null || isOld) file.delete()
            else if (file.extension == "pcm") synchronized(endedTakes) { endedTakes.add(toTake(addedAtMs).also { encode(it) }) }
            else if (!toTake(addedAtMs).pcm.exists()) synchronized(endedTakes) { endedTakes.add(toTake(addedAtMs)) }
        }
        // the 1 shared file of the builds before 25.11.2026
        listOf("pending.pcm", "pending.m4a").forEach { File(dir, it).delete() }
    }

    private fun toTake(addedAtMs: Long) =
        Take(addedAtMs, File(dir, "$PENDING_PREFIX$addedAtMs.pcm"), File(dir, "$PENDING_PREFIX$addedAtMs.m4a"))

    // the answer (STATE_ACTIVE) - the switches are read here only, a change mid-call keeps this call as it started
    fun start(addedAtMs: Long) {
        val isOwnVoiceOnly = selectIsRecordOnlyMyVoice(context)
        if (!isOwnVoiceOnly && !selectIsRecordEveryCall(context)) return
        if (activeTake != null) return
        val take = toTake(addedAtMs)
        activeTake = take
        try {
            if (isOwnVoiceOnly) startOwnVoice(take) else startBothVoices(take)
        } catch (error: Exception) {
            closeCapture()
            take.error = "recording start failed: ${error.message}"
        }
        take.error?.let { log("🎙 $it") }
    }

    private fun startBothVoices(take: Take) {
        val handler = audioWsHandlerRef.handler
        if (handler == null) {
            take.error = "recording skipped: tinycap is not running for this call"
            return
        }
        openCapture = Capture.BOTH_VOICES
        val isUplinkOn = RootUtils.enableIncallUplinkCapture()
        val out = FileOutputStream(take.pcm)
        pcmOut = out
        handler.teeSink = out
        log("🎙 recording started (VOC_REC_UL ${if (isUplinkOn) "on" else "FAILED - her voice only"})")
    }

    // his voice alone: a tinycap of its own on MultiMedia9, its mixer holds VOC_REC_UL and nothing else. The loudspeaker
    // plays her voice into his mic - no recording then
    private fun startOwnVoice(take: Take) {
        if (GsmInCallService.isSpeakerOn) {
            take.error = "recording skipped: the phone's loudspeaker is on, the other voice would be in it"
            return
        }
        openCapture = Capture.OWN_VOICE
        if (!RootUtils.enableOwnVoiceCapture()) {
            closeCapture()
            take.error = "recording skipped: the phone gave no capture of your voice alone"
            return
        }
        val out = FileOutputStream(take.pcm)
        pcmOut = out
        val process = Runtime.getRuntime().exec(arrayOf(
            "su", "-c", "/system/bin/tinycap /proc/self/fd/1 -D 0 -d ${RootUtils.OWN_VOICE_DEVICE} -c 1 -r $SAMPLE_RATE -b 16"
        ))
        ownVoiceProcess = process
        take.isOwnVoice = true
        Thread {
            runCatching {
                val input = process.inputStream
                // tinycap writes a WAV header before the PCM
                var headerLeft = WAV_HEADER_BYTES
                while (headerLeft > 0) {
                    val skipped = input.read(ByteArray(headerLeft))
                    if (skipped < 0) break
                    headerLeft -= skipped
                }
                input.copyTo(out, READ_BYTES)
            }
        }.start()
        log("🎙 recording started (your voice only, MultiMedia9)")
    }

    // the route went to the loudspeaker mid-call - what is recorded up to now stays, nothing after it
    fun onSpeakerRoute() {
        if (openCapture != Capture.OWN_VOICE) return
        closeCapture()
        log("🎙 recording stopped: the phone's loudspeaker is on, the other voice would be in it")
    }

    @Synchronized
    private fun closeCapture() {
        val capture = openCapture ?: return
        openCapture = null
        audioWsHandlerRef.handler?.teeSink = null
        ownVoiceProcess?.destroy()
        ownVoiceProcess = null
        if (capture == Capture.OWN_VOICE) RootUtils.disableOwnVoiceCapture() else RootUtils.disableIncallUplinkCapture()
        val out = pcmOut
        pcmOut = null
        runCatching { out?.close() }
    }

    // the hang-up: the capture closes first, the AAC encode runs on its own thread
    fun stop() {
        val take = activeTake ?: return
        activeTake = null
        closeCapture()
        if (take.error == null) encode(take)
        synchronized(endedTakes) {
            // one whose row never came - its file goes with the next start of the service (init)
            endedTakes.removeAll { System.currentTimeMillis() - it.addedAtMs > PENDING_MAX_AGE_MS }
            endedTakes.add(take)
        }
    }

    private fun encode(take: Take) {
        take.encodeThread = Thread {
            try {
                // a capture that brought nothing must never become a file of 0 seconds
                if (take.pcm.length() < MIN_PCM_BYTES) error("the capture brought no sound")
                val voiceLevel = if (take.isOwnVoice) VoiceLevel(SAMPLE_RATE) else null
                encodeToM4a(take.pcm, take.m4a, voiceLevel)
                log("🎙 recording encoded: ${take.m4a.length() / 1024} KB")
                voiceLevel?.let { logVoiceLevel(it) }
            } catch (error: Exception) {
                take.m4a.delete()
                take.error = "encode failed: ${error.message}"
                log("🎙 recording ${take.error}")
            } finally {
                take.pcm.delete()
            }
        }.also { it.start() }
    }

    // reportCall, once the call log row is known: the recorded call of this row (null = it was not recorded). Both start
    // when Telecom added the call - never "the closest talk before": a file would get another call's id
    fun takeOf(row: CallLogRow): Take? = synchronized(endedTakes) {
        endedTakes
            .filter { row.talkSec > 0 && abs(it.addedAtMs - row.startedAt) <= SAME_CALL_MARGIN_MS }
            .minByOrNull { abs(it.addedAtMs - row.startedAt) }
            ?.also { endedTakes.remove(it) }
    }

    // waits for the encode, renames the file <callLogId>.m4a - null = it is there, else why it is not
    fun finish(take: Take, callLogId: Long): String? {
        take.encodeThread?.join(ENCODE_WAIT_MS)
        take.error?.let { return it }
        if (!take.m4a.exists()) return "the phone made no file of it"
        val file = File(dir, "$callLogId.m4a")
        if (!take.m4a.renameTo(file)) return "the phone kept no file of it"
        log("🎙 recording kept: ${file.name}")
        return null
    }

    // GET_CALL_LOG: a recording whose own report never came (no call log row within its wait) gets its id from these rows
    fun finishUnreported(rows: List<CallLogRow>) {
        for (row in rows) takeOf(row)?.let { finish(it, row.id) }
    }

    // SET_RECORDING's recordingDeleteAfterDays: a file no upload took within N days goes too, so the phone never fills up
    // (outreach-tool plan-06 task 7) - 0 keeps them all
    fun deleteOlderThan(days: Int) {
        if (days <= 0) return
        val cutoffMs = System.currentTimeMillis() - days * DAY_MS
        (selectFiles() + playedDir.listFiles().orEmpty())
            .filter { it.lastModified() < cutoffMs }
            .forEach { file -> if (file.delete()) log("🎙 recording older than $days days deleted: ${file.name}") }
    }

    private fun selectFiles(): List<File> =
        dir.listFiles { file -> file.extension == "m4a" && !file.name.startsWith(PENDING_PREFIX) }?.toList() ?: emptyList()

    // the recordings still on the phone (no upload yet) - CALL_LOG lists them, the website asks a link for each
    fun selectPendingIds(): List<String> = selectFiles().map { it.nameWithoutExtension }

    // the phone's own copy of a recording - MUSIC_PLAY { callLogId } plays it, null = the signed link is streamed
    fun selectPlayableFile(callLogId: String): File? =
        listOf(File(playedDir, "$callLogId.m4a"), File(dir, "$callLogId.m4a")).firstOrNull { it.exists() }

    // UPLOAD_RECORDING: PUT <callLogId>.m4a to the one-time link of the user DB's private "call-recordings" bucket, the
    // file goes into played/ on success. One upload at a time - the same id from 2 tabs uploads once, the 2nd finds no file
    fun upload(callLogId: String, url: String, onUploaded: () -> Unit, onFailed: (String) -> Unit) {
        uploadExecutor.execute {
            val file = File(dir, "$callLogId.m4a")
            if (!file.exists()) return@execute
            // The file goes out over the same 2.4 GHz radio the Bluetooth call link uses - an upload in the middle of
            // a talk can break up his voice for the lead. It waits for a free line (auto dial leaves a few seconds
            // between 2 dials); the link the website made is good for 2 hours.
            val waitUntil = System.currentTimeMillis() + UPLOAD_FREE_LINE_WAIT_MS
            while (isCallOn() && System.currentTimeMillis() < waitUntil) Thread.sleep(UPLOAD_FREE_LINE_POLL_MS)
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    doOutput = true
                    connectTimeout = UPLOAD_CONNECT_TIMEOUT_MS
                    readTimeout = UPLOAD_READ_TIMEOUT_MS
                    setRequestProperty("Content-Type", "audio/mp4")
                    setFixedLengthStreamingMode(file.length())
                }
                file.inputStream().use { input -> connection.outputStream.use { output -> input.copyTo(output) } }
                val code = connection.responseCode
                if (code in 200..299) {
                    keepPlayable(file)
                    log("🎙 recording uploaded: ${file.name}")
                    onUploaded()
                } else {
                    val reason = connection.errorStream?.bufferedReader()?.use { it.readText() }?.take(200) ?: ""
                    log("🎙 recording upload failed: ${file.name} HTTP $code $reason")
                    onFailed("HTTP $code $reason".trim())
                }
            } catch (error: Exception) {
                log("🎙 recording upload failed: ${file.name} ${error.message}")
                onFailed(error.message ?: "upload failed")
            } finally {
                connection?.disconnect()
            }
        }
    }

    // an uploaded file leaves the pending ones (selectPendingIds) either way - moved, or gone when the move fails
    private fun keepPlayable(file: File) {
        if (!file.renameTo(File(playedDir, file.name))) file.delete()
        playedDir.listFiles().orEmpty()
            .sortedByDescending { it.lastModified() }
            .drop(MAX_PLAYED_FILES)
            .forEach { it.delete() }
    }

    // what the lead heard of him: the loudest 0.5 s of his own voice. Near silence = the laptop's mic sent nothing
    private fun logVoiceLevel(voiceLevel: VoiceLevel) {
        val dbfs = "%.0f dBFS".format(voiceLevel.loudestDbfs)
        log(
            if (voiceLevel.isSilent) "⚠️ 🎙 your voice reached the lead near silent: loudest 0.5 s $dbfs - the laptop's mic sent nothing"
            else "🎙 your voice: loudest 0.5 s $dbfs",
        )
    }

    // voiceLevel: measures the PCM on its way into the encoder - no 2nd read of the file
    private fun encodeToM4a(pcm: File, m4a: File, voiceLevel: VoiceLevel?) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, READ_BYTES)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(m4a.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        val info = MediaCodec.BufferInfo()
        val bytes = ByteArray(READ_BYTES)
        var presentationUs = 0L
        var isInputDone = false
        var isOutputDone = false
        try {
            FileInputStream(pcm).use { input ->
                while (!isOutputDone) {
                    if (!isInputDone) {
                        val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                        if (inIndex >= 0) {
                            val inBuffer = codec.getInputBuffer(inIndex) ?: error("no input buffer")
                            inBuffer.clear()
                            // whole 16-bit samples only - a half sample would shift every one after it
                            val n = input.read(bytes, 0, minOf(bytes.size, inBuffer.capacity()) and 1.inv())
                            if (n <= 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, presentationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                isInputDone = true
                            } else {
                                inBuffer.put(bytes, 0, n)
                                voiceLevel?.add(bytes, n)
                                codec.queueInputBuffer(inIndex, 0, n, presentationUs, 0)
                                presentationUs += n / 2 * 1_000_000L / SAMPLE_RATE
                            }
                        }
                    }
                    val outIndex = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    } else if (outIndex >= 0) {
                        val outBuffer = codec.getOutputBuffer(outIndex) ?: error("no output buffer")
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && track >= 0) {
                            outBuffer.position(info.offset)
                            outBuffer.limit(info.offset + info.size)
                            muxer.writeSampleData(track, outBuffer, info)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) isOutputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            if (track >= 0) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    companion object {
        private const val PREFS_NAME = "androidgsm_recording"
        private const val KEY_IS_RECORD_EVERY_CALL = "isRecordEveryCall"
        private const val KEY_IS_RECORD_ONLY_MY_VOICE = "isRecordOnlyMyVoice"
        private const val PENDING_PREFIX = "pending-"
        private const val SAMPLE_RATE = 16000
        private const val BIT_RATE = 32000
        private const val READ_BYTES = 8192
        private const val WAV_HEADER_BYTES = 44
        // 0.1 s
        private const val MIN_PCM_BYTES = SAMPLE_RATE * 2 / 10
        private const val CODEC_TIMEOUT_US = 10_000L
        // a 30-minute call encodes in a few seconds on the Redmi Note 7 - finish() waits this long at most
        private const val ENCODE_WAIT_MS = 30_000L
        private const val PENDING_MAX_AGE_MS = 60 * 60 * 1000L
        // takeOf(): the call log row's DATE and Telecom's add of 1 call (the same phone clock, a beat apart)
        private const val SAME_CALL_MARGIN_MS = 5_000L
        // ~0.4 MB each
        private const val MAX_PLAYED_FILES = 50
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        // a 30-minute call is ~7 MB - a slow uplink still finishes inside 2 minutes
        private const val UPLOAD_CONNECT_TIMEOUT_MS = 15_000
        private const val UPLOAD_READ_TIMEOUT_MS = 120_000
        // upload(): how long a recording waits for a free line, and how often it looks
        private const val UPLOAD_FREE_LINE_WAIT_MS = 30 * 60 * 1000L
        private const val UPLOAD_FREE_LINE_POLL_MS = 1000L

        // the website's gear menu ("record every call", "record only my voice"), kept so a phone restart does not turn
        // them off. With "record only my voice" on SET_RECORDING holds isRecordEveryCall false: a build that has no idea
        // of the 2nd one records nobody, never both voices
        fun selectIsRecordEveryCall(context: Context): Boolean = prefs(context).getBoolean(KEY_IS_RECORD_EVERY_CALL, false)

        fun selectIsRecordOnlyMyVoice(context: Context): Boolean = prefs(context).getBoolean(KEY_IS_RECORD_ONLY_MY_VOICE, false)

        fun insertRecordingSwitches(context: Context, isRecordEveryCall: Boolean, isRecordOnlyMyVoice: Boolean) {
            prefs(context).edit {
                putBoolean(KEY_IS_RECORD_EVERY_CALL, isRecordEveryCall)
                putBoolean(KEY_IS_RECORD_ONLY_MY_VOICE, isRecordOnlyMyVoice)
            }
        }

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
