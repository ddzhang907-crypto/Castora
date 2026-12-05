package app.castora.receiver.design

import android.app.ActivityManager
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.res.stringResource
import app.castora.receiver.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ReceiverArtwork(modifier: Modifier = Modifier) {
    val resources = LocalResources.current
    val context = LocalContext.current
    val lowRam =
        remember(context) { context.getSystemService(ActivityManager::class.java).isLowRamDevice }
    BoxWithConstraints(modifier) {
        val id =
            if (
                !lowRam &&
                    minOf(constraints.maxWidth.toFloat(), constraints.maxHeight * 1.417f) > 740
            )
                R.drawable.passage_wide
            else R.drawable.passage_compact
        val art by
            produceState<ImageBitmap?>(null, resources, id) {
                value =
                    withContext(Dispatchers.IO) {
                        BitmapFactory.decodeResource(resources, id)?.asImageBitmap()
                    }
            }
        art?.let {
            Image(
                it,
                stringResource(R.string.cast_art),
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        }
    }
}
