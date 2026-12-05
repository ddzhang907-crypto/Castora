package app.castora.airplay

import android.content.Context

// The shipping profile advertises video URLs until native mirroring has passed sender testing.
internal fun loadIdentity(@Suppress("UNUSED_PARAMETER") context: Context) =
    InstallationIdentity("") { _, _, _ -> byteArrayOf() }
