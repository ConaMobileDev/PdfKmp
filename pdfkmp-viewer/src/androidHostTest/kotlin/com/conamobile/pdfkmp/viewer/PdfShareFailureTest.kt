package com.conamobile.pdfkmp.viewer

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.time.Duration
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The share action runs inside a click handler, so anything it throws takes the
 * host app down. A failed share must be reported with a Toast instead, the way
 * the save action reports a failed save.
 */
@RunWith(RobolectricTestRunner::class)
// compileSdk is ahead of the newest SDK Robolectric emulates on a Java 17 toolchain.
@Config(sdk = [35])
class PdfShareFailureTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val bytes = ByteArray(64 * 1024) { 'x'.code.toByte() }

    /**
     * FileProvider caches the resolved cache path per authority in a static
     * field, while Robolectric gives every test a new data directory.
     */
    @Before
    fun clearFileProviderCache() {
        val cache = FileProvider::class.java.getDeclaredField("sCache").apply { isAccessible = true }
        (cache.get(null) as MutableMap<*, *>).clear()
    }

    @Test
    fun share_writesTheFileAndOpensTheChooser() {
        val application = RuntimeEnvironment.getApplication()

        share(ShareContext())

        assertEquals(Intent.ACTION_CHOOSER, shadowOf(application).nextStartedActivity?.action)
        assertContentEquals(bytes, File(application.cacheDir, "pdfkmp-viewer-share/report.pdf").readBytes())
    }

    @Test
    fun unusableCacheDir_isReportedWithAToast() {
        // A regular file where the directory should be: every attempt to
        // create a file "inside" it fails, on any OS and for any user.
        share(ShareContext(cache = folder.newFile("cache")))

        assertEquals("Couldn't share PDF", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun writeFailingHalfway_leavesNoPartialFile() {
        val cacheDir = folder.newFolder("cache")

        withFileSizeLimit(bytes = 1024) { share(ShareContext(cache = cacheDir)) }

        assertEquals("Couldn't share PDF", ShadowToast.getTextOfLatestToast())
        assertEquals(emptyList(), File(cacheDir, "pdfkmp-viewer-share").list().orEmpty().toList())
    }

    @Test
    fun missingFileProvider_isReportedWithAToast() {
        // No provider is declared for this authority, as when a host's merged
        // manifest drops it: getUriForFile throws IllegalArgumentException.
        share(ShareContext(packageName = "no.such.app"))

        assertEquals("Couldn't share PDF", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun noActivityForTheChooser_isReportedWithAToast() {
        share(ShareContext(startFailure = ActivityNotFoundException("no chooser")))

        assertEquals("Couldn't share PDF", ShadowToast.getTextOfLatestToast())
    }

    /** Obtains the action the way a host does and invokes it, as a click would. */
    private fun share(context: Context) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            lateinit var action: PdfShareAction
            activity.get().setContent {
                CompositionLocalProvider(LocalContext provides context) {
                    action = rememberPdfShareAction()
                }
            }
            shadowOf(Looper.getMainLooper()).idle()

            action(bytes, "report.pdf")
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            activity.pause().stop().destroy()
            // Run Compose's pending frame too. Its main dispatcher outlives this
            // test, and stays stuck for later ones if the frame is dropped.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        }
    }

    private class ShareContext(
        private val cache: File? = null,
        private val startFailure: RuntimeException? = null,
        private val packageName: String? = null,
    ) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = cache ?: super.getCacheDir()
        override fun getPackageName(): String = packageName ?: super.getPackageName()
        override fun startActivity(intent: Intent) {
            startFailure?.let { throw it }
            super.startActivity(intent)
        }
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
