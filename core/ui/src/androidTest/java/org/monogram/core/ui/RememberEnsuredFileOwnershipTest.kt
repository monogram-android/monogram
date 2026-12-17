package org.monogram.core.ui

import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class RememberEnsuredFileOwnershipTest {
    @get:Rule
    val rule = createComposeRule()

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun switchingOwnerWithSameMediaKeyClearsPreviousFileBeforeEnsureFinishes() {
        val firstOwner = Any()
        val secondOwner = Any()
        val firstFile = tmp.newFile("first-account.webp")
        val secondFile = tmp.newFile("second-account.webp")
        var owner by mutableStateOf(firstOwner)
        val secondEnsure = CompletableDeferred<File?>()
        val secondStarted = AtomicBoolean()
        val observed = AtomicReference<File?>()

        rule.setContent {
            val currentOwner = owner
            val file = rememberEnsuredFile(
                generation = 0L,
                identity = currentOwner to "avatar:42",
                resolve = { if (currentOwner === firstOwner) firstFile else null },
                ensure = {
                    secondStarted.set(true)
                    secondEnsure.await()
                },
            )
            SideEffect { observed.set(file) }
        }
        rule.waitUntil { observed.get() == firstFile }

        rule.runOnIdle { owner = secondOwner }
        rule.waitUntil { secondStarted.get() }
        rule.runOnIdle { assertNull(observed.get()) }

        secondEnsure.complete(secondFile)
        rule.waitUntil { observed.get() == secondFile }
        rule.runOnIdle { assertEquals(secondFile, observed.get()) }
    }

    @Test
    fun reenteringCompositionResolvesAgainInsteadOfReusingProcessCachedFile() {
        val owner = Any()
        val firstFile = tmp.newFile("before.webp")
        val secondFile = tmp.newFile("after.webp")
        var visible by mutableStateOf(true)
        var cachedFile = firstFile
        val observed = AtomicReference<File?>()

        rule.setContent {
            if (visible) {
                val file = rememberEnsuredFile(
                    generation = 0L,
                    identity = owner to "avatar:42",
                    resolve = { cachedFile },
                    ensure = { error("unexpected ensure") },
                )
                SideEffect { observed.set(file) }
            }
        }
        rule.waitUntil { observed.get() == firstFile }

        rule.runOnIdle { visible = false }
        rule.waitForIdle()
        rule.runOnIdle {
            cachedFile = secondFile
            visible = true
        }
        rule.waitUntil { observed.get() == secondFile }
        rule.runOnIdle { assertEquals(secondFile, observed.get()) }
    }
}
