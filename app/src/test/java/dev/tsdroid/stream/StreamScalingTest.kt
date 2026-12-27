package dev.tsdroid.stream

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamScalingTest {
    private val screen16by9 = 16f / 9f

    @Test fun landscapeWidePhonePillarboxes16by9Share() {
        // 20:9 phone in landscape: fit by height, leave bars left and right.
        val size = fittedStreamSize(2400f, 1080f, screen16by9)
        assertEquals(1920f, size.width, 0.01f)
        assertEquals(1080f, size.height, 0.01f)
    }

    @Test fun portraitPhoneLetterboxes16by9Share() {
        val size = fittedStreamSize(1080f, 2400f, screen16by9)
        assertEquals(1080f, size.width, 0.01f)
        assertEquals(607.5f, size.height, 0.01f)
    }

    @Test fun matchingAspectUsesWholeContainer() {
        val size = fittedStreamSize(1920f, 1080f, screen16by9)
        assertEquals(1920f, size.width, 0.01f)
        assertEquals(1080f, size.height, 0.01f)
    }

    @Test fun tallPortraitVideoFitsByHeightInLandscape() {
        val size = fittedStreamSize(2400f, 1080f, 9f / 16f)
        assertEquals(607.5f, size.width, 0.01f)
        assertEquals(1080f, size.height, 0.01f)
    }

    @Test fun unknownAspectFallsBackToContainer() {
        val fit = fittedStreamSize(1080f, 2400f, 0f)
        assertEquals(1080f, fit.width, 0.01f)
        assertEquals(2400f, fit.height, 0.01f)
        val cover = coveredStreamSize(1080f, 2400f, 0f)
        assertEquals(1080f, cover.width, 0.01f)
        assertEquals(2400f, cover.height, 0.01f)
    }

    @Test fun landscapeWidePhoneCovers16by9ShareByCroppingTopAndBottom() {
        val size = coveredStreamSize(2400f, 1080f, screen16by9)
        assertEquals(2400f, size.width, 0.01f)
        assertEquals(1350f, size.height, 0.01f)
    }

    @Test fun portraitPhoneCovers16by9ShareByCroppingSides() {
        val size = coveredStreamSize(1080f, 2400f, screen16by9)
        assertEquals(4266.67f, size.width, 0.01f)
        assertEquals(2400f, size.height, 0.01f)
    }

    @Test fun matchingAspectCoverUsesWholeContainer() {
        val size = coveredStreamSize(1920f, 1080f, screen16by9)
        assertEquals(1920f, size.width, 0.01f)
        assertEquals(1080f, size.height, 0.01f)
    }
}
