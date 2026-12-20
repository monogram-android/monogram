package org.monogram.feature.dialog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.core.models.SavedGif

class GifMosaicTest {
    @Test
    fun rowsKeepOrderAndJustifyMixedAspectRatios() {
        val gifs = listOf(
            SavedGif(1, "a", width = 800, height = 200),
            SavedGif(2, "b", width = 200, height = 400),
            SavedGif(3, "c", width = 0, height = -1),
            SavedGif(4, "d"),
            SavedGif(5, "e"),
        )
        val rows = gifMosaic(gifs, 350f, 110f, 2f, 3)
        assertEquals(gifs, rows.flatMap { it.gifs })
        assertEquals(listOf(0, 2), rows.map { it.start })
        assertEquals(350f, rows[0].widths.sum() + 2f, 0.01f)
        assertEquals(5f, rows[0].widths[0] / rows[0].widths[1], 0.01f)
        assertEquals(110f, rows[1].height, 0.01f)
        assertTrue(rows[1].widths.all { it == 110f })
    }
}
