package com.ytmanager.service

import com.ytmanager.awaitStatus
import com.ytmanager.fakeYtDlp
import com.ytmanager.model.DownloadInfo
import com.ytmanager.model.DownloadRequest
import com.ytmanager.model.DownloadStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadServiceTest {
    @TempDir
    lateinit var tempDir: File

    private fun service(executable: String = "this-binary-does-not-exist-xyz"): DownloadService =
        DownloadService(tempDir.absolutePath, Channel(Channel.UNLIMITED), executable)

    @Test
    fun `getConfig returns the base directory`() {
        assertEquals(tempDir.absolutePath, service().getConfig())
    }

    @Test
    fun `downloads list starts empty and unknown ids are null`() {
        val service = service()
        assertTrue(service.getAllDownloads().isEmpty())
        assertNull(service.getDownload("missing"))
    }

    @Test
    fun `addDownload stores the request fields and emits an initial update`() = runBlocking {
        val service = service()
        val download = service.addDownload(
            DownloadRequest("https://example.com/v", "sub", "mp4", "720"),
        )

        assertEquals("https://example.com/v", download.url)
        assertEquals("sub", download.targetDirectory)
        assertEquals("mp4", download.format)
        assertEquals("720", download.quality)
        assertEquals(DownloadStatus.PENDING, download.status)
        assertEquals(download.id, service.getDownload(download.id)?.id)
        assertEquals(download.id, service.updateChannel.receive().id)
    }

    @Test
    fun `downloads are sorted newest first`() = runBlocking {
        val service = service()
        val first = service.addDownload(DownloadRequest(url = "https://example.com/1"))
        delay(10)
        val second = service.addDownload(DownloadRequest(url = "https://example.com/2"))

        assertEquals(listOf(second.id, first.id), service.getAllDownloads().map { it.id })
    }

    @Test
    fun `a missing yt-dlp binary marks the download as failed`() = runBlocking<Unit> {
        val service = service()
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        val failed = awaitStatus(service, download.id) { it == DownloadStatus.FAILED }
        assertNotNull(failed.errorMessage)
        assertNotNull(failed.completedAt)
    }

    @Test
    fun `buildYtDlpCommand emits the structured progress template`() = runBlocking {
        val script = fakeYtDlp(
            tempDir,
            "printf '%s\\n' \"$@\" > args.txt\necho '[download] Destination: out.mp4'\nexit 0"
        )
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }

        val args = readArgs()
        assertTrue(args.contains("--newline"))
        assertTrue(args.contains("--progress"))
        val idx = args.indexOf("--progress-template")
        assertEquals("download:ytm-progress:%(progress._percent_str)s|%(progress._speed_str)s|%(progress._eta_str)s", args[idx + 1])
        assertEquals("20", args[args.indexOf("--retries") + 1])
        assertEquals("20", args[args.indexOf("--fragment-retries") + 1])
        assertEquals("5", args[args.indexOf("--extractor-retries") + 1])
    }

    @Test
    fun `retryDownload re-queues a failed download and resets its state`() = runBlocking<Unit> {
        val script = fakeYtDlp(
            tempDir,
            """
            count=0
            if [ -f attempt ]; then count=${'$'}(cat attempt); fi
            count=${'$'}((count + 1))
            echo "${'$'}count" > attempt
            if [ "${'$'}count" -eq 1 ]; then
              echo 'ytm-progress: 50.0%|2.0MiB/s|00:10'
              echo 'ERROR: first attempt failed'
              exit 1
            fi
            echo '[download] Destination: out.mp4'
            exit 0
            """.trimIndent(),
        )
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        val failed = awaitStatus(service, download.id) { it == DownloadStatus.FAILED }
        assertTrue(failed.errorMessage!!.contains("first attempt failed"))
        assertEquals(50.0, failed.progress)
        assertEquals("2.0MiB/s", failed.speed)
        assertEquals("00:10", failed.eta)
        assertNotNull(failed.startedAt)
        assertNotNull(failed.completedAt)

        // Drain the updates emitted before the retry so the PENDING update can be asserted.
        while (service.updateChannel.tryReceive().isSuccess) { /* drain */ }

        val retried = assertNotNull(service.retryDownload(download.id))
        assertEquals(DownloadStatus.PENDING, retried.status)
        assertEquals(download.id, retried.id)
        assertEquals(download.url, retried.url)
        assertNull(retried.errorMessage)
        assertEquals(0.0, retried.progress)
        assertNull(retried.speed)
        assertNull(retried.eta)
        assertNull(retried.filename)
        assertNull(retried.fileSize)
        assertNull(retried.startedAt)
        assertNull(retried.completedAt)

        val emitted = service.updateChannel.receive()
        assertEquals(DownloadStatus.PENDING, emitted.status)
        assertNull(emitted.errorMessage)

        val completed = awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }
        assertEquals("out.mp4", completed.filename)
        assertEquals(100.0, completed.progress)
        assertNull(completed.errorMessage)
    }

    @Test
    fun `retryDownload refuses downloads that are not failed`() = runBlocking<Unit> {
        val script = fakeYtDlp(tempDir, "sleep 30\nexit 0")
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        awaitStatus(service, download.id) { it == DownloadStatus.DOWNLOADING }
        assertNull(service.retryDownload(download.id))

        service.cancelDownload(download.id)
    }

    @Test
    fun `retryDownload refuses completed downloads`() = runBlocking<Unit> {
        val script = fakeYtDlp(tempDir, "echo '[download] Destination: out.mp4'\nexit 0")
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }
        assertNull(service.retryDownload(download.id))
    }

    @Test
    fun `retryDownload refuses cancelled downloads`() = runBlocking<Unit> {
        val script = fakeYtDlp(tempDir, "sleep 30\nexit 0")
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        awaitStatus(service, download.id) { it == DownloadStatus.DOWNLOADING }
        assertTrue(service.cancelDownload(download.id))
        awaitStatus(service, download.id) { it == DownloadStatus.CANCELLED }
        assertNull(service.retryDownload(download.id))
    }

    @Test
    fun `concurrent retries only re-queue the download once`() = runBlocking<Unit> {
        val script = fakeYtDlp(
            tempDir,
            """
            if [ -f attempt ]; then
              sleep 0.5
              echo '[download] Destination: out.mp4'
              exit 0
            fi
            touch attempt
            echo 'ERROR: first attempt failed'
            exit 1
            """.trimIndent(),
        )
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))
        awaitStatus(service, download.id) { it == DownloadStatus.FAILED }

        val results = listOf(
            async(Dispatchers.Default) { service.retryDownload(download.id) },
            async(Dispatchers.Default) { service.retryDownload(download.id) },
        ).awaitAll()

        assertEquals(1, results.count { it != null })
        awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }
    }

    @Test
    fun `retryDownload returns null for an unknown download`() = runBlocking {
        assertNull(service().retryDownload("missing"))
    }

    @Test
    fun `intermediate progress updates are emitted during download`() = runBlocking<Unit> {
        val script = fakeYtDlp(
            tempDir,
            """
            echo 'ytm-progress: 10.0%|1.0MiB/s|00:30'
            sleep 0.2
            echo 'ytm-progress: 55.5%|2.0MiB/s|00:10'
            sleep 0.2
            echo '[download] Destination: ${tempDir.absolutePath}/video.mp4'
            exit 0
            """.trimIndent(),
        )
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        val seen = mutableListOf<DownloadInfo>()
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val info = service.getDownload(download.id)
            if (info != null) seen += info
            if (info?.status == DownloadStatus.COMPLETED) break
            delay(25)
        }

        assertTrue(seen.any { it.status == DownloadStatus.DOWNLOADING && it.progress == 10.0 && it.speed == "1.0MiB/s" && it.eta == "00:30" })
        assertTrue(seen.any { it.status == DownloadStatus.DOWNLOADING && it.progress == 55.5 && it.speed == "2.0MiB/s" && it.eta == "00:10" })
        assertEquals(DownloadStatus.COMPLETED, seen.last().status)
    }

    @Test
    fun `N A progress fields do not overwrite speed and eta with placeholders`() = runBlocking<Unit> {
        val script = fakeYtDlp(
            tempDir,
            """
            echo 'ytm-progress:  25.0%|     N/A|N/A'
            sleep 0.2
            echo '[download] Destination: ${tempDir.absolutePath}/video.mp4'
            exit 0
            """.trimIndent(),
        )
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        val seen = mutableListOf<DownloadInfo>()
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            service.getDownload(download.id)?.let { seen += it }
            if (seen.lastOrNull()?.status == DownloadStatus.COMPLETED) break
            delay(25)
        }

        assertTrue(seen.any { it.progress == 25.0 && it.speed == null && it.eta == null })
        assertEquals(DownloadStatus.COMPLETED, seen.last().status)
    }

    @Test
    fun `a successful run is parsed and completed`() = runBlocking<Unit> {
        val script = fakeYtDlp(
            tempDir,
            """
            echo 'ytm-progress: 10.0%|1.0MiB/s|00:30'
            echo '[download]  50.0% of 10MiB at 1.5K/s ETA 00:05'
            echo 'unrelated noise'
            echo 'ytm-progress: abc%|1.0MiB/s|00:30'
            echo 'ytm-progress: too-short'
            echo '[download] Destination: ${tempDir.absolutePath}/video.mp4'
            exit 0
            """.trimIndent(),
        )
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        val completed = awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }
        assertEquals("${tempDir.absolutePath}/video.mp4", completed.filename)
        assertEquals(100.0, completed.progress)
        assertNotNull(completed.startedAt)
        assertNotNull(completed.completedAt)
    }

    @Test
    fun `a failing run is reported as failed with the output`() = runBlocking {
        val script = fakeYtDlp(tempDir, "echo 'ERROR: something went wrong'\nexit 3")
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        val failed = awaitStatus(service, download.id) { it == DownloadStatus.FAILED }
        assertEquals("yt-dlp exited with code 3: ERROR: something went wrong\n", failed.errorMessage)
    }

    @Test
    fun `format quality and a relative target directory are applied`() = runBlocking {
        val script = fakeYtDlp(tempDir, "echo '[download] Destination: out.mp4'\nexit 0")
        val service = service(script)
        val download = service.addDownload(
            DownloadRequest("https://example.com/v", "sub", "mp4", "720"),
        )

        awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }
        assertTrue(File(tempDir, "sub").isDirectory)
    }

    @Test
    fun `a blank target directory falls back to the base directory`() = runBlocking {
        val script = fakeYtDlp(tempDir, "exit 0")
        val service = service(script)
        val download = service.addDownload(DownloadRequest("https://example.com/v", "   "))

        val completed = awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }
        // No "Destination:" line was printed, so the filename falls back to "unknown".
        assertEquals("unknown", completed.filename)
    }

    @Test
    fun `cancelDownload returns false for an unknown download`() {
        assertFalse(service().cancelDownload("missing"))
    }

    @Test
    fun `cancelDownload stops a running download`() = runBlocking {
        val script = fakeYtDlp(tempDir, "sleep 30\nexit 0")
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        awaitStatus(service, download.id) { it == DownloadStatus.DOWNLOADING }

        var cancelled = false
        val deadline = System.currentTimeMillis() + 10_000
        while (!cancelled && System.currentTimeMillis() < deadline) {
            cancelled = service.cancelDownload(download.id)
            if (!cancelled) delay(20)
        }
        assertTrue(cancelled, "expected the running process to be cancelled")
    }

    private fun readArgs(dir: File = tempDir): List<String> =
        File(dir, "args.txt").readLines().filter { it.isNotEmpty() }

    @Test
    fun `default pattern includes --restrict-filenames and the default output template`() = runBlocking {
        val script = fakeYtDlp(
            tempDir,
            "printf '%s\\n' \"$@\" > args.txt\necho '[download] Destination: out.mp4'\nexit 0"
        )
        val service = service(script)
        val download = service.addDownload(DownloadRequest(url = "https://example.com/v"))

        awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }

        val args = readArgs()
        assertTrue(args.contains("--restrict-filenames"))
        val outputIdx = args.indexOf("--output")
        assertEquals("%(title)s [%(id)s].%(ext)s", args[outputIdx + 1])
    }

    @Test
    fun `custom pattern without ext appends %(ext)s and omits --restrict-filenames`() = runBlocking {
        val script = fakeYtDlp(
            tempDir,
            "printf '%s\\n' \"$@\" > args.txt\necho '[download] Destination: out.mp4'\nexit 0"
        )
        val service = service(script)
        val download = service.addDownload(
            DownloadRequest(url = "https://example.com/v", filenamePattern = "%(id)s %(title)s")
        )

        awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }

        val args = readArgs()
        assertFalse(args.contains("--restrict-filenames"))
        val outputIdx = args.indexOf("--output")
        assertEquals("%(id)s %(title)s.%(ext)s", args[outputIdx + 1])
    }

    @Test
    fun `custom pattern with ext and whitespace trims and keeps ext`() = runBlocking {
        val script = fakeYtDlp(
            tempDir,
            "printf '%s\\n' \"$@\" > args.txt\necho '[download] Destination: out.mp4'\nexit 0"
        )
        val service = service(script)
        val download = service.addDownload(
            DownloadRequest(
                url = "https://example.com/v",
                filenamePattern = "  %(upload_date>%Y-%m-%d)s %(title)s.%(ext)s  "
            )
        )

        awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }

        val args = readArgs()
        assertFalse(args.contains("--restrict-filenames"))
        val outputIdx = args.indexOf("--output")
        assertEquals("%(upload_date>%Y-%m-%d)s %(title)s.%(ext)s", args[outputIdx + 1])
    }

    @Test
    fun `blank custom pattern falls back to the default`() = runBlocking {
        val script = fakeYtDlp(
            tempDir,
            "printf '%s\\n' \"$@\" > args.txt\necho '[download] Destination: out.mp4'\nexit 0"
        )
        val service = service(script)
        val download = service.addDownload(
            DownloadRequest(url = "https://example.com/v", filenamePattern = "   ")
        )

        awaitStatus(service, download.id) { it == DownloadStatus.COMPLETED }

        val args = readArgs()
        assertTrue(args.contains("--restrict-filenames"))
        val outputIdx = args.indexOf("--output")
        assertEquals("%(title)s [%(id)s].%(ext)s", args[outputIdx + 1])
    }
}
