package com.nicitaacom.androidgsm

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * outreach-tool Dialer plan-09 task 72 - every line AndroidGSM logs reaches the VPS log, so /dialer ⚙ Logs and
 * outreach-tool's .claude/tools/gsm-logs.py show the phone's own reasons with no USB cable.
 * MainActivity.log -> add() -> the queue -> every SEND_EVERY_MS: PHONE_LOG { lines } over the command websocket.
 * Not sent (boot, Wi-Fi off, the VPS redeploys) -> UNSENT_FILE_NAME -> sent first at the next send that goes through,
 * so the VPS log keeps the phone's order. A crash: the queue + its stack trace go to that file before the process stops.
 * Each line holds the phone's own time - a line sent hours later still says when it happened.
 */
object PhoneLogForwarder {
    private const val UNSENT_FILE_NAME = "phone-log-unsent.txt"
    // ~a week of lines offline - past it the file keeps its newer half
    private const val UNSENT_MAX_BYTES = 2_000_000L
    private const val QUEUE_MAX_LINES = 2_000
    private const val LINES_PER_EVENT = 200
    // 1 event a second at most, whatever a dial logs
    private const val SEND_EVERY_MS = 1_000L
    private const val CRASH_STACK_LINES = 20

    private val queue = ArrayDeque<String>()
    private val fileLock = Any()
    private val timeFormat = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)

    @Volatile private var unsentFile: File? = null
    // PHONE_LOG over the command websocket - false = not sent (no socket)
    @Volatile private var send: ((List<String>) -> Boolean)? = null

    fun add(message: String) {
        synchronized(queue) {
            queue.addLast("[${timeFormat.format(Date())}] $message")
            while (queue.size > QUEUE_MAX_LINES) queue.removeFirst()
        }
    }

    // GsmService.onCreate - a service started again in the same process only gets the new send
    fun start(context: Context, send: (List<String>) -> Boolean) {
        this.send = send
        if (unsentFile != null) return
        unsentFile = File(context.applicationContext.filesDir, UNSENT_FILE_NAME)
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { appendUnsent(takeQueue() + crashLines(thread, error)) }
            previousHandler?.uncaughtException(thread, error)
        }
        Thread {
            while (true) {
                try {
                    Thread.sleep(SEND_EVERY_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                runCatching { sendPending() }
            }
        }.apply {
            isDaemon = true
            name = "PhoneLogForwarder"
            start()
        }
    }

    private fun sendPending() {
        val sender = send ?: return
        val isUnsentLeft = synchronized(fileLock) { sendUnsentFile(sender) }
        val lines = takeQueue()
        if (lines.isEmpty()) return
        // offline: the queue goes behind the lines already waiting in the file
        if (isUnsentLeft) {
            appendUnsent(lines)
            return
        }
        val chunks = lines.chunked(LINES_PER_EVENT)
        val sentChunks = chunks.takeWhile { chunk -> sender(chunk) }.size
        if (sentChunks < chunks.size) appendUnsent(chunks.drop(sentChunks).flatten())
    }

    // true = lines still wait in the file
    private fun sendUnsentFile(sender: (List<String>) -> Boolean): Boolean {
        val file = unsentFile ?: return false
        if (!file.exists()) return false
        val unsent = file.readLines().filter { it.isNotBlank() }
        val chunks = unsent.chunked(LINES_PER_EVENT)
        val sentChunks = chunks.takeWhile { chunk -> sender(chunk) }.size
        if (sentChunks == chunks.size) {
            file.delete()
            return false
        }
        file.writeText(chunks.drop(sentChunks).flatten().joinToString("\n", postfix = "\n"))
        return true
    }

    private fun takeQueue(): List<String> = synchronized(queue) {
        val lines = queue.toList()
        queue.clear()
        lines
    }

    private fun appendUnsent(lines: List<String>) {
        if (lines.isEmpty()) return
        val file = unsentFile ?: return
        synchronized(fileLock) {
            file.appendText(lines.joinToString("\n", postfix = "\n"))
            if (file.length() > UNSENT_MAX_BYTES) {
                val kept = file.readLines()
                file.writeText(kept.drop(kept.size / 2).joinToString("\n", postfix = "\n"))
            }
        }
    }

    private fun crashLines(thread: Thread, error: Throwable): List<String> {
        val time = synchronized(queue) { timeFormat.format(Date()) }
        val stack = error.stackTraceToString().lines().filter { it.isNotBlank() }.take(CRASH_STACK_LINES)
        return listOf("[$time] 💥 AndroidGSM stopped on thread ${thread.name}: ${error.message}") +
            stack.map { "[$time]     $it" }
    }
}
