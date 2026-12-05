package com.conamobile.pdfkmp.viewer

import androidx.compose.ui.graphics.ImageBitmap
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Regression for the iOS-only crash in [PdfBitmapCache]. Kotlin/Native's
 * `HashMap.EntryRef` is a live view: reading `entry.value` after
 * `iterator.remove()` throws `ConcurrentModificationException` there, while the
 * JVM keeps the removed node readable. The cache then threw from `put`
 * (eviction) and again from `trim`, so scrolling a long PDF killed the app.
 */
class PdfBitmapCacheIosTest {

    private fun key(index: Int) = PdfPageCacheKey(index, densityBucket = 8, invert = false)

    // 10 x 10 px = 400 bytes in the cache's accounting.
    private fun bitmap() = ImageBitmap(10, 10)

    @Test
    fun putOverBudgetEvictsOldestPagesWithoutThrowing() = runBlocking<Unit> {
        val cache = PdfBitmapCache(budgetBytes = 900L) // room for two bitmaps
        repeat(5) { cache.put(key(it), bitmap()) }

        assertNull(cache.get(key(0)), "oldest page must be evicted")
        assertNull(cache.get(key(2)), "older pages must be evicted")
        assertNotNull(cache.get(key(3)), "recent pages must stay")
        assertNotNull(cache.get(key(4)), "newest page must stay")
    }

    @Test
    fun trimDropsOldestHalfWithoutThrowing() = runBlocking<Unit> {
        val cache = PdfBitmapCache(budgetBytes = 100_000L)
        repeat(4) { cache.put(key(it), bitmap()) }

        cache.trim()

        assertNull(cache.get(key(0)))
        assertNull(cache.get(key(1)))
        assertNotNull(cache.get(key(2)))
        assertNotNull(cache.get(key(3)))
    }
}
