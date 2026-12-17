package org.monogram.feature.settings

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.lang.reflect.Proxy
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.monogram.core.common.Outcome
import org.monogram.core.models.Wallpaper
import org.monogram.core.models.WallpaperCatalog
import org.monogram.network.bridge.MtprotoClient

@RunWith(AndroidJUnit4::class)
class WallpaperRepositoryTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val wallpaper = Wallpaper(
        id = 9007199254740993L,
        accessHash = Long.MIN_VALUE,
        slug = "A/B \"quoted\"\\\b\u000c\n\r\t\u0001 Привет \u2028\u2029",
        pattern = true,
        dark = false,
        mimeType = "application/x-tgwallpattern",
        documentId = null,
        colors = listOf(0, 0xabcdef, Int.MIN_VALUE, Int.MAX_VALUE),
        intensity = null,
        rotation = 270,
        blur = false,
        motion = true,
    )
    private val photo = wallpaper.copy(
        id = Long.MAX_VALUE,
        accessHash = 9007199254740995L,
        slug = "photo",
        pattern = false,
        dark = true,
        mimeType = "image/jpeg",
        documentId = 9007199254740997L,
        colors = emptyList(),
        intensity = -100,
        rotation = 0,
        blur = true,
        motion = false,
    )
    private val catalog = WallpaperCatalog(Long.MAX_VALUE, false, listOf(wallpaper, photo))

    @Test
    fun readsLegacyCatalogAndIgnoresUnknownKeys() = runBlocking {
        val directory = temporary.newFolder()
        val legacy = legacyCatalog(catalog).put("future", JSONObject().put("value", 1))
        legacy.getJSONArray("wallpapers").getJSONObject(0).put("future", JSONArray().put(true))
        File(directory, "catalog.json").writeText(legacy.toString())

        assertEquals(catalog, repository(directory).cachedCatalog())
    }

    @Test
    fun missingNullableFieldsStillReadAsNull() = runBlocking {
        val directory = temporary.newFolder()
        val expected = catalog.copy(wallpapers = listOf(wallpaper))
        val legacy = legacyCatalog(expected)
        legacy.getJSONArray("wallpapers").getJSONObject(0).apply {
            remove("document")
            remove("intensity")
        }
        File(directory, "catalog.json").writeText(legacy.toString())

        assertEquals(expected, repository(directory).cachedCatalog())
    }

    @Test
    fun refreshWritesExistingSchemaWithExplicitNullsAndRoundTrips() = runBlocking {
        val directory = temporary.newFolder()
        File(directory, "catalog.json").writeText(legacyCatalog(WallpaperCatalog(42, false, emptyList())).toString())
        val result = Outcome.Ok(catalog)
        val subject = repository(directory, result, expectedHash = 42L)

        assertSame(result, subject.refresh(42L))

        val raw = File(directory, "catalog.json").readText()
        assertEquals(Json.parseToJsonElement(legacyCatalog(catalog).toString()), Json.parseToJsonElement(raw))
        assertEquals(catalog, repository(directory).cachedCatalog())
        assertFalse(File(directory, "catalog.tmp").exists())
    }

    @Test
    fun emptyCatalogRoundTrips() = runBlocking {
        val directory = temporary.newFolder()
        val empty = WallpaperCatalog(0, false, emptyList())

        repository(directory, Outcome.Ok(empty)).refresh(0)

        assertEquals("{\"hash\":0,\"wallpapers\":[]}", File(directory, "catalog.json").readText())
        assertEquals(empty, repository(directory).cachedCatalog())
    }

    @Test
    fun missingOrMalformedCatalogIsACacheMissWithoutDeletingIt() = runBlocking {
        val directory = temporary.newFolder()
        val repository = repository(directory)
        val file = File(directory, "catalog.json")
        assertNull(repository.cachedCatalog())

        val invalid = listOf(
            "",
            "{",
            "[]",
            legacyCatalog(catalog).apply { remove("hash") }.toString(),
            legacyCatalog(catalog).apply { remove("wallpapers") }.toString(),
            JSONObject().put("hash", 1).put("wallpapers", JSONArray()
                .put(legacyWallpaper(wallpaper)).put(JSONObject().put("id", 2))).toString(),
        )
        for (raw in invalid) {
            file.writeText(raw)
            assertNull(repository.cachedCatalog())
            assertEquals(raw, file.readText())
        }
    }

    @Test
    fun catalogSizeLimitIsTwoMiBInBytesAndInclusive() = runBlocking {
        val directory = temporary.newFolder()
        val file = File(directory, "catalog.json")
        val repository = repository(directory)
        val raw = legacyCatalog(catalog).toString().toByteArray(Charsets.UTF_8)
        val limit = 2 * 1024 * 1024
        file.writeBytes(raw + ByteArray(limit - raw.size) { ' '.code.toByte() })

        assertEquals(limit.toLong(), file.length())
        assertEquals(catalog, repository.cachedCatalog())

        file.appendText(" ")
        assertNull(repository.cachedCatalog())
        assertEquals(limit + 1L, file.length())
    }

    @Test
    fun notModifiedAndNetworkFailureKeepLastGoodCatalogBytes() = runBlocking {
        val directory = temporary.newFolder()
        val file = File(directory, "catalog.json")
        val original = legacyCatalog(catalog).toString().toByteArray(Charsets.UTF_8)
        file.writeBytes(original)

        val results = listOf(
            Outcome.Ok(WallpaperCatalog(7, true, emptyList())),
            Outcome.Err("offline"),
        )
        for (result in results) {
            assertSame(result, repository(directory, result, catalog.hash).refresh(catalog.hash))
            assertArrayEquals(original, file.readBytes())
            assertEquals(catalog, repository(directory).cachedCatalog())
            assertFalse(File(directory, "catalog.tmp").exists())
        }
    }

    @Test
    fun diskWriteFailureReturnsFetchedCatalogAndKeepsLastGoodCache() = runBlocking {
        val directory = temporary.newFolder()
        val file = File(directory, "catalog.json")
        val original = legacyCatalog(catalog).toString().toByteArray(Charsets.UTF_8)
        file.writeBytes(original)
        assertTrue(File(directory, "catalog.tmp").mkdir())
        val fetched = Outcome.Ok(catalog.copy(hash = 9, wallpapers = emptyList()))

        assertSame(fetched, repository(directory, fetched, catalog.hash).refresh(catalog.hash))

        assertArrayEquals(original, file.readBytes())
        assertEquals(catalog, repository(directory).cachedCatalog())
        assertFalse(File(directory, "catalog.tmp").exists())
    }

    @Test
    fun previewReusesLegacyKeyIncludingAndroidJsonEscaping() = runBlocking {
        val directory = temporary.newFolder()
        for (wallpaper in catalog.wallpapers) {
            val legacy = legacyWallpaper(wallpaper).toString()
            assertTrue(legacy.contains("\\/"))
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(legacy.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            val image = File(directory, "$digest.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }

            assertEquals(Outcome.Ok(image), repository(directory).preview(wallpaper))

            assertArrayEquals(byteArrayOf(1, 2, 3), image.readBytes())
            assertFalse(File(directory, "$digest.document").exists())
        }
    }

    private fun repository(
        directory: File,
        result: Outcome<WallpaperCatalog>? = null,
        expectedHash: Long = 0,
    ): WallpaperRepository {
        val client = Proxy.newProxyInstance(
            MtprotoClient::class.java.classLoader,
            arrayOf(MtprotoClient::class.java),
        ) { _, method, args ->
            check(method.name == "getWallpapers") { "Unexpected call: ${method.name}" }
            assertEquals(expectedHash, args!![0])
            checkNotNull(result)
        } as MtprotoClient
        return WallpaperRepository(directory, client)
    }

    private fun legacyCatalog(catalog: WallpaperCatalog) = JSONObject()
        .put("hash", catalog.hash)
        .put("wallpapers", JSONArray(catalog.wallpapers.map(::legacyWallpaper)))

    private fun legacyWallpaper(w: Wallpaper) = JSONObject()
        .put("id", w.id).put("hash", w.accessHash).put("slug", w.slug)
        .put("pattern", w.pattern).put("dark", w.dark).put("mime", w.mimeType)
        .put("document", w.documentId ?: JSONObject.NULL).put("colors", JSONArray(w.colors))
        .put("intensity", w.intensity ?: JSONObject.NULL).put("rotation", w.rotation)
        .put("blur", w.blur).put("motion", w.motion)
}
