package com.hyperhalo.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryCapsuleLayoutTest {

    @Test
    fun resolveSpec_singleItemUsesOneByOne() {
        val spec = SecondaryCapsuleLayout.resolveSpec(
            actionCount = 1,
            availableWidthPx = 400,
            minTwoColWidthPx = 220,
            maxSingleColWidthPx = 190,
            maxTwoColWidthPx = 270
        )
        assertEquals(1, spec.columns)
        assertEquals(1, spec.rows)
        assertEquals(190, spec.maxBubbleWidthPx)
    }

    @Test
    fun resolveSpec_twoToFourItemsUseSingleVerticalColumn() {
        for (count in 2..4) {
            val spec = SecondaryCapsuleLayout.resolveSpec(
                actionCount = count,
                availableWidthPx = 400,
                minTwoColWidthPx = 220,
                maxSingleColWidthPx = 190,
                maxTwoColWidthPx = 270
            )
            assertEquals(1, spec.columns)
            assertEquals(count, spec.rows)
            assertEquals(190, spec.maxBubbleWidthPx)
        }
    }

    @Test
    fun resolveSpec_fiveToEightItemsUseTwoColumnGridAndCapAtEight() {
        val spec5 = SecondaryCapsuleLayout.resolveSpec(5, 400, 220, 190, 270)
        assertEquals(2, spec5.columns)
        assertEquals(3, spec5.rows)
        assertEquals(270, spec5.maxBubbleWidthPx)

        val spec8 = SecondaryCapsuleLayout.resolveSpec(8, 400, 220, 190, 270)
        assertEquals(2, spec8.columns)
        assertEquals(4, spec8.rows)

        val spec12 = SecondaryCapsuleLayout.resolveSpec(12, 400, 220, 190, 270)
        assertEquals(2, spec12.columns)
        assertEquals(4, spec12.rows)
    }

    @Test
    fun resolveSpec_narrowAvailableWidthFallsBackToOneColumnAndClampsWidth() {
        val spec = SecondaryCapsuleLayout.resolveSpec(
            actionCount = 6,
            availableWidthPx = 180,
            minTwoColWidthPx = 220,
            maxSingleColWidthPx = 190,
            maxTwoColWidthPx = 270
        )
        assertEquals(1, spec.columns)
        assertEquals(6, spec.rows)
        assertTrue(spec.maxBubbleWidthPx <= 180)
    }

    @Test
    fun findNearestChipIndex_handles2DGridGapsAndEmptyList() {
        assertEquals(-1, SecondaryCapsuleLayout.findNearestChipIndex(10f, 10f, emptyList()))

        val rects = listOf(
            SecondaryCapsuleLayout.RectBounds(10, 10, 100, 50),
            SecondaryCapsuleLayout.RectBounds(110, 10, 200, 50),
            SecondaryCapsuleLayout.RectBounds(10, 60, 100, 100),
            SecondaryCapsuleLayout.RectBounds(110, 60, 200, 100)
        )

        assertEquals(0, SecondaryCapsuleLayout.findNearestChipIndex(50f, 30f, rects))
        assertEquals(1, SecondaryCapsuleLayout.findNearestChipIndex(150f, 25f, rects))
        assertEquals(2, SecondaryCapsuleLayout.findNearestChipIndex(40f, 80f, rects))
        assertEquals(3, SecondaryCapsuleLayout.findNearestChipIndex(190f, 95f, rects))
        // Slightly past the bottom-right margin selects bottom-right chip
        assertEquals(3, SecondaryCapsuleLayout.findNearestChipIndex(215f, 115f, rects))
        // In horizontal gap between row 0 col 0 and col 1, closer to col 1
        assertEquals(1, SecondaryCapsuleLayout.findNearestChipIndex(107f, 30f, rects))
        // In vertical gap between row 0 col 0 and row 1 col 0, closer to row 1
        assertEquals(2, SecondaryCapsuleLayout.findNearestChipIndex(50f, 58f, rects))
    }
}
