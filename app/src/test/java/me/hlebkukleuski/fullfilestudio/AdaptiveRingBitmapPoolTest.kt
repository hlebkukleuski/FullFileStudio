package me.hlebkukleuski.fullfilestudio

import android.graphics.Bitmap
import me.hlebkukleuski.fullfilestudio.core.engine.AdaptiveRingBitmapPool
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AdaptiveRingBitmapPoolTest {

    @After
    fun tearDown() {
        AdaptiveRingBitmapPool.trimToZero()
    }

    @Test
    fun recycleImmediatelyReleasesBitmapLargerThanMaxPoolBytes() {
        // 2600 x 2600 x 4 = 27,040,000 bytes > 24 MB
        val huge = Bitmap.createBitmap(2600, 2600, Bitmap.Config.ARGB_8888)
        AdaptiveRingBitmapPool.recycle(huge)
        assertTrue("Bitmap exceeding MAX_POOL_BYTES must be recycled immediately", huge.isRecycled)
    }

    @Test
    fun recycleEvictsOldestBitmapsToStayWithin24MbAndReusesRecentOnes() {
        // Each 1600 x 1600 x 4 = 10,240,000 bytes (~9.77 MB): 2 fit (~19.5 MB), 3rd exceeds 24 MB
        val b1 = Bitmap.createBitmap(1600, 1600, Bitmap.Config.ARGB_8888)
        val b2 = Bitmap.createBitmap(1600, 1600, Bitmap.Config.ARGB_8888)
        val b3 = Bitmap.createBitmap(1600, 1600, Bitmap.Config.ARGB_8888)

        AdaptiveRingBitmapPool.recycle(b1)
        AdaptiveRingBitmapPool.recycle(b2)
        assertFalse(b1.isRecycled)
        assertFalse(b2.isRecycled)

        AdaptiveRingBitmapPool.recycle(b3)
        assertTrue("Oldest bitmap must be evicted and recycled when exceeding 24 MB", b1.isRecycled)
        assertFalse(b2.isRecycled)
        assertFalse(b3.isRecycled)

        val reused = AdaptiveRingBitmapPool.obtain(1600, 1600, Bitmap.Config.ARGB_8888)
        assertSame("Most recent bitmap should be reused from pool", b3, reused)
        reused.recycle()
        b2.recycle()
    }
}
