package org.monogram.feature.dialog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.monogram.core.models.SavedGif
import org.monogram.core.models.StickerPack

class PickerCacheTest {
    @Test
    fun catalogRoundtripKeepsHashAndPreviewIds() {
        val pack = StickerPack(
            id = 9L,
            title = "Cats",
            shortName = "cats",
            count = 3,
            isEmoji = false,
            previewDocumentIds = listOf(42L, 43L),
            accessHash = 11L,
        )
        val raw = PickerDisk.encodeCatalog(StickerCatalogSnapshot(99L, listOf(pack)))
        val decoded = PickerDisk.decodeCatalog(raw)
        assertEquals(99L, decoded.hash)
        assertEquals(9L, decoded.sets.single().id)
        assertEquals(11L, decoded.sets.single().accessHash)
        assertEquals(listOf(42L, 43L), decoded.sets.single().previewDocumentIds)
    }

    @Test
    fun gifsRoundtripKeepsThumbKeys() {
        val raw = PickerDisk.encodeGifs(
            listOf(
                SavedGif(documentId = 11L, cacheKey = "doc:11", thumbCacheKey = "doc:11:thumb"),
                SavedGif(documentId = 12L, cacheKey = "gif:12"),
            ),
        )
        val decoded = PickerDisk.decodeGifs(raw)
        assertEquals(11L, decoded[0].documentId)
        assertEquals("doc:11:thumb", decoded[0].thumbCacheKey)
        assertEquals(12L, decoded[1].documentId)
        assertNull(decoded[1].thumbCacheKey)
    }

    @Test
    fun catalogWriterKeepsSchemaNumbersDefaultsAndEscaping() {
        val packs = listOf(
            StickerPack(
                id = Long.MAX_VALUE,
                title = "\"\\\n\r\t\b\u000C\u0000😺",
                shortName = "cats/猫",
                count = Int.MIN_VALUE,
                isEmoji = true,
                previewDocumentIds = listOf(Long.MIN_VALUE, Long.MAX_VALUE),
                accessHash = Long.MIN_VALUE,
            ),
            StickerPack(id = 0L, title = "", shortName = "", count = 0, isEmoji = false),
        )
        val snapshot = StickerCatalogSnapshot(Long.MIN_VALUE, packs)
        val raw = PickerDisk.encodeCatalog(snapshot)

        assertEquals(
            """{"hash":-9223372036854775808,"sets":[{"id":9223372036854775807,"title":"\"\\\n\r\t\b\f\u0000😺","shortName":"cats/猫","count":-2147483648,"isEmoji":true,"accessHash":-9223372036854775808,"previewDocumentIds":[-9223372036854775808,9223372036854775807]},{"id":0,"title":"","shortName":"","count":0,"isEmoji":false,"accessHash":0,"previewDocumentIds":[]}]}""",
            raw,
        )
        assertEquals(snapshot, PickerDisk.decodeCatalog(raw))
        assertEquals("""{"hash":0,"sets":[]}""", PickerDisk.encodeCatalog(StickerCatalogSnapshot(0L, emptyList())))
    }

    @Test
    fun gifsWriterKeepsSchemaNumbersEscapingAndOptionalThumbs() {
        val gifs = listOf(
            SavedGif(Long.MAX_VALUE, "doc:\"\\\n\r\t\b\u000C\u0000猫", "thumb/😺"),
            SavedGif(Long.MIN_VALUE, ""),
            SavedGif(0L, "gif:0", ""),
        )
        val raw = PickerDisk.encodeGifs(gifs)

        assertEquals(
            """{"gifs":[{"documentId":9223372036854775807,"cacheKey":"doc:\"\\\n\r\t\b\f\u0000猫","thumbCacheKey":"thumb/😺"},{"documentId":-9223372036854775808,"cacheKey":""},{"documentId":0,"cacheKey":"gif:0","thumbCacheKey":""}]}""",
            raw,
        )
        assertEquals(gifs.take(2), PickerDisk.decodeGifs(raw).take(2))
        assertNull(PickerDisk.decodeGifs(raw)[2].thumbCacheKey)
        assertEquals("""{"gifs":[]}""", PickerDisk.encodeGifs(emptyList()))
    }

    @Test
    fun readersKeepToleratingMissingUnknownAndMistypedFields() {
        val catalog = PickerDisk.decodeCatalog(
            """{"hash":"wrong","sets":[null,{}, {"id":9,"title":false,"count":3.9,"isEmoji":1,"previewDocumentIds":[42,"43",null],"future":true}],"future":true}""",
        )
        assertEquals(0L, catalog.hash)
        assertEquals(
            listOf(
                StickerPack(0L, "", "", 0, false),
                StickerPack(9L, "", "", 3, false, listOf(42L)),
            ),
            catalog.sets,
        )
        assertEquals(StickerCatalogSnapshot(0L, emptyList()), PickerDisk.decodeCatalog("{}"))
        assertEquals(
            listOf(SavedGif(0L, ""), SavedGif(11L, "gif:11")),
            PickerDisk.decodeGifs(
                """{"gifs":[false,{}, {"documentId":11,"cacheKey":"gif:11","thumbCacheKey":"  ","future":true}],"future":true}""",
            ),
        )
        assertEquals(emptyList<SavedGif>(), PickerDisk.decodeGifs("{}"))
        assertEquals(emptyList<SavedGif>(), PickerDisk.decodeGifs("[]"))
    }
}
