package com.echo.xcast.realtime.surface

import com.echo.xcast.ui.api.ContentRect
import org.junit.Assert.*
import org.junit.Test

class PortraitBoundsDetectorTest {
    private fun image(left: Int = 330, right: Int = 630, dark: Boolean = false) = List(960) { x ->
        if (!dark && x in left until right) PortraitBoundsDetector.Column(-1, .7f, .001f, .9f)
        else PortraitBoundsDetector.Column(0, .005f, .00001f, .008f)
    }
    @Test fun repeatedPortraitLandscapeChangesRequireFreshEvidence() {
        val detector = PortraitBoundsDetector()
        var at = 0L
        repeat(3) {
            repeat(8) {
                detector.observe(image(), 1920, 1080, at)
                at += 200
                assertEquals(ContentRect.FULL, detector.confirmed)
            }
            detector.observe(image(), 1920, 1080, at)
            at += 200
            val portrait = detector.confirmed
            assertNotEquals(ContentRect.FULL, portrait)
            detector.observe(image(0, 960), 1920, 1080, at)
            at += 200
            assertEquals(portrait, detector.confirmed)
            detector.observe(image(0, 960), 1920, 1080, at)
            at += 200
            assertEquals(ContentRect.FULL, detector.confirmed)
        }
    }
    @Test fun confirmsPortraitOnlyAfterSustainedEdgesAndPreservesDarkFrames() {
        val detector = PortraitBoundsDetector()
        repeat(8) { detector.observe(image(), 1920, 1080, it * 200L) }
        assertEquals(ContentRect.FULL, detector.confirmed)
        detector.observe(image(), 1920, 1080, 1600)
        assertEquals(658f / 1920, detector.confirmed.left, .001f)
        val accepted = detector.confirmed
        repeat(100) { detector.observe(image(dark = true), 1920, 1080, 1800 + it * 200L) }
        assertEquals(accepted, detector.confirmed)
        detector.observe(image(0, 960), 1920, 1080, 22_000)
        assertEquals(accepted, detector.confirmed)
        detector.observe(image(0, 960), 1920, 1080, 22_200)
        assertEquals(ContentRect.FULL, detector.confirmed)
    }
    @Test fun fullBlackAsymmetricNightAndSubtitlesDoNotCreateCrop() {
        for (sample in listOf(image(dark = true), image(120, 450), image().map { it.copy(activeRows = it.activeRows and 15) })) {
            val detector = PortraitBoundsDetector()
            repeat(40) { detector.observe(sample, 1920, 1080, it * 200L) }
            assertEquals(ContentRect.FULL, detector.confirmed)
        }
    }
    @Test fun missingEvidenceAndGenerationResetRequireFreshConfirmation() {
        val detector = PortraitBoundsDetector()
        repeat(8) { detector.observe(image(), 1920, 1080, it * 200L) }
        detector.observe(image(), 1920, 1080, 5000)
        assertEquals(ContentRect.FULL, detector.confirmed)
        repeat(9) { detector.observe(image(), 1920, 1080, 5200 + it * 200L) }
        assertNotEquals(ContentRect.FULL, detector.confirmed)
        detector.reset()
        assertEquals(ContentRect.FULL, detector.confirmed)
    }
    @Test fun sparseLandscapeWatermarkRestoresFullFrameEvenWhenEveryColumnIsDark() {
        val detector = PortraitBoundsDetector()
        repeat(9) { detector.observe(image(), 1920, 1080, it * 200L) }
        val portrait = detector.confirmed
        assertNotEquals(ContentRect.FULL, portrait)
        // Real night capture: zero columns reach eight active rows, but a watermark
        // outside the old crop illuminates 61 columns along a single sampled row.
        val night = image(dark = true).mapIndexed { x, c ->
            if (x in 800..860) c.copy(activeRows = 1 shl 3, mean = .01f, peak = .4f) else c
        }
        repeat(3) { detector.observe(night, 1920, 1080, 1800 + it * 200L) }
        assertEquals(portrait, detector.confirmed)
        detector.observe(night, 1920, 1080, 2400)
        assertEquals(ContentRect.FULL, detector.confirmed)
        repeat(50) { detector.observe(night, 1920, 1080, 2600 + it * 200L) }
        assertEquals(ContentRect.FULL, detector.confirmed)
    }
    @Test fun portraitDetailPageWithDarkVideoInTopThirdStillHasReliableSideEdges() {
        val detector = PortraitBoundsDetector()
        val page = image().map { it.copy(activeRows = it.activeRows and 0x7fffff) }
        repeat(8) { detector.observe(page, 1920, 1080, it * 200L) }
        assertEquals(ContentRect.FULL, detector.confirmed)
        detector.observe(page, 1920, 1080, 1600)
        assertNotEquals(ContentRect.FULL, detector.confirmed)
        detector.reset()
        val shortEdges = image().map { it.copy(activeRows = it.activeRows and 0xffff) }
        repeat(30) { detector.observe(shortEdges, 1920, 1080, it * 200L) }
        assertEquals(ContentRect.FULL, detector.confirmed)
    }
    @Test fun isolatedNoiseAndBriefOutsideFlashesDoNotReleasePortrait() {
        val detector = PortraitBoundsDetector()
        repeat(9) { detector.observe(image(), 1920, 1080, it * 200L) }
        val portrait = detector.confirmed
        val noise = image(dark = true).mapIndexed { x, c ->
            if (x % 20 == 0) c.copy(activeRows = 1, peak = .4f) else c
        }
        repeat(15) { detector.observe(noise, 1920, 1080, 1800 + it * 200L) }
        assertEquals(portrait, detector.confirmed)
        val flash = image(dark = true).mapIndexed { x, c ->
            if (x in 800..860) c.copy(activeRows = 1, peak = .4f) else c
        }
        detector.observe(flash, 1920, 1080, 4800)
        detector.observe(flash, 1920, 1080, 5000)
        detector.observe(image(dark = true), 1920, 1080, 5200)
        detector.observe(flash, 1920, 1080, 5400)
        detector.observe(flash, 1920, 1080, 5600)
        assertEquals(portrait, detector.confirmed)
        detector.observe(flash, 1920, 1080, 6600) // Missing probes also restart confirmation.
        assertEquals(portrait, detector.confirmed)
    }
}
