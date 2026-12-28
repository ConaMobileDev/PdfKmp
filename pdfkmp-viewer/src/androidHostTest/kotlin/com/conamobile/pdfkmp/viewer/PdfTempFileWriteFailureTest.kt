package com.conamobile.pdfkmp.viewer

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Recomposer
import com.conamobile.pdfkmp.viewer.internal.ViewerContextHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The Android renderer copies the document into `cacheDir` before it can hand
 * it to `PdfRenderer`. That write fails when storage is full or the directory
 * is unusable, which must surface as [PdfOpenResult.CannotOpen] rather than as
 * an `IOException` escaping the viewer's coroutine and killing the host app.
 */
@RunWith(RobolectricTestRunner::class)
// compileSdk is ahead of the newest SDK Robolectric emulates on a Java 17 toolchain.
@Config(sdk = [35])
class PdfTempFileWriteFailureTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val bytes = ByteArray(64 * 1024) { 'x'.code.toByte() }

    @After
    fun tearDown() {
        ViewerContextHolder.set(RuntimeEnvironment.getApplication())
    }

    @Test
    fun unusableCacheDir_isReportedAsCannotOpen() {
        // A regular file where the directory should be: every attempt to
        // create a file "inside" it fails, on any OS and for any user.
        val notADirectory = folder.newFile("cache")
        useCacheDir(notADirectory)

        val result = runBlocking { openPdfRenderer(bytes, password = null) }

        assertEquals(PdfOpenResult.CannotOpen, result)
        assertEquals(0L, notADirectory.length())
    }

    @Test
    fun writeFailingHalfway_leavesNoPartialFile() {
        val cacheDir = folder.newFolder("cache")
        useCacheDir(cacheDir)

        val result = withFileSizeLimit(bytes = 1024) {
            runBlocking { openPdfRenderer(bytes, password = null) }
        }

        assertEquals(PdfOpenResult.CannotOpen, result)
        assertEquals(emptyList(), cacheDir.list().orEmpty().toList())
    }

    @Test
    fun viewer_reportsDocumentErrorInsteadOfCrashing() {
        useCacheDir(folder.newFile("cache"))
        var reported: PdfViewerError? = null
        var uncaught: Throwable? = null
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught = error }

        // Not the window's default recomposer: that one uses Compose's process-wide
        // main dispatcher, which stays stuck if an earlier test left a frame
        // pending when Robolectric reset the looper.
        val recomposer = Recomposer(Dispatchers.Main)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            activity.get().setContent(recomposer) {
                PdfViewer(
                    source = PdfSource.of(bytes),
                    showShareButton = false,
                    onDocumentError = { reported = it },
                )
            }
            // The write runs on Dispatchers.IO and resumes on the main looper.
            val deadline = System.nanoTime() + 10_000_000_000L
            while (reported == null && uncaught == null && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }

            assertNull(uncaught, "uncaught exception would crash the host app")
            assertEquals(PdfViewerError.CannotOpen, reported)
        } finally {
            activity.pause().stop().destroy()
            recomposer.cancel()
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    private fun useCacheDir(directory: File) {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = directory
        }
        ViewerContextHolder.set(context)
    }

    /**
     * Runs [block] with this process's maximum file size lowered to [bytes], so
     * a larger write stores the first [bytes] and then throws `IOException`,
     * just like a volume that fills up. Needs `prlimit` (Linux, util-linux);
     * the test is skipped elsewhere.
     */
    private fun <T> withFileSizeLimit(bytes: Long, block: () -> T): T {
        assumeTrue("needs prlimit", File("/usr/bin/prlimit").canExecute())
        val pid = File("/proc/self").canonicalFile.name
        val previous = prlimit("--pid", pid, "--fsize", "--noheadings", "--output", "SOFT")
        // The trailing colon changes the soft limit only, so it can be restored.
        prlimit("--pid", pid, "--fsize=$bytes:")
        try {
            return block()
        } finally {
            prlimit("--pid", pid, "--fsize=$previous:")
        }
    }

    private fun prlimit(vararg arguments: String): String {
        val process = ProcessBuilder(listOf("/usr/bin/prlimit") + arguments)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        check(process.waitFor() == 0) { "prlimit failed: $output" }
        return output
    }
}
