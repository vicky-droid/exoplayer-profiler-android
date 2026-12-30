package com.exoplayerprofiler.internal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VstSelectionTest {

    @Test
    fun `a pre-roll frame wins`() {
        assertEquals(VstFirstFrame(800L, VST_SOURCE_PREROLL_FRAME), selectVstFirstFrame(800L, 700L, 30_000L))
    }

    @Test
    fun `a pre-roll without a frame ends at the ad start`() {
        assertEquals(VstFirstFrame(700L, VST_SOURCE_PREROLL_AD_STARTED), selectVstFirstFrame(0L, 700L, 30_000L))
    }

    @Test
    fun `without a pre-roll the content frame is used`() {
        assertEquals(VstFirstFrame(900L, VST_SOURCE_CONTENT_FRAME), selectVstFirstFrame(0L, 0L, 900L))
        assertNull(selectVstFirstFrame(0L, 0L, 0L))
    }

    @Test
    fun `an ad period is the ad, and then no other period is`() {
        assertTrue(isPrerollMedia(isAdPeriod = true, adPeriodsSeen = true, prerollActive = false, playWhenReady = false))
        assertFalse(isPrerollMedia(isAdPeriod = false, adPeriodsSeen = true, prerollActive = true, playWhenReady = true))
    }

    @Test
    fun `content preloaded by a paused player during a pre-roll is not the ad`() {
        assertFalse(isPrerollMedia(isAdPeriod = false, adPeriodsSeen = false, prerollActive = true, playWhenReady = false))
        assertTrue(isPrerollMedia(isAdPeriod = false, adPeriodsSeen = false, prerollActive = true, playWhenReady = true))
        assertFalse(isPrerollMedia(isAdPeriod = false, adPeriodsSeen = false, prerollActive = false, playWhenReady = true))
    }

    @Test
    fun `pre-roll chunks are excluded from the content count`() {
        val chunks = listOf(
            StartupChunk(100L, ad = true, media = false),
            StartupChunk(200L, ad = true, media = true),
            StartupChunk(300L, ad = false, media = true),
            StartupChunk(900L, ad = true, media = true),
            StartupChunk(950L, ad = false, media = true),
            StartupChunk(960L, ad = false, media = false),
            StartupChunk(2_000L, ad = false, media = true),
        )
        assertEquals(
            ChunkSplit(beforeFirstFrame = 3, preroll = 3, content = 3, toPlay = 1 + 1),
            splitStartupChunks(chunks, vstEndMs = 500L, contentStartMs = 1_000L),
        )
    }
}
