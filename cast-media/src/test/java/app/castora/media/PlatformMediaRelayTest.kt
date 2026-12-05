package app.castora.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PlatformMediaRelayTest {
    @Test fun byteRangesHaveInclusiveEndsAndRejectInvalidOrMultipleRanges() {
        assertEquals(15L..29L, PlatformMediaRelay.parseRange("bytes=15-29"))
        assertEquals(4096L..Long.MAX_VALUE, PlatformMediaRelay.parseRange("bytes=4096-"))
        for (invalid in listOf("bytes=30-20", "bytes=0-1,10-20", "bytes=99999999999999999999-", "items=0-")) {
            assertNull(invalid, PlatformMediaRelay.parseRange(invalid))
        }
    }

    @Test fun playlistReferencesKeepTheirTypeAndQueryWhenRelayed() {
        val source = listOf("#EXTM3U", "#EXT-X-MEDIA:TYPE=AUDIO,URI=\"audio?id=2\"",
            "#EXT-X-STREAM-INF:BANDWIDTH=2000000", "video/list?token=123",
            "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/1\"", "#EXT-X-MAP:URI=\"init.mp4\"", "../one.ts")
        val expected = listOf("audio?id=2" to true, "video/list?token=123" to true,
            "keys/1" to false, "init.mp4" to false, "../one.ts" to false)
        val calls = mutableListOf<Pair<String, Boolean>>()
        val result = PlatformMediaRelay.rewritePlaylist(source.joinToString("\n")) { uri, nested ->
            calls += uri to nested
            "local/${calls.size}"
        }
        assertEquals(expected, calls)
        assertEquals(listOf("#EXTM3U", "#EXT-X-MEDIA:TYPE=AUDIO,URI=\"local/1\"",
            "#EXT-X-STREAM-INF:BANDWIDTH=2000000", "local/2", "#EXT-X-KEY:METHOD=AES-128,URI=\"local/3\"",
            "#EXT-X-MAP:URI=\"local/4\"", "local/5"), result.lines())
        assertThrows(IllegalArgumentException::class.java) {
            PlatformMediaRelay.rewritePlaylist("<html>") { _, _ -> "unexpected" }
        }
    }
}
