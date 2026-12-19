package com.ytmanager.service

import com.ytmanager.model.DownloadInfo
import com.ytmanager.model.DownloadRequest
import com.ytmanager.model.DownloadStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class DownloadService(
    private val baseDirectory: String,
    val updateChannel: Channel<DownloadInfo>,
    private val ytDlpExecutable: String = "yt-dlp",
) {
    private val downloads = ConcurrentHashMap<String, DownloadInfo>()
    private val activeProcesses = ConcurrentHashMap<String, Process>()
    private val providerWorkers = ConcurrentHashMap<String, Channel<String>>()

    companion object {
        private val TERMINAL_STATUSES = setOf(
            DownloadStatus.COMPLETED,
            DownloadStatus.FAILED,
            DownloadStatus.CANCELLED,
        )

        /**
         * Extracts a provider key from a URL by lowercasing the host and stripping
         * a leading `www.` prefix.  Falls back to the trimmed raw URL when parsing
         * fails or no host is present, so unparseable URLs never block each other.
         */
        internal fun providerKey(url: String): String {
            return try {
                val uri = java.net.URI(url)
                val host = uri.host
                if (host != null) {
                    host.lowercase().removePrefix("www.")
                } else {
                    url.trim()
                }
            } catch (e: Exception) {
                url.trim()
            }
        }

        /** yt-dlp output template used when no custom pattern is supplied. */
        internal const val DEFAULT_OUTPUT_TEMPLATE = "%(title)s [%(id)s].%(ext)s"
        internal const val PROGRESS_PREFIX = "ytm-progress:"
        private const val EXT_PLACEHOLDER = "%(ext)s"

        /** Maximum number of trailing output lines kept in a failure message. */
        internal const val MAX_ERROR_LINES = 50

        /** Maximum number of characters kept in a failure message. */
        internal const val MAX_ERROR_CHARS = 4000
    }

    fun getAllDownloads(): List<DownloadInfo> =
        downloads.values.toList().sortedByDescending { it.createdAt }

    fun getDownload(id: String): DownloadInfo? = downloads[id]

    suspend fun addDownload(request: DownloadRequest): DownloadInfo {
        val download = DownloadInfo(
            url = request.url,
            targetDirectory = request.targetDirectory,
            format = request.format,
            quality = request.quality,
            filenamePattern = request.filenamePattern,
            embedMetadata = request.embedMetadata,
        )

        downloads[download.id] = download
        updateChannel.send(download.copy())
        enqueue(download)

        return download
    }

    /**
     * Re-queues a failed download under its original id, resetting all run-specific state.
     * Returns null when the id is unknown or the download is not in a retryable state.
     */
    suspend fun retryDownload(id: String): DownloadInfo? {
        var retried: DownloadInfo? = null
        downloads.computeIfPresent(id) { _, info ->
            if (info.status != DownloadStatus.FAILED) {
                info
            } else {
                val updated = info.copy(
                    status = DownloadStatus.PENDING,
                    progress = 0.0,
                    speed = null,
                    eta = null,
                    filename = null,
                    fileSize = null,
                    errorMessage = null,
                    startedAt = null,
                    completedAt = null,
                )
                retried = updated
                try {
                    updateChannel.trySend(updated)
                } catch (e: Exception) {
                    // Channel full or closed, ignore
                }
                updated
            }
        }

        return retried?.also { enqueue(it) }
    }

    private suspend fun enqueue(download: DownloadInfo) {
        val key = providerKey(download.url)
        val newChannel = Channel<String>(Channel.UNLIMITED)
        val channel = providerWorkers.putIfAbsent(key, newChannel) ?: newChannel.also {
            startWorker(it)
        }
        channel.send(download.id)
    }

    private fun startWorker(channel: Channel<String>) {
        CoroutineScope(Dispatchers.IO).launch {
            for (id in channel) {
                val info = downloads[id] ?: continue
                if (!tryStart(id)) continue

                val process = try {
                    val targetDir = resolveTargetDirectory(info.targetDirectory)
                    targetDir.mkdirs()
                    val command = buildYtDlpCommand(info, targetDir)
                    ProcessBuilder(*command.toTypedArray())
                        .directory(targetDir)
                        .redirectErrorStream(true)
                        .start()
                } catch (e: Exception) {
                    updateStatus(id, DownloadStatus.FAILED, errorMessage = e.message ?: "Unknown error", completedAt = Instant.now())
                    continue
                }
                activeProcesses[id] = process

                // Guard against cancellation between process registration and drain.
                if (downloads[id]?.status == DownloadStatus.CANCELLED) {
                    process.destroyForcibly()
                }

                try {
                    val output = StringBuilder()
                    val inputStream = process.inputStream.bufferedReader()
                    while (true) {
                        val line = inputStream.readLine() ?: break
                        if (!isProgressLine(line)) {
                            output.append(line).append("\n")
                        }
                        parseProgress(line, id)
                    }
                    val exitCode = process.waitFor()
                    activeProcesses.remove(id)
                    if (exitCode == 0) {
                        val filename = extractFilename(output.toString()) ?: "unknown"
                        updateStatus(id, DownloadStatus.COMPLETED, filename = filename, completedAt = Instant.now(), progress = 100.0)
                    } else {
                        updateStatus(id, DownloadStatus.FAILED, errorMessage = formatFailureMessage(exitCode, output), completedAt = Instant.now())
                    }
                } catch (e: Exception) {
                    activeProcesses.remove(id)
                    updateStatus(id, DownloadStatus.FAILED, errorMessage = e.message ?: "Unknown error", completedAt = Instant.now())
                }
            }
        }
    }

    private fun resolveTargetDirectory(relativePath: String?): File {
        val base = File(baseDirectory)
        return if (relativePath != null && relativePath.isNotBlank()) {
            File(base, relativePath)
        } else {
            base
        }
    }

    private fun buildYtDlpCommand(download: DownloadInfo, targetDir: File): List<String> {
        val command = mutableListOf<String>(ytDlpExecutable)

        command.add("--no-playlist")

        val customPattern = download.filenamePattern?.takeIf { it.isNotBlank() }
        if (customPattern == null) {
            command.add("--restrict-filenames")
        }
        command.add("--output")
        command.add(normalizeOutputTemplate(customPattern ?: DEFAULT_OUTPUT_TEMPLATE))

        download.format?.let { command.add("--format"); command.add(it) }
        download.quality?.let {
            command.add("--format")
            command.add("bestvideo[height<=${it}]+bestaudio/best[height<=${it}]")
        }

        if (download.embedMetadata) {
            // Write the extracted metadata (title, uploader, date, description, ...) and chapter
            // markers into the media file. `--embed-metadata` already enables chapter embedding
            // in yt-dlp, but `--embed-chapters` is passed explicitly because chapters are the
            // primary reason this option exists.
            command.add("--embed-metadata")
            command.add("--embed-chapters")
        }

        command.add("--newline")
        command.add("--progress")
        command.add("--progress-template")
        command.add("download:ytm-progress:%(progress._percent_str)s|%(progress._speed_str)s|%(progress._eta_str)s")

        // Increased retry budget over yt-dlp's defaults (10/10/3) so transient network and
        // extractor errors are retried before a download is reported as failed.
        command.add("--retries")
        command.add("20")
        command.add("--fragment-retries")
        command.add("20")
        command.add("--extractor-retries")
        command.add("5")

        command.add(download.url)

        return command
    }

    private val PERCENT_PROGRESS = Regex("""^\[download]\s+\d+(\.\d+)?%""")

    private fun isProgressLine(line: String): Boolean =
        line.startsWith(PROGRESS_PREFIX) || PERCENT_PROGRESS.containsMatchIn(line)

    private fun parseProgress(line: String, downloadId: String) {
        if (line.startsWith(PROGRESS_PREFIX)) {
            val parts = line.substringAfter(PROGRESS_PREFIX).split("|")
            if (parts.size >= 3) {
                val progress = parts[0].replace("%", "").trim().toDoubleOrNull() ?: return
                val speed = parts[1].trim().takeUnless { it.isBlank() || it == "N/A" }
                val eta = parts[2].trim().takeUnless { it.isBlank() || it == "N/A" }
                updateProgress(downloadId, progress, speed, eta)
            }
        } else if (isProgressLine(line)) {
            val percentMatch = """(\d+\.?\d*)%""".toRegex().find(line)
            percentMatch?.groupValues?.get(1)?.toDoubleOrNull()?.let { progress ->
                val speedMatch = """at\s+([\d.]+\w?/s)""".toRegex().find(line)
                val etaMatch = """ETA\s+([\d:]+)""".toRegex().find(line)
                updateProgress(
                    downloadId,
                    progress,
                    speedMatch?.groupValues?.get(1),
                    etaMatch?.groupValues?.get(1),
                )
            }
        }
    }

    private fun updateProgress(id: String, progress: Double, speed: String?, eta: String?) {
        downloads.computeIfPresent(id) { _, info ->
            val updated = info.copy(
                progress = progress.coerceIn(0.0, 100.0),
                speed = speed,
                eta = eta,
            )
            try {
                updateChannel.trySend(updated)
            } catch (e: Exception) {
                // Channel full or closed, ignore
            }
            updated
        }
    }

    private fun updateStatus(
        id: String,
        status: DownloadStatus,
        startedAt: Instant? = null,
        completedAt: Instant? = null,
        progress: Double? = null,
        filename: String? = null,
        errorMessage: String? = null,
    ) {
        downloads.computeIfPresent(id) { _, info ->
            // Terminal status guard: do not overwrite terminal statuses
            if (info.status in TERMINAL_STATUSES) {
                return@computeIfPresent info
            }

            val updated = info.copy(
                status = status,
                startedAt = startedAt ?: info.startedAt,
                completedAt = completedAt,
                progress = progress ?: info.progress,
                filename = filename ?: info.filename,
                errorMessage = errorMessage,
            )
            try {
                updateChannel.trySend(updated)
            } catch (e: Exception) {
                // Channel full or closed, ignore
            }
            updated
        }
    }

    /** Atomically transitions PENDING -> DOWNLOADING; returns false if not PENDING. */
    private fun tryStart(id: String): Boolean {
        var started = false
        downloads.computeIfPresent(id) { _, info ->
            if (info.status == DownloadStatus.PENDING) {
                started = true
                val updated = info.copy(
                    status = DownloadStatus.DOWNLOADING,
                    startedAt = Instant.now(),
                )
                try {
                    updateChannel.trySend(updated)
                } catch (e: Exception) {
                    // Channel full or closed, ignore
                }
                updated
            } else {
                info
            }
        }
        return started
    }

    /** Atomically transitions PENDING -> CANCELLED; returns false if not PENDING. */
    private fun tryCancelPending(id: String): Boolean {
        var cancelled = false
        downloads.computeIfPresent(id) { _, info ->
            if (info.status == DownloadStatus.PENDING) {
                cancelled = true
                val updated = info.copy(
                    status = DownloadStatus.CANCELLED,
                    completedAt = Instant.now(),
                )
                try {
                    updateChannel.trySend(updated)
                } catch (e: Exception) {
                    // Channel full or closed, ignore
                }
                updated
            } else {
                info
            }
        }
        return cancelled
    }

    /** Atomically transitions DOWNLOADING -> CANCELLED; returns false if not DOWNLOADING. */
    private fun tryCancelRunning(id: String): Boolean {
        var cancelled = false
        downloads.computeIfPresent(id) { _, info ->
            if (info.status == DownloadStatus.DOWNLOADING) {
                cancelled = true
                val updated = info.copy(
                    status = DownloadStatus.CANCELLED,
                    completedAt = Instant.now(),
                )
                try {
                    updateChannel.trySend(updated)
                } catch (e: Exception) {
                    // Channel full or closed, ignore
                }
                updated
            } else {
                info
            }
        }
        return cancelled
    }

    fun cancelDownload(id: String): Boolean {
        // First try to cancel a queued (PENDING) download.
        if (tryCancelPending(id)) return true
        // Then try to cancel a running process.
        activeProcesses.remove(id)?.let { process ->
            process.destroyForcibly()
            updateStatus(id, DownloadStatus.CANCELLED, completedAt = Instant.now())
            return true
        }
        // Finally try to cancel a DOWNLOADING download whose process was already
        // removed (edge race: process exit between our checks).
        if (tryCancelRunning(id)) return true
        return false
    }

    fun getConfig(): String = baseDirectory

    /**
     * Builds a failure message from the tail of yt-dlp's output. Progress lines are ignored,
     * whole lines are kept where possible, and truncation is marked explicitly. Both the line
     * count and the total size are bounded; when a single line is too long its head and tail
     * are kept so the leading `ERROR:` context is not lost.
     */
    internal fun formatFailureMessage(exitCode: Int, output: CharSequence): String {
        val tail = ArrayDeque<String>()
        var omitted = false
        for (raw in output.lineSequence()) {
            val line = raw.trimEnd()
            if (line.isBlank() || isProgressLine(line)) continue
            if (tail.size == MAX_ERROR_LINES) {
                tail.removeFirst()
                omitted = true
            }
            tail.addLast(line)
        }

        val header = "yt-dlp exited with code $exitCode"
        if (tail.isEmpty()) return header

        val omissionNote = "… (earlier output omitted)"
        var body = tail.joinToString("\n")
        while (tail.size > 1 && body.length + (if (omitted) omissionNote.length + 1 else 0) > MAX_ERROR_CHARS) {
            tail.removeFirst()
            omitted = true
            body = tail.joinToString("\n")
        }
        if (omitted) body = "$omissionNote\n$body"
        if (body.length > MAX_ERROR_CHARS) {
            body = truncateMiddle(body, MAX_ERROR_CHARS)
        }

        return "$header:\n$body"
    }

    private fun truncateMiddle(text: String, maxChars: Int): String {
        val marker = " … (truncated) … "
        if (text.length <= maxChars) return text
        val budget = maxChars - marker.length
        if (budget <= 0) return text.take(maxChars)
        val headBudget = budget / 2
        val tailBudget = budget - headBudget
        return safeHead(text, headBudget) + marker + safeTail(text, tailBudget)
    }

    private fun safeHead(text: String, maxChars: Int): String {
        var end = maxChars.coerceIn(0, text.length)
        if (end > 0 && end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) {
            end -= 1
        }
        return text.substring(0, end)
    }

    private fun safeTail(text: String, maxChars: Int): String {
        var start = (text.length - maxChars).coerceAtLeast(0)
        if (start > 0 && start < text.length && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate()) {
            start += 1
        }
        return text.substring(start)
    }

    private fun extractFilename(output: String): String? {
        val patterns = listOf(
            """\[download\] Destination: (.+)""".toRegex(),
            """Merging formats into "(.+)"""".toRegex(),
            """\[ffmpeg\] Merging formats into "(.+)"""".toRegex(),
        )

        for (pattern in patterns) {
            val match = pattern.find(output)
            match?.groupValues?.get(1)?.let { return it }
        }

        val lines = output.lines().filter { it.contains("Destination:") || it.contains("Merging") }.toList()
        for (line in lines.reversed()) {
            val match = """[">]([^"<]+)\.[a-zA-Z0-9]+["<]?$""".toRegex().find(line)
            match?.groupValues?.get(1)?.let { return "$it.${line.substringAfterLast(".")}" }
        }

        return null
    }

    /**
     * Ensures the user-supplied output template contains an `%(ext)s` placeholder;
     * appends it when missing so free-text patterns still produce a file with an extension.
     */
    private fun normalizeOutputTemplate(pattern: String): String {
        val trimmed = pattern.trim()
        return if (trimmed.contains(EXT_PLACEHOLDER)) trimmed else "$trimmed.$EXT_PLACEHOLDER"
    }
}
