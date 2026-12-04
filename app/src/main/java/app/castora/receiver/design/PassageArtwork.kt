package app.castora.receiver.design

import android.app.ActivityManager
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.ScaleFactor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import app.castora.receiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun PassageArtwork(modifier: Modifier = Modifier, closeCrop: Boolean = false) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val lowRam = remember(context) { context.getSystemService(ActivityManager::class.java).isLowRamDevice }
    val edges = if (closeCrop) Modifier.drawWithCache {
        val clear = Passage.background.copy(alpha = 0f)
        val fade = Brush.verticalGradient(0f to Passage.background, .055f to clear, .86f to clear, 1f to Passage.background)
        onDrawWithContent { drawContent(); drawRect(fade) }
    } else Modifier
    BoxWithConstraints(modifier.then(edges), contentAlignment = Alignment.CenterEnd) {
        // Choose by painted pixels. nodpi avoids decoder upscaling on high-density phones.
        val pixels = minOf(constraints.maxWidth.toFloat(), constraints.maxHeight * if (closeCrop) 2.05f else 1.416f)
        val id = if (pixels > 740 && !lowRam) R.drawable.passage_wide else R.drawable.passage_compact
        val art by produceState<ImageBitmap?>(null, resources, id) {
            value = withContext(Dispatchers.IO) {
                BitmapFactory.decodeResource(resources, id)?.asImageBitmap()
            }
        }
        art?.let { Image(it, null, Modifier.fillMaxSize(),
            alignment = if (closeCrop) Alignment.Center else Alignment.CenterEnd,
            contentScale = if (closeCrop) TouchCrop else ContentScale.Fit) }
    }
}

// The outer 15% above and below the sculpture can be cropped on short touch screens.
private object TouchCrop : ContentScale {
    override fun computeScaleFactor(srcSize: Size, dstSize: Size): ScaleFactor {
        val scale = minOf(dstSize.width / srcSize.width, dstSize.height / (srcSize.height * .70f))
        return ScaleFactor(scale, scale)
    }
}
