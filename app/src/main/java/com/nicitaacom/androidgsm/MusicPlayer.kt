package com.nicitaacom.androidgsm

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.io.File
import kotlin.math.abs

/**
 * Plays the song link the browser's music panel sends (outreach-tool plan-03): the phone streams the
 * file itself and plays it on the headphones paired to it. During a live call it is mixed into the
 * call's own route at whatever volume the browser sets, and the call-audio rules in CallController stay
 * untouched. The browser is the remote: MUSIC_PLAY / MUSIC_PAUSE / MUSIC_SEEK / MUSIC_VOLUME /
 * MUSIC_STOP. The player never resumes on its own after a stop or a service restart.
 *
 * The slow-internet rule (his words: "if internet speed is low not allow to use this feature and use
 * internet for calls instead of music and calls"): no start within START_TIMEOUT_MS, or MAX_STALLS
 * buffering stalls within STALL_WINDOW_MS -> the phone measures its own speed (SpeedTest) while the song
 * goes on. A measured half below MIN_DOWNLOAD_MBPS / MIN_UPLOAD_MBPS, or no half measured at all -> stop and
 * report MUSIC_STOPPED { reason } to the browser, which pauses the music site and shows the toast. Otherwise
 * the song goes on, no toast: a wait on a fast line is the song server's first answer, not slow internet
 * (2026-11-19 11:25: the song link's first answer took 10 s, the same link then measured 61.8 Mbit/s;
 * later that day: the song link gave no download number at all, the upload to the VPS 13.8 Mbit/s).
 */
class MusicPlayer(
    private val log: GsmLogger,
    // why: slow_internet's own line for the toast - the waits and the phone's radios at the last one, null otherwise.
    // downloadMbps / uploadMbps: the phone's own speed that decided a slow_internet stop, null otherwise
    private val onStopped: (reason: String, why: String?, downloadMbps: Double?, uploadMbps: Double?) -> Unit,
    onDrops: () -> Unit,
    // PhoneRadioState.describe - Wi-Fi band / dBm / link, Bluetooth, a call, the screen
    private val radioState: () -> String,
    // SpeedTest.measure on the song link + the VPS - the phone's own ⬇️ / ⬆️ in Mbit/s, null = that half failed
    private val measureSpeed: (songUrl: String?, onDone: (downloadMbps: Double?, uploadMbps: Double?) -> Unit) -> Unit,
    // the song started (true) or paused / stopped (false) - MusicCallLink holds the headset's phone link open meanwhile
    private val onIsPlayingChanged: (isPlaying: Boolean) -> Unit = {},
) {
    private var player: MediaPlayer? = null
    private var songUrl: String? = null
    // the player holds a call recording, not a song
    private var isRecording = false
    // the player is ready to start - a resume before it would throw
    private var isPrepared = false
    private val dropWatcher = BluetoothDropWatcher(log, onDrops)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stallTimesMs = ArrayDeque<Long>()
    private var startTimeout: Runnable? = null
    private var volume = 1f
    // ms of the last seek - the buffering right after it is the seek itself, not slow internet
    private var seekAtMs = 0L
    // the player a running SpeedTest measures for - a 2nd wait meanwhile starts no 2nd measure
    private var measuredPlayer: MediaPlayer? = null
    // MUSIC_PAUSE came while the song still prepared - isPlaying is false then, so the pause did nothing and the song
    // started anyway once prepared (2026-11-19 17:44:59 2 pauses, 17:45:02 "playing"). Every MUSIC_PLAY clears it
    private var isPauseWanted = false

    // Not USAGE_MEDIA: AudioService mutes every MEDIA / GAME player for the whole call, from Telecom's
    // MODE_IN_CALL at the dial until MODE_NORMAL ("PlaybackActivityMonitor: call: muting piid" in the
    // system log, 2026-11-02 - the song went silent the moment a call was placed, and MUSIC_VOLUME on
    // the answer did not bring it back). Navigation guidance is routed like media (A2DP between calls,
    // the call's own route during one) and is not on that mute list.
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    /**
     * A new song or a refreshed link: the old player is dropped, the new one prepares and starts at positionSec.
     * recordingFile = the phone's own copy of a call recording (plan-09 task 37), played instead of the link.
     * isRecording: MusicCallLink hears nothing of a call recording - it plays on the link the headphones are on, a switch
     * to the phone link at every play and back at every pause was 2-3 s of silence.
     */
    @Synchronized
    fun play(songUrl: String, positionSec: Double, volumePercent: Int, title: String, isRecording: Boolean = false, recordingFile: File? = null) {
        releasePlayer()
        this.songUrl = songUrl
        this.isRecording = isRecording
        isPrepared = false
        isPauseWanted = false
        volume = volumePercent.coerceIn(0, 100) / 100f
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(attributes)
            if (recordingFile != null) mp.setDataSource(recordingFile.path) else mp.setDataSource(songUrl)
            mp.setOnPreparedListener { prepared ->
                synchronized(this@MusicPlayer) {
                    cancelStartTimeout()
                    isPrepared = true
                    if (isPauseWanted) {
                        log("🎵 MusicPlayer: \"$title\" is ready - stays paused, the browser paused it before the start")
                        return@setOnPreparedListener
                    }
                    val startMs = (positionSec * 1000).toInt()
                    if (startMs > 0) {
                        seekAtMs = System.currentTimeMillis()
                        prepared.seekTo(startMs)
                    }
                    prepared.setVolume(volume, volume)
                    prepared.start()
                    if (!isRecording) onIsPlayingChanged(true)
                    dropWatcher.start()
                    log("🎵 MusicPlayer: playing \"$title\" from ${positionSec.toInt()} s at $volumePercent%")
                }
            }
            mp.setOnInfoListener { _, what, _ ->
                if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) onStall()
                false
            }
            mp.setOnErrorListener { _, what, extra ->
                log("🎵 MusicPlayer: error what=$what extra=$extra")
                stop("error")
                true
            }
            // the song ended - the browser's music site picks the next one and sends a new MUSIC_PLAY
            mp.setOnCompletionListener { log("🎵 MusicPlayer: song ended, waiting for the browser's next song") }
            player = mp
            scheduleStartTimeout()
            mp.prepareAsync()
        } catch (e: Exception) {
            log("🎵 MusicPlayer: play failed: ${e.message}")
            stop("error")
        }
    }

    /**
     * MUSIC_RESUME: the player that holds this link plays on at once - no new player, no link to prepare. Another song in
     * it, or none (a stop, a service restart), is a play from positionSec. A recording that reached its end starts over
     * from positionSec the same way.
     */
    @Synchronized
    fun resume(songUrl: String, positionSec: Double, volumePercent: Int, title: String, isRecording: Boolean, recordingFile: File?) {
        val mp = player
        if (mp == null || !isPrepared || this.songUrl != songUrl) {
            play(songUrl, positionSec, volumePercent, title, isRecording, recordingFile)
            return
        }
        try {
            isPauseWanted = false
            val positionMs = (positionSec * 1000).toInt()
            if (abs(mp.currentPosition - positionMs) > RESUME_MAX_DRIFT_MS) {
                seekAtMs = System.currentTimeMillis()
                mp.seekTo(positionMs)
            }
            volume = volumePercent.coerceIn(0, 100) / 100f
            mp.setVolume(volume, volume)
            mp.start()
            if (!isRecording) onIsPlayingChanged(true)
            dropWatcher.start()
            log("🎵 MusicPlayer: resumed \"$title\" at ${positionSec.toInt()} s")
        } catch (e: IllegalStateException) {
            log("🎵 MusicPlayer: resume failed, playing from the start of it: ${e.message}")
            play(songUrl, positionSec, volumePercent, title, isRecording, recordingFile)
        }
    }

    @Synchronized
    fun pause() {
        isPauseWanted = true
        // paused before the start - nobody waits for the song, so its 5 s wait runs no SpeedTest
        cancelStartTimeout()
        try {
            if (!isRecording) onIsPlayingChanged(false)
            val mp = player ?: return
            if (mp.isPlaying) mp.pause()
            dropWatcher.stop()
            log("🎵 MusicPlayer: paused")
        } catch (e: IllegalStateException) {
            log("🎵 MusicPlayer: pause ignored: ${e.message}")
        }
    }

    @Synchronized
    fun seek(positionSec: Double) {
        try {
            seekAtMs = System.currentTimeMillis()
            player?.seekTo((positionSec * 1000).toInt())
        } catch (e: IllegalStateException) {
            log("🎵 MusicPlayer: seek ignored: ${e.message}")
        }
    }

    @Synchronized
    fun setVolume(percent: Int) {
        volume = percent.coerceIn(0, 100) / 100f
        try {
            player?.setVolume(volume, volume)
            log("🎵 MusicPlayer: volume $percent%")
        } catch (e: IllegalStateException) {
            log("🎵 MusicPlayer: volume ignored: ${e.message}")
        }
    }

    /** Drops the player. A reason means the phone stopped on its own and the browser must hear about it. */
    @Synchronized
    fun stop(reason: String?, why: String? = null, downloadMbps: Double? = null, uploadMbps: Double? = null) {
        releasePlayer()
        onIsPlayingChanged(false)
        if (reason == null) {
            log("🎵 MusicPlayer: stopped by the browser")
            return
        }
        log("🎵 MusicPlayer: stopped - $reason${why?.let { " · $it" } ?: ""}")
        onStopped(reason, why, downloadMbps, uploadMbps)
    }

    // A wait rule tripped (no start in 5 s, or the 3rd stall in 60 s): the song keeps going while the phone measures
    // its own speed, the stop needs a slow number. A half with no number is no slow number: the download half reads
    // the song link itself - the link that kept the song waiting. Both halves with no number = no line at all
    @Synchronized
    private fun stopIfInternetSlow(why: String) {
        val waitedPlayer = player ?: return
        if (measuredPlayer === waitedPlayer) return
        measuredPlayer = waitedPlayer
        log("🎵 MusicPlayer: $why - measuring the phone's speed before any stop")
        measureSpeed(songUrl) { downloadMbps, uploadMbps -> onSpeedMeasured(waitedPlayer, why, downloadMbps, uploadMbps) }
    }

    @Synchronized
    private fun onSpeedMeasured(waitedPlayer: MediaPlayer, why: String, downloadMbps: Double?, uploadMbps: Double?) {
        if (measuredPlayer === waitedPlayer) measuredPlayer = null
        // a new song, a stop or a release since the wait - the number belongs to a player that is gone
        if (player !== waitedPlayer) return
        val isDownloadSlow = downloadMbps != null && downloadMbps < MIN_DOWNLOAD_MBPS
        val isUploadSlow = uploadMbps != null && uploadMbps < MIN_UPLOAD_MBPS
        val isNoLine = downloadMbps == null && uploadMbps == null
        if (isDownloadSlow || isUploadSlow || isNoLine) {
            stop("slow_internet", why, downloadMbps, uploadMbps)
            return
        }
        // 3 new waits before the next measure - not one SpeedTest per stall on the same song
        stallTimesMs.clear()
        log("🎵 MusicPlayer: the phone's internet is fast (⬇️ ${downloadMbps ?: "not measured"} ⬆️ ${uploadMbps ?: "not measured"} Mbit/s) - the song goes on, no stop")
    }

    @Synchronized
    private fun onStall() {
        val now = System.currentTimeMillis()
        // A seek empties the player's buffer, so it buffers once right after - counted as a stall, 3 clicks on a
        // recording's waveform within a minute stop it as "slow internet" on a fast line
        if (now - seekAtMs < SEEK_BUFFERING_MS) {
            log("🎵 MusicPlayer: buffering after a seek - no stall")
            return
        }
        stallTimesMs.addLast(now)
        while (stallTimesMs.isNotEmpty() && now - stallTimesMs.first() > STALL_WINDOW_MS) stallTimesMs.removeFirst()
        // every wait with the radios at that moment - 3 waits with the same "Wi-Fi 2.4 GHz · Bluetooth music on"
        // point at the shared radio, 3 different ones at the line
        val radio = radioState()
        log("🎵 MusicPlayer: buffering stall ${stallTimesMs.size}/$MAX_STALLS in the last ${STALL_WINDOW_MS / 1000} s · $radio")
        if (stallTimesMs.size < MAX_STALLS) return
        val waitsSec = (now - stallTimesMs.first()) / 1000
        stopIfInternetSlow("$MAX_STALLS waits for the song in $waitsSec s · at the last one: $radio")
    }

    private fun scheduleStartTimeout() {
        cancelStartTimeout()
        val timeout = Runnable {
            stopIfInternetSlow("the song did not start within ${START_TIMEOUT_MS / 1000} s · ${radioState()}")
        }
        startTimeout = timeout
        mainHandler.postDelayed(timeout, START_TIMEOUT_MS)
    }

    private fun cancelStartTimeout() {
        startTimeout?.let { mainHandler.removeCallbacks(it) }
        startTimeout = null
    }

    private fun releasePlayer() {
        cancelStartTimeout()
        dropWatcher.stop()
        stallTimesMs.clear()
        measuredPlayer = null
        try { player?.release() } catch (_: Exception) {}
        player = null
    }

    private companion object {
        // a resume seeks only when the laptop is this far from the phone's own position
        const val RESUME_MAX_DRIFT_MS = 500
        const val START_TIMEOUT_MS = 5_000L
        const val STALL_WINDOW_MS = 60_000L
        const val MAX_STALLS = 3
        const val SEEK_BUFFERING_MS = 3_000L
        // the same 2 numbers as outreach-tool MIN_PHONE_DOWNLOAD_MBPS / MIN_PHONE_UPLOAD_MBPS (MUSIC_STOPPED_REASONS.ts):
        // a 320 kbit/s MP3, and the call audio to the website with no headset on the phone (~0.35 Mbit/s)
        const val MIN_DOWNLOAD_MBPS = 1.0
        const val MIN_UPLOAD_MBPS = 0.5
    }
}
