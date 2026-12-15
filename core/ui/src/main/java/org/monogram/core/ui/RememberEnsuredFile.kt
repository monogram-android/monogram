package org.monogram.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File

/** Reads a media cache generation at the point of use. */
@Composable
fun rememberCacheGeneration(generation: Flow<Long>?): Long =
    generation?.collectAsState(initial = 0L)?.value ?: 0L

@Composable
fun rememberStrippedPreview(
    identity: Any?,
    load: () -> ByteArray?,
): ByteArray? = rememberStrippedPreview(identity, demand = true, load = load)

@Composable
fun rememberStrippedPreview(
    identity: Any?,
    demand: Boolean,
    load: () -> ByteArray?,
): ByteArray? {
    var cached by remember(identity) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(identity, demand) {
        if (!demand) return@LaunchedEffect
        repeat(8) { attempt ->
            val peeked = withContext(Dispatchers.IO) { load() }?.takeIf { it.isNotEmpty() }
            if (peeked != null) {
                cached = peeked
                return@LaunchedEffect
            }
            if (attempt < 7) delay(250L * (attempt + 1))
        }
    }
    return cached
}

internal suspend fun resolveOrEnsureFile(
    demand: Boolean,
    resolve: () -> File?,
    ensure: suspend () -> File?,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): File? {
    repeat(if (demand) 3 else 1) { attempt ->
        val resolved = withContext(ioDispatcher) { resolve() }
        if (resolved != null) return resolved
        if (!demand) return null
        val fetched = withContext(ioDispatcher) { ensure() }
        if (fetched != null) return fetched
        if (attempt < 2) delay(400L * (attempt + 1))
    }
    return null
}

/**
 * Resolves a local media file, then keeps it in sync when [generation] changes
 * (a download finished elsewhere, e.g. another row or prefetch).
 * [identity] must include the owning media repository as well as the media key,
 * so switching accounts resets the file and cancels the previous owner's work.
 */
@Composable
fun rememberEnsuredFile(
    generation: Long,
    identity: Any?,
    resolve: () -> File?,
    ensure: suspend () -> File?,
    demand: Boolean = true,
): File? {
    var file by remember(identity) { mutableStateOf<File?>(null) }
    LaunchedEffect(identity, generation, demand) {
        file =
            resolveOrEnsureFile(
                demand = demand,
                resolve = resolve,
                ensure = ensure,
            )
    }
    rememberFileLease(file)
    return file
}
