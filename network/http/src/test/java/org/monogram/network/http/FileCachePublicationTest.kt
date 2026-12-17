package org.monogram.network.http

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class FileCachePublicationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun bytePublicationReservesCapacityBeforeWritingOutsideTheLock() {
        val root = tmp.newFolder()
        val writer = BlockingWriter()
        val cache = FileCache(root, maxBytes = 100, writeBytes = writer::write)
        val pool = Executors.newSingleThreadExecutor()
        val publication = pool.submit<File> { cache.put("first", ByteArray(60) { 1 }) }
        try {
            assertTrue(writer.started.await(5, TimeUnit.SECONDS))
            assertEquals(60L, cache.inflightBytes())
            assertEquals(StorageAccounting(0, 0, 0, 60), cache.accounting())
            for (key in listOf("second", "first")) {
                val error = assertThrows(FileCache.AdmissionException::class.java) {
                    cache.put(key, ByteArray(50))
                }
                assertEquals(FileCache.AdmissionFailure.Capacity, error.reason)
            }
            assertNull(cache.get("second"))
            writer.release.countDown()
            assertArrayEquals(ByteArray(60) { 1 }, publication.get(5, TimeUnit.SECONDS).readBytes())
            assertEquals(StorageAccounting(60, 0, 0, 0), cache.accounting())
            assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".part") })
        } finally {
            writer.release.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun bytePublicationReservesPhysicalStorageForConcurrentAdmissions() {
        val root = object : File(tmp.newFolder().absolutePath) {
            override fun getUsableSpace(): Long = FileCache.FREE_SPACE_RESERVE + 100
        }
        val writer = BlockingWriter()
        val cache = FileCache(root, maxBytes = 1024, writeBytes = writer::write)
        val pool = Executors.newSingleThreadExecutor()
        val publication = pool.submit<File> { cache.put("first", ByteArray(60)) }
        try {
            assertTrue(writer.started.await(5, TimeUnit.SECONDS))
            val error = assertThrows(FileCache.AdmissionException::class.java) {
                cache.put("second", ByteArray(50))
            }
            assertEquals(FileCache.AdmissionFailure.Storage, error.reason)
            val reservationError = assertThrows(FileCache.AdmissionException::class.java) {
                cache.reserve("transfer", 50)
            }
            assertEquals(FileCache.AdmissionFailure.Storage, reservationError.reason)
            writer.release.countDown()
            assertEquals(60L, publication.get(5, TimeUnit.SECONDS).length())
            assertEquals(0L, cache.inflightBytes())
        } finally {
            writer.release.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun writtenPublicationBytesAreNotSubtractedFromFreeStorageTwice() {
        val directory = tmp.newFolder()
        val root = object : File(directory.absolutePath) {
            override fun getUsableSpace(): Long =
                FileCache.FREE_SPACE_RESERVE + 100 - directory.listFiles().orEmpty().sumOf { it.length() }
        }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cache = FileCache(root, maxBytes = 100, writeBytes = { file, bytes ->
            file.writeBytes(bytes)
            if (bytes.size == 60) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        })
        val pool = Executors.newSingleThreadExecutor()
        val publication = pool.submit<File> { cache.put("first", ByteArray(60)) }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(40L, cache.put("second", ByteArray(40)).length())
            assertEquals(StorageAccounting(40, 0, 0, 60), cache.accounting())
            release.countDown()
            assertEquals(60L, publication.get(5, TimeUnit.SECONDS).length())
            assertEquals(StorageAccounting(100, 0, 0, 0), cache.accounting())
        } finally {
            release.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun failedByteWriteReleasesItsReservationAndStagingFile() {
        val root = tmp.newFolder()
        var failWrite = true
        val cache = FileCache(root, maxBytes = 100, writeBytes = { file, bytes ->
            file.writeBytes(bytes)
            if (failWrite) throw IOException("write failed")
        })
        assertThrows(IOException::class.java) { cache.put("first", ByteArray(60)) }
        assertEquals(StorageAccounting(0, 0, 0, 0), cache.accounting())
        assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".part") })
        failWrite = false
        assertEquals(100L, cache.put("second", ByteArray(100)).length())
        assertEquals(0L, cache.inflightBytes())
    }

    @Test
    fun failedCommitReleasesTheReservationAndPreservesTheLeasedEntry() {
        val root = tmp.newFolder()
        val seed = FileCache(root)
        seed.put("first", byteArrayOf(7))
        seed.flushIndex()
        val writer = BlockingWriter()
        val cache = FileCache(root, maxBytes = 100, writeBytes = writer::write)
        val pool = Executors.newSingleThreadExecutor()
        val publication = pool.submit<File> { cache.put("first", ByteArray(60)) }
        try {
            assertTrue(writer.started.await(5, TimeUnit.SECONDS))
            checkNotNull(cache.acquire("first")).use { lease ->
                writer.release.countDown()
                val error = assertThrows(ExecutionException::class.java) {
                    publication.get(5, TimeUnit.SECONDS)
                }
                assertEquals(FileCache.AdmissionFailure.InUse, (error.cause as FileCache.AdmissionException).reason)
                assertArrayEquals(byteArrayOf(7), lease.file.readBytes())
                assertEquals(0L, cache.inflightBytes())
                assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".part") })
            }
            assertEquals(100L, cache.put("second", ByteArray(100)).length())
        } finally {
            writer.release.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private class BlockingWriter {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        fun write(file: File, bytes: ByteArray) {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "publication was not released" }
            FileOutputStream(file).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
        }
    }
}
