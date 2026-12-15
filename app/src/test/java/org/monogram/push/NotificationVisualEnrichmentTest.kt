package org.monogram.push

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationVisualEnrichmentTest {
    @Test
    fun thumbnailPostsWhileAvatarIsStillWaitingAndSurvivesLateAvatar() = runTest {
        val avatar = CompletableDeferred<File?>()
        val thumbnail = CompletableDeferred<File?>()
        val posts = mutableListOf<Pair<File?, File?>>()
        val enrichment = launch { awaitNotificationVisuals(avatar, thumbnail) { a, t -> posts.add(a to t) } }
        thumbnail.complete(File("thumbnail"))
        runCurrent()
        advanceTimeBy(351)
        runCurrent()

        assertEquals(listOf(null to File("thumbnail")), posts)
        assertFalse(avatar.isCompleted)
        avatar.complete(File("avatar"))
        enrichment.join()
        assertEquals(listOf(null to File("thumbnail"), File("avatar") to File("thumbnail")), posts)
    }

    @Test
    fun nearbyVisualsCoalesceIntoOnePost() = runTest {
        val avatar = CompletableDeferred<File?>()
        val thumbnail = CompletableDeferred<File?>()
        val posts = mutableListOf<Pair<File?, File?>>()
        val enrichment = launch { awaitNotificationVisuals(avatar, thumbnail) { a, t -> posts.add(a to t) } }
        avatar.complete(File("avatar"))
        runCurrent()
        advanceTimeBy(100)
        thumbnail.complete(File("thumbnail"))
        enrichment.join()
        assertEquals(listOf(File("avatar") to File("thumbnail")), posts)
    }

    @Test
    fun avatarPostsBeforeSlowThumbnailAndSurvivesLateThumbnail() = runTest {
        val avatar = CompletableDeferred<File?>(File("avatar"))
        val thumbnail = CompletableDeferred<File?>()
        val posts = mutableListOf<Pair<File?, File?>>()
        val enrichment = launch { awaitNotificationVisuals(avatar, thumbnail) { a, t -> posts.add(a to t) } }
        runCurrent()
        advanceTimeBy(351)
        runCurrent()
        assertEquals(listOf(File("avatar") to null), posts)
        thumbnail.complete(File("thumbnail"))
        enrichment.join()
        assertEquals(listOf(File("avatar") to null, File("avatar") to File("thumbnail")), posts)
    }

    @Test
    fun unavailableVisualsDoNotPostAndCallerCancellationCancelsWaiting() = runTest {
        awaitNotificationVisuals(CompletableDeferred<File?>().apply { complete(null) }, null) { _, _ -> error("no visual") }
        val avatar = CompletableDeferred<File?>()
        val thumbnail = CompletableDeferred<File?>()
        val enrichment = launch { awaitNotificationVisuals(avatar, thumbnail) { _, _ -> error("cancelled") } }
        runCurrent()
        enrichment.cancel()
        enrichment.join()
        avatar.complete(File("avatar"))
        thumbnail.complete(File("thumbnail"))
        runCurrent()
    }
}
