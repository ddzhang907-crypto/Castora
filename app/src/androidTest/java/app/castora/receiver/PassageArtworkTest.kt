package app.castora.receiver

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PassageArtworkTest {
    @Test fun packagedWebpsDecodeAtNativeSizeWithinBudget() {
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        for ((id, width, height) in listOf(
            Triple(R.drawable.passage_compact, 640, 452),
            Triple(R.drawable.passage_wide, 1152, 813),
        )) {
            val times = mutableListOf<Long>()
            var allocated = 0
            repeat(5) {
                val start = SystemClock.elapsedRealtimeNanos()
                val bitmap = requireNotNull(BitmapFactory.decodeResource(resources, id))
                times += (SystemClock.elapsedRealtimeNanos() - start) / 1_000
                try {
                    assertEquals(width, bitmap.width)
                    assertEquals(height, bitmap.height)
                    allocated = bitmap.allocationByteCount
                    assertTrue("Unexpected density expansion: $allocated bytes", allocated <= width * height * 4)
                } finally {
                    bitmap.recycle()
                }
            }
            Log.i("PassageArtworkTest", "${width}x$height bytes=$allocated first_us=${times.first()} median_us=${times.sorted()[2]}")
        }
    }
}
