package org.monogram

import android.content.Intent
import org.monogram.core.database.SessionMetadataStore

internal object BenchmarkSeed {
    suspend fun prepareForLaunch(
        app: MonogramApp,
        intent: Intent?,
    ) = Unit

    suspend fun isActive(sessionStore: SessionMetadataStore?): Boolean = false
}
