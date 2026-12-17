package org.monogram

import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.test.platform.app.InstrumentationRegistry
import com.arkivanov.decompose.DefaultComponentContext
import com.arkivanov.essenty.lifecycle.LifecycleRegistry
import com.arkivanov.essenty.lifecycle.destroy
import com.arkivanov.essenty.lifecycle.resume
import com.arkivanov.mvikotlin.main.store.DefaultStoreFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.monogram.core.common.Outcome
import org.monogram.core.common.PerfLog
import org.monogram.core.common.telegram.TelegramError
import org.monogram.core.models.ARCHIVE_FOLDER_ID
import org.monogram.core.models.Chat
import org.monogram.core.models.Folder
import org.monogram.core.models.Message
import org.monogram.core.models.NotifyDefaults
import org.monogram.core.models.PeerId
import org.monogram.core.models.isHiddenInternalChat
import org.monogram.core.models.isMigratedServicePlaceholder
import org.monogram.core.ui.DownloadSettings
import org.monogram.feature.chats.ARCHIVE_FOLDER_WIRE_ID
import org.monogram.feature.chats.ChatsComponent
import org.monogram.feature.chats.FolderUnreadBadge
import org.monogram.feature.chats.MAIN_FOLDER_WIRE_ID
import org.monogram.feature.chats.folderChipItems
import org.monogram.feature.chats.folderUnreadBadge
import org.monogram.feature.chats.visibleChats
import org.monogram.network.bridge.BridgedMtprotoClient
import org.monogram.network.bridge.ConnectionStatus
import org.monogram.network.bridge.DialogOffset
import org.monogram.network.bridge.defaultNetworkAvailable
import org.monogram.network.http.MediaFetchKind
import org.monogram.network.http.MediaPriority
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

/**
 * Live netcode measurement harness: read-only calls against the signed-in account
 * on the running emulator, driven by `scripts/perf/netcode-perf.sh`.
 *
 * Never sends or deletes anything, never logs message text. Turn perf logging on
 * before launching the process:
 *
 * ```console
 * adb shell setprop log.tag.monogram.perf DEBUG
 * ```
 */
class NetcodePerfHarnessTest {
    private val tag = PerfLog.TAG

    @Test
    fun measureConnectBreakdown() =
        runBlocking<Unit> {
            val app =
                InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
            uniffi.monogram_mtproto.perfSetEnabled(true)
            try {
                assertTrue("startup services", app.awaitReadyBlocking())
                uniffi.monogram_mtproto.perfSetEnabled(true)
                val client = app.client
                var outcome: Outcome<Unit>? = null
                val elapsed =
                    measure { outcome = withTimeoutOrNull(60_000) { client.connect() } }
                Log.i(tag, "BREAKDOWN connect_ms=$elapsed ok=${outcome is Outcome.Ok}")
                assertTrue("connect failed or timed out", outcome is Outcome.Ok)
                val profileStart = SystemClock.elapsedRealtime()
                val profile = withTimeout(30_000) { checked("get self", client.getProfile(PeerId(0L))) }
                val profileMs = SystemClock.elapsedRealtime() - profileStart
                assertTrue("test account changed during the measurement", profile.isSelf && app.client === client)
                val accounts = app.accountRegistry.all().size
                val sessionBytes =
                    withContext(Dispatchers.IO) {
                        app.accountRegistry
                            .get(profile.id.value)
                            ?.sessionPath
                            ?.length()
                            ?.takeIf { it > 0L }
                    }
                val snapshot = org.json.JSONObject(uniffi.monogram_mtproto.perfSnapshot(true))
                val connectOps = setOf("connect", "pfs.promote_main", "pfs.upload_lane", "pfs.read_lane")
                val ops = snapshot.getJSONArray("ops")
                for (index in 0 until ops.length()) {
                    val op = ops.getJSONObject(index)
                    val name = op.getString("op")
                    if (name in connectOps || name.startsWith("session_save.")) {
                        Log.i(
                            tag,
                            "BREAKDOWN op=$name count=${op.getLong("count")} sum_us=${op.getLong("sum_us")} max_us=${
                                op.getLong(
                                    "max_us",
                                )
                            }",
                        )
                    }
                }
                val gauges = snapshot.getJSONArray("gauges")
                val namesToReport =
                    listOf(
                        "config.tmp_sessions",
                        "config.main_session_allowance",
                        "config.cached_main_session_allowance",
                        "session_save.bytes",
                    )
                val values =
                    buildMap {
                        for (index in 0 until gauges.length()) {
                            val gauge = gauges.getJSONArray(index)
                            put(gauge.getString(0), gauge.getLong(1))
                        }
                    }
                val telemetry = namesToReport.joinToString(" ") { "$it=${values[it] ?: "missing"}" }
                Log.i(
                    tag,
                    "HARNESS step0_connect registered_accounts=$accounts premium=${profile.isPremium} " +
                        "self_profile_ms=$profileMs persisted_session_bytes=${sessionBytes ?: "missing"} $telemetry",
                )
            } finally {
                uniffi.monogram_mtproto.perfSetEnabled(PerfLog.isEnabled())
            }
        }

    @Test
    fun measureNetworkReconnect() =
        runBlocking<Unit> {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            assumeTrue(
                "requires an explicit network outage",
                InstrumentationRegistry.getArguments().getString("liveNetworkReconnect") == "true",
            )
            assertTrue("set log.tag.monogram.perf to INFO for reconnect counters", !PerfLog.isEnabled() && Log.isLoggable(tag, Log.INFO))
            val app = instrumentation.targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitPushReadyBlocking())
            val client = app.client
            val self = withTimeout(60_000L) { checked("get self", client.getProfile(PeerId(0L))) }
            assertTrue("a signed-in account is required", self.isSelf)
            val initiallyOnline = CompletableDeferred<Boolean>()
            val networkReturn =
                async {
                    defaultNetworkAvailable(app)
                        .onEach { initiallyOnline.complete(it) }
                        .dropWhile { it }
                        .first { it }
                    SystemClock.elapsedRealtime()
                }
            assertTrue("fixture needs an online start", withTimeout(10_000L) { initiallyOnline.await() })

            fun count(
                snapshot: org.json.JSONObject,
                name: String,
            ): Long {
                val counters = snapshot.getJSONArray("counters")
                return (0 until counters.length())
                    .asSequence()
                    .map(counters::getJSONArray)
                    .firstOrNull { it.getString(0) == name }
                    ?.getLong(1) ?: 0L
            }

            uniffi.monogram_mtproto.perfSetEnabled(true)
            try {
                Log.i(tag, "HARNESS reconnect_ready")
                withTimeout(60_000L) {
                    client.observeConnectionStatus(app).first { it == ConnectionStatus.WaitingForNetwork }
                }
                val lostAt = SystemClock.elapsedRealtime()
                uniffi.monogram_mtproto.perfSnapshot(true)
                Log.i(tag, "HARNESS reconnect_offline")
                val returnedAt =
                    checkNotNull(withTimeoutOrNull(30_000L) { networkReturn.await() }) {
                        "default network did not return"
                    }
                Log.i(tag, "HARNESS reconnect_online offline_ms=${returnedAt - lostAt}")
                val snapshotAtReturn = org.json.JSONObject(uniffi.monogram_mtproto.perfSnapshot(false))
                val drainsAtReturn = count(snapshotAtReturn, "updates.drain_calls")
                val newDrains =
                    checkNotNull(
                        withTimeoutOrNull(65_000L) {
                            var observed = drainsAtReturn
                            while (observed <= drainsAtReturn) {
                                delay(250)
                                observed =
                                    count(
                                        org.json.JSONObject(uniffi.monogram_mtproto.perfSnapshot(false)),
                                        "updates.drain_calls",
                                    )
                            }
                            observed - drainsAtReturn
                        },
                    ) {
                        "no native update drain started after the network returned"
                    }
                val observedMs = SystemClock.elapsedRealtime() - returnedAt
                val rpcStart = SystemClock.elapsedRealtime()
                val post =
                    withTimeout(30_000L) {
                        checked("get self after reconnect", client.getProfile(PeerId(0L)))
                    }
                assertTrue("the original account must reconnect", app.client === client && post.isSelf && post.id == self.id)
                Log.i(
                    tag,
                    "HARNESS reconnect_result drain_observed_ms=$observedMs new_drains=$newDrains " +
                        "profile_rpc_ms=${SystemClock.elapsedRealtime() - rpcStart} same_account=true",
                )
            } finally {
                networkReturn.cancel()
                uniffi.monogram_mtproto.perfSetEnabled(PerfLog.isEnabled())
            }
        }

    @Test
    fun measureLiveRecoveryWithHistory() =
        runBlocking<Unit> {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            assumeTrue(
                "requires a coordinated offline backlog",
                InstrumentationRegistry.getArguments().getString("liveRecoveryWithHistory") == "true",
            )
            assertEquals("run on the existing owner profile", 0, Process.myUid() / 100_000)
            assertTrue("set log.tag.monogram.perf to INFO", !PerfLog.isEnabled() && Log.isLoggable(tag, Log.INFO))
            val app = instrumentation.targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitPushReadyBlocking())
            val client = app.client
            val self = withTimeout(60_000L) { checked("get self", client.getProfile(PeerId(0L))) }
            check(self.isSelf && app.accountRegistry.all().isNotEmpty())
            val fixture = app.warmup.chats().single { it.title.equals("Monogram Tests", ignoreCase = true) && it.id.value < 0 && !it.left }
            val initial = withTimeout(30_000L) { checked("warm history", client.getHistory(fixture.id, 5)) }
            check(initial.isNotEmpty())
            val activity =
                instrumentation.startActivitySync(
                    Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ) as MainActivity
            try {
                awaitStableNetwork(app, expected = true, stableMs = 1_000L, timeoutMs = 15_000L)
                uniffi.monogram_mtproto.perfSetEnabled(true)
                Log.i(tag, "HARNESS recovery_ready")
                awaitStableNetwork(app, expected = false, stableMs = 2_000L, timeoutMs = 60_000L)
                withTimeoutOrNull(15_000L) {
                    client.observeConnectionStatus(app).first { it == ConnectionStatus.WaitingForNetwork }
                }
                check(!defaultNetworkAvailable(app).first()) { "network flickered back online before offline marker" }
                uniffi.monogram_mtproto.perfSnapshot(true)
                Log.i(tag, "HARNESS recovery_offline")
                awaitStableNetwork(app, expected = true, stableMs = 1_500L, timeoutMs = 180_000L)
                val start = SystemClock.elapsedRealtime()
                Log.i(tag, "HARNESS recovery_online")
                var attempted = 0
                var succeeded = 0
                while (SystemClock.elapsedRealtime() - start < 30_000L && attempted < 55) {
                    attempted++
                    if (withTimeoutOrNull(8_000L) { client.getHistory(fixture.id, 5) } is Outcome.Ok) succeeded++
                    delay(350L)
                }
                check(succeeded > 0 && app.client === client)
                val snapshot = org.json.JSONObject(uniffi.monogram_mtproto.perfSnapshot(true))
                val elapsed = SystemClock.elapsedRealtime() - start
                Log.i(tag, "HARNESS recovery_reads attempts=$attempted ok=$succeeded elapsed_ms=$elapsed")
                val fingerprint =
                    setOf(
                        "updates.difference",
                        "updates.channel_diff",
                        "rpc:getDifference",
                        "rpc:getChannelDifference",
                        "rpc:getHistory",
                        "gate_wait.main.read",
                        "updates.journal.persist",
                    )
                val ops = snapshot.getJSONArray("ops")
                repeat(ops.length()) { index ->
                    val op = ops.getJSONObject(index)
                    val name = op.getString("op")
                    if (name in fingerprint || name.startsWith("updates.global_gap.") || name.startsWith("updates.recovery.")) {
                        Log.i(tag, "HARNESS recovery_op name=$name count=${op.getLong("count")} sum_us=${op.getLong("sum_us")}")
                        val samples = op.getJSONArray("samples")
                        repeat(samples.length()) { sample ->
                            val row = samples.getJSONObject(sample)
                            Log.i(tag, "HARNESS recovery_sample name=$name at_us=${row.getLong("at_us")} us=${row.getLong("us")}")
                        }
                    }
                }
                val counters = snapshot.getJSONArray("counters")
                repeat(counters.length()) { index ->
                    val counter = counters.getJSONArray(index)
                    val name = counter.getString(0)
                    if (name.startsWith("updates.global_gap.") || name == "updates.journal.acknowledged") {
                        Log.i(tag, "HARNESS recovery_counter name=$name count=${counter.getLong(1)}")
                    }
                }
            } finally {
                uniffi.monogram_mtproto.perfSetEnabled(PerfLog.isEnabled())
                withContext(NonCancellable + Dispatchers.Main) { activity.finish() }
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitStableNetwork(
        app: MonogramApp,
        expected: Boolean,
        stableMs: Long,
        timeoutMs: Long,
    ) {
        withTimeout(timeoutMs) {
            defaultNetworkAvailable(app)
                .distinctUntilChanged()
                .transformLatest { available ->
                    if (available == expected) {
                        delay(stableMs)
                        emit(Unit)
                    }
                }.first()
        }
    }

    @Test
    fun measureIdleUpdates() =
        runBlocking<Unit> {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val arguments = InstrumentationRegistry.getArguments()
            assumeTrue("requires an explicit signed-in idle measurement", arguments.getString("liveIdleUpdates") == "true")
            assertTrue(
                "set log.tag.monogram.perf to INFO for a single snapshot per window",
                !PerfLog.isEnabled() && Log.isLoggable(tag, Log.INFO),
            )
            val app = instrumentation.targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitReadyBlocking())
            val client = app.client
            val profile = withTimeout(60_000L) { checked("get self", client.getProfile(PeerId(0L))) }
            assertTrue("the test account must be signed in", profile.isSelf)
            val accounts = app.accountRegistry.all().size
            assertTrue("a registered test account is required", accounts > 0)
            val settleSeconds = arguments.getString("idleForegroundSettleSeconds")?.toLongOrNull() ?: 270L
            require(settleSeconds in 30L..480L)
            val activity =
                instrumentation.startActivitySync(
                    Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ) as MainActivity
            try {
                suspend fun awaitUiState(foreground: Boolean) =
                    withTimeout(20_000L) {
                        while (withContext(Dispatchers.Main) {
                                activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                            } != foreground
                        ) {
                            delay(250)
                        }
                    }

                awaitUiState(foreground = true)
                Log.i(tag, "HARNESS idle_settling seconds=$settleSeconds accounts=$accounts premium=${profile.isPremium}")
                delay(settleSeconds * 1_000L)
                uniffi.monogram_mtproto.perfSetEnabled(true)
                measureIdleWindow("foreground", accounts, activity.lifecycle, foreground = true)

                // An exposed launcher can reopen the app during an unattended measurement.
                val backgroundSurface = arguments.getString("idleBackgroundSurface") ?: "launcher"
                require(backgroundSurface == "launcher" || backgroundSurface == "settings")
                withContext(Dispatchers.Main) {
                    if (backgroundSurface == "settings") {
                        app.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } else {
                        assertTrue("failed to background the test activity", activity.moveTaskToBack(true))
                    }
                }
                awaitUiState(foreground = false)
                delay(5_000L)
                Log.i(tag, "HARNESS idle_background_surface surface=$backgroundSurface")
                measureIdleWindow("background", accounts, activity.lifecycle, foreground = false)
                assertTrue("the active account changed during the run", app.client === client && app.accountRegistry.all().size == accounts)
            } finally {
                uniffi.monogram_mtproto.perfSetEnabled(PerfLog.isEnabled())
                withContext(NonCancellable + Dispatchers.Main) { activity.finish() }
            }
        }

    private suspend fun measureIdleWindow(
        mode: String,
        accounts: Int,
        lifecycle: Lifecycle,
        foreground: Boolean,
    ) {
        val changed = CompletableDeferred<Lifecycle.Event>()
        val interruption = if (foreground) Lifecycle.Event.ON_STOP else Lifecycle.Event.ON_START
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == interruption || event == Lifecycle.Event.ON_DESTROY) changed.complete(event)
            }
        val (raw, elapsedMs) =
            try {
                withContext(Dispatchers.Main) {
                    assertEquals(
                        "activity state before the $mode window",
                        foreground,
                        lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                    )
                    lifecycle.addObserver(observer)
                }
                val start = SystemClock.elapsedRealtime()
                uniffi.monogram_mtproto.perfSnapshot(true)
                Log.i(tag, "HARNESS idle_start mode=$mode window_s=600")
                val event = withTimeoutOrNull(600_000L) { changed.await() }
                val snapshot = uniffi.monogram_mtproto.perfSnapshot(true)
                val elapsed = SystemClock.elapsedRealtime() - start
                withContext(Dispatchers.Main) {
                    check(
                        event == null && !changed.isCompleted &&
                            lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) == foreground,
                    ) { "Activity state changed during the $mode window: $event" }
                }
                snapshot to elapsed
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { lifecycle.removeObserver(observer) }
            }
        val snapshot = org.json.JSONObject(raw)
        val counters = snapshot.getJSONArray("counters")
        val countsByName =
            (0 until counters.length()).associate { index ->
                val counter = counters.getJSONArray(index)
                counter.getString(0) to counter.getLong(1)
            }
        val ops = snapshot.getJSONArray("ops")
        val byName =
            (0 until ops.length()).associate { index ->
                val op = ops.getJSONObject(index)
                op.getString("op") to op
            }
        val fsync = byName["session_save.fsync"]
        val journal = byName["updates.journal.persist"]
        val coalesced = byName["persist_session"]
        val floodWait = byName["updates.flood_wait.persist"]
        Log.i(
            tag,
            "HARNESS idle_updates mode=$mode elapsed_ms=$elapsedMs accounts=$accounts " +
                "drains=${countsByName["updates.drain_calls"] ?: 0L} " +
                "empty_drains=${countsByName["updates.empty_fast_path"] ?: 0L} " +
                "update_persists=${countsByName["updates.persist"] ?: 0L} " +
                "journal_acks=${countsByName["updates.journal.acknowledged"] ?: 0L} " +
                "difference=${byName["rpc:getDifference"]?.getLong("count") ?: 0L} " +
                "channel_difference=${byName["rpc:getChannelDifference"]?.getLong("count") ?: 0L} " +
                "get_dialogs=${byName["rpc:getDialogs"]?.getLong("count") ?: 0L} " +
                "fsync_count=${fsync?.getLong("count") ?: 0L} fsync_sum_us=${fsync?.getLong("sum_us") ?: 0L} " +
                "fsync_max_us=${fsync?.getLong("max_us") ?: 0L} " +
                "journal_saves=${journal?.getLong("count") ?: 0L} journal_sum_us=${journal?.getLong("sum_us") ?: 0L} " +
                "flood_wait_saves=${floodWait?.getLong("count") ?: 0L} flood_wait_sum_us=${floodWait?.getLong("sum_us") ?: 0L} " +
                "coalesced_save_attempts=${coalesced?.getLong("count") ?: 0L} coalesced_sum_us=${coalesced?.getLong("sum_us") ?: 0L}",
        )
        for ((name, op) in byName) {
            if (name.startsWith("persist.") || name.startsWith("session_save.")) {
                Log.i(
                    tag,
                    "HARNESS idle_persist_op mode=$mode op=$name count=${op.getLong("count")} " +
                        "sum_us=${op.getLong("sum_us")} max_us=${op.getLong("max_us")}",
                )
            }
        }
        for ((name, count) in countsByName) {
            if (name.startsWith("persist.") || name.startsWith("journal.persist_")) {
                Log.i(tag, "HARNESS idle_persist_counter mode=$mode name=$name count=$count")
            }
        }
    }

    @Test
    fun measureIncomingBurstFsync() =
        runBlocking<Unit> {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val arguments = InstrumentationRegistry.getArguments()
            assumeTrue("requires a coordinated incoming burst", arguments.getString("liveIncomingBurstFsync") == "true")
            assertEquals("run on the existing owner profile", 0, Process.myUid() / 100_000)
            assertTrue(
                "set log.tag.monogram.perf to INFO so automatic dumps do not reset the sample windows",
                !PerfLog.isEnabled() && Log.isLoggable(tag, Log.INFO),
            )
            val windows = arguments.getString("burstFsyncWindows")?.toInt() ?: 24
            require(windows in 6..120)
            val app = instrumentation.targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitReadyBlocking())
            val client = app.client
            val self = withTimeout(60_000L) { checked("get self", client.getProfile(PeerId(0L))) }
            assertTrue("one signed-in receiver required for attribution", self.isSelf && app.accountRegistry.all().size == 1)
            val session = requireNotNull(app.accountRegistry.get(self.id.value)?.sessionPath)
            val beforeBytes = withContext(Dispatchers.IO) { session.length() }
            assertTrue("session file must exist", beforeBytes > 0)
            val activity =
                instrumentation.startActivitySync(
                    Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ) as MainActivity
            val samples =
                listOf("session_save.fsync", "session_save.journal_sync.fsync", "session_save.worker.fsync")
                    .associateWith { mutableListOf<Long>() }
            try {
                uniffi.monogram_mtproto.perfSetEnabled(true)
                uniffi.monogram_mtproto.perfSnapshot(true)
                val start = SystemClock.elapsedRealtime()
                Log
                    .i(
                        tag,
                        "HARNESS burst_fsync_ready window_ms=${windows * 5_000} session_bytes=$beforeBytes premium=${self.isPremium} abi=${android.os.Build.SUPPORTED_ABIS.first()}",
                    )
                repeat(windows) {
                    delay(5_000)
                    assertTrue(
                        "foreground receiver changed during measurement",
                        app.client === client &&
                            withContext(Dispatchers.Main) { activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) },
                    )
                    assertTrue("automatic perf dumps would invalidate the measurement", !PerfLog.isEnabled())
                    val ops = org.json.JSONObject(uniffi.monogram_mtproto.perfSnapshot(true)).getJSONArray("ops")
                    for (index in 0 until ops.length()) {
                        val op = ops.getJSONObject(index)
                        val name = op.getString("op")
                        val times = samples[name] ?: continue
                        val rows = op.getJSONArray("samples")
                        assertEquals("retained samples for $name", op.getLong("count"), rows.length().toLong())
                        repeat(rows.length()) { row -> times.add(rows.getJSONObject(row).getLong("us")) }
                    }
                }
                val afterBytes = withContext(Dispatchers.IO) { session.length() }
                Log.i(tag, "HARNESS burst_fsync_end elapsed_ms=${SystemClock.elapsedRealtime() - start} session_bytes=$afterBytes")
                for ((name, times) in samples) {
                    val sorted = times.sorted()
                    val p95 = sorted.getOrNull((95 * sorted.size + 99) / 100 - 1)
                    Log.i(tag, "HARNESS burst_fsync op=$name count=${sorted.size} p95_us=${p95 ?: "unavailable"}")
                }
                assertTrue("no session flushes recorded", samples.getValue("session_save.fsync").isNotEmpty())
            } finally {
                uniffi.monogram_mtproto.perfSetEnabled(PerfLog.isEnabled())
                withContext(NonCancellable + Dispatchers.Main) { activity.finish() }
            }
        }

    @Test
    fun measureDownloadPartDepth() =
        runBlocking<Unit> {
            val arguments = InstrumentationRegistry.getArguments()
            assumeTrue("requires an explicit media A/B run", arguments.getString("liveDownloadPartDepth") == "true")
            assertTrue(
                "set log.tag.monogram.perf to INFO for a single snapshot per arm",
                !PerfLog.isEnabled() && Log.isLoggable(tag, Log.INFO),
            )
            val accountId = requireNotNull(arguments.getString("mediaAccountId")?.toLongOrNull()?.takeIf { it > 0L })
            val priority =
                when (arguments.getString("mediaPriority") ?: "visible") {
                    "ordinary" -> MediaPriority.DEFAULT
                    "visible" -> MediaPriority.VISIBLE
                    "user" -> MediaPriority.USER
                    else -> error("mediaPriority must be ordinary, visible, or user")
                }
            val comparison = arguments.getString("mediaComparison") ?: "parts"
            require(comparison == "parts" || comparison == "lanes") { "mediaComparison must be parts or lanes" }
            require(comparison != "parts" || priority != MediaPriority.DEFAULT) {
                "Ordinary has a four-part profile ceiling. Select the lanes comparison for Ordinary."
            }
            val messageIds =
                if (comparison == "lanes") {
                    val ids =
                        requireNotNull(arguments.getString("mediaMessageIds")) {
                            "The lanes comparison requires four comma-separated Saved Messages IDs"
                        }.split(',').map { requireNotNull(it.trim().toIntOrNull()?.takeIf { id -> id > 0 }) }
                    require(ids.size == 4 && ids.distinct().size == 4) { "Provide four distinct fixture messages" }
                    ids
                } else {
                    listOf(requireNotNull(arguments.getString("mediaMessageId")?.toIntOrNull()?.takeIf { it > 0 }))
                }
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitReadyBlocking())
            val client = app.client
            val peer = PeerId(accountId)
            val profile = withTimeout(60_000) { checked("get self", client.getProfile(PeerId(0L))) }
            assertTrue(
                "the active account must match mediaAccountId",
                profile.isSelf && profile.id == peer && app.accountRegistry.activeUserId == accountId,
            )
            val fixtures =
                messageIds.map { messageId ->
                    val message = requireNotNull(withTimeout(60_000) { checked("get media fixture", client.getMessage(peer, messageId)) })
                    val bytes =
                        requireNotNull(message.fileSize?.takeIf { it in 50L * 1024 * 1024..200L * 1024 * 1024 }) {
                            "Each Saved Messages fixture must be 50–200 MiB"
                        }
                    DownloadFixture(messageId, requireNotNull(message.mediaCacheKey), bytes)
                }
            require(fixtures.distinctBy { it.mediaKey }.size == fixtures.size) { "Use distinct media for the lanes comparison" }
            val bytes = fixtures.sumOf { it.bytes }
            val originalConcurrency = client.downloadConcurrency()
            check(originalConcurrency.size == 2 && originalConcurrency.all { it > 0 })
            val (originalLanes, originalParts) = originalConcurrency
            val settings =
                if (comparison == "lanes") {
                    require(profile.isPremium) { "The 2/4 lane comparison requires a Premium account" }
                    listOf(2 to originalParts, 4 to originalParts)
                } else {
                    listOf(originalLanes to 4, originalLanes to 8)
                }
            val directory = File(app.cacheDir, "perf-download-depth-${SystemClock.elapsedRealtimeNanos()}")
            check(directory.mkdir())
            val uid = Process.myUid()
            val progressRepository = if (comparison == "lanes") app.mediaRepository else null
            val expectedBytes = fixtures.map { it.bytes }
            val throughputBySetting = settings.associateWith { mutableListOf<Long>() }
            val rounds = 5
            var downloadCallsReturned = true
            var unconfirmedExit: String? = null
            uniffi.monogram_mtproto.perfSetEnabled(true)
            try {
                repeat(rounds) { round ->
                    val arms = if (round % 2 == 0) settings else settings.asReversed()
                    for ((lanes, parts) in arms) {
                        assertTrue("the active account changed during the run", app.client === client)
                        client.applyDownloadConcurrency(lanes, parts)
                        assertEquals("applied download concurrency", listOf(lanes, parts), client.downloadConcurrency())
                        val destinations =
                            fixtures.indices.map { index ->
                                directory.resolve("round-$round-lanes-$lanes-parts-$parts-file-$index")
                            }
                        val progress =
                            progressRepository?.let { repository ->
                                DownloadArmProgress(destinations).also { arm ->
                                    client.setDownloadProgressListener { path, downloaded, total ->
                                        if (!arm.onProgress(path, downloaded, total)) repository.onNativeProgress(path, downloaded)
                                    }
                                }
                            }
                        uniffi.monogram_mtproto.perfSnapshot(true)
                        coroutineScope {
                            val rxBefore = TrafficStats.getUidRxBytes(uid)
                            val txBefore = TrafficStats.getUidTxBytes(uid)
                            val cpuBefore = Process.getElapsedCpuTime()
                            val started = SystemClock.elapsedRealtime()
                            downloadCallsReturned = false
                            val downloads =
                                fixtures.zip(destinations).map { (fixture, destination) ->
                                    async {
                                        client.downloadMessageMediaChecked(
                                            peer,
                                            fixture.messageId,
                                            destination.absolutePath,
                                            fixture.mediaKey,
                                            MediaFetchKind.Full,
                                            priority,
                                        )
                                    }
                                }
                            val results = withTimeoutOrNull(180_000L) { downloads.awaitAll() }
                            downloadCallsReturned = results != null
                            val elapsedMs = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1L)
                            val cpuMs = Process.getElapsedCpuTime() - cpuBefore
                            val uidRxBytes = trafficDelta(rxBefore, TrafficStats.getUidRxBytes(uid))
                            val uidTxBytes = trafficDelta(txBefore, TrafficStats.getUidTxBytes(uid))
                            val snapshot = org.json.JSONObject(uniffi.monogram_mtproto.perfSnapshot(true))
                            if (results == null) {
                                // A cancelled bridge waiter can finish while its native worker still owns the staging file.
                                downloadCallsReturned = withTimeoutOrNull(5_000L) { downloads.awaitAll() } != null
                                if (!downloadCallsReturned) {
                                    unconfirmedExit = "timeout"
                                    downloads.forEach { it.cancel() }
                                }
                            }
                            val ops = snapshot.optJSONArray("ops")

                            fun singleSample(name: String): Long? =
                                ops?.let {
                                    (0 until it.length())
                                        .asSequence()
                                        .map(it::getJSONObject)
                                        .firstOrNull { row -> row.getString("op") == name && row.getLong("count") == 1L }
                                        ?.getLong("sum_us")
                                }
                            val allSucceeded = results?.all { it is Outcome.Ok } == true
                            val actualBytes = if (allSucceeded) destinations.map { it.length() } else null
                            val valid = actualBytes == expectedBytes
                            val bytesPerSecond = if (valid) bytes * 1000L / elapsedMs else null
                            val singleTransfer = valid && fixtures.size == 1
                            val firstWrittenPart = if (singleTransfer) singleSample("media_first_written_part") else null
                            val firstDecodedOriginPayload = if (singleTransfer) singleSample("media.origin.first_payload_us") else null
                            val peakRequestedOriginBytes =
                                if (singleTransfer) {
                                    singleSample("media.origin.peak_requested_payload_bytes")
                                } else {
                                    null
                                }
                            val peakPendingOriginSockets =
                                if (singleTransfer) {
                                    singleSample("media.origin.peak_managed_sockets_with_pending_get_file")
                                } else {
                                    null
                                }
                            val peakObservedIntervals = if (valid) progress?.peakOverlappingIntervals() else null
                            val observedOverlap =
                                when (peakObservedIntervals) {
                                    null -> "unavailable"
                                    1 -> "non_overlapping"
                                    else -> "overlapping"
                                }
                            val counters = snapshot.optJSONArray("counters")

                            fun eventCount(name: String): Long? =
                                counters?.let {
                                    (0 until it.length())
                                        .asSequence()
                                        .map(it::getJSONArray)
                                        .firstOrNull { row -> row.getString(0) == name }
                                        ?.getLong(1)
                                }
                            val reconnectAttempts = counters?.let { eventCount("rpc.reconnect.attempt") ?: 0L }
                            val pipelineRefills = counters?.let { eventCount("media.pipeline.refill") ?: 0L }
                            val mediaFloodWaits = eventCount("media.rpc.flood_wait")
                            val otherMediaResponses = eventCount("media.rpc.other_response")
                            // These sparse counters also serve as evidence that this pin observed a media response.
                            val mediaResponses = ((mediaFloodWaits ?: 0L) + (otherMediaResponses ?: 0L)).takeIf { it > 0L }
                            val floodWaitCount = mediaResponses?.let { mediaFloodWaits ?: 0L }
                            val errors = results?.filterIsInstance<Outcome.Err>().orEmpty()
                            val failure = errors.firstOrNull()?.telegramError
                            val terminalFlood = results?.let { errors.any { it.telegramError.kind == TelegramError.Kind.Flood } }
                            val result =
                                when {
                                    valid -> "ok"
                                    allSucceeded -> "invalid_byte_count"
                                    results == null -> "timeout"
                                    else -> failure?.kind?.toString() ?: "error"
                                }
                            Log.i(
                                tag,
                                "HARNESS download_part_depth comparison=$comparison pair=${round + 1} parts=$parts lanes=$lanes premium=${profile.isPremium} " +
                                    "priority=$priority files=${fixtures.size} bytes=$bytes ms=$elapsedMs bytes_per_second=${bytesPerSecond ?: "unavailable"} " +
                                    "first_written_part_us=${firstWrittenPart ?: "unavailable"} " +
                                    "first_decoded_origin_payload_us=${firstDecodedOriginPayload ?: "unavailable"} result=$result " +
                                    "retry_after_s=${failure?.retryAfterSeconds ?: "unavailable"} terminal_flood=${terminalFlood ?: "unavailable"} " +
                                    "observed_transfer_intervals=$observedOverlap peak_overlapping_observed_transfer_intervals=${peakObservedIntervals ?: "unavailable"} " +
                                    "traffic_scope=app_uid app_uid_rx_bytes=${uidRxBytes ?: "unavailable"} app_uid_tx_bytes=${uidTxBytes ?: "unavailable"} " +
                                    "cpu_scope=app_process process_cpu_ms=$cpuMs download_calls=${if (downloadCallsReturned) "returned" else "unconfirmed"} " +
                                    "native_scope=process rpc_reconnect_attempts=${reconnectAttempts ?: "unavailable"} " +
                                    "media_pipeline_refills=${pipelineRefills ?: "unavailable"} " +
                                    "media_rpc_responses=${mediaResponses ?: "unavailable"} flood_wait_count=${floodWaitCount ?: "unavailable"} " +
                                    "total_open_sockets=unavailable peak_origin_sockets_with_pending_get_file=${peakPendingOriginSockets ?: "unavailable"} " +
                                    "peak_requested_origin_bytes=${peakRequestedOriginBytes ?: "unavailable"}",
                            )
                            assertTrue("fixture download failed or timed out", allSucceeded)
                            assertEquals("fixture download byte counts", expectedBytes, actualBytes)
                            throughputBySetting.getValue(lanes to parts).add(checkNotNull(bytesPerSecond))
                        }
                        destinations.forEach { it.delete() }
                    }
                }
                for ((setting, samples) in throughputBySetting) {
                    val (lanes, parts) = setting
                    // With five samples, the nearest-rank p10 is the minimum.
                    Log.i(
                        tag,
                        "HARNESS download_part_depth_summary comparison=$comparison priority=$priority lanes=$lanes parts=$parts valid_pairs=$rounds " +
                            "mean_bytes_per_second=${samples.average()} p10_bytes_per_second=${samples.min()} p10_method=nearest_rank",
                    )
                }
            } catch (failure: Throwable) {
                if (!downloadCallsReturned && unconfirmedExit == null) {
                    unconfirmedExit = if (failure is CancellationException) "cancelled" else "exception"
                }
                throw failure
            } finally {
                if (app.client === client) {
                    if (progressRepository != null) {
                        client.setDownloadProgressListener { path, downloaded, _ -> progressRepository.onNativeProgress(path, downloaded) }
                    }
                    client.applyDownloadConcurrency(originalLanes, originalParts)
                }
                uniffi.monogram_mtproto.perfSetEnabled(PerfLog.isEnabled())
                if (downloadCallsReturned) {
                    directory.deleteRecursively()
                } else {
                    Log.w(tag, "HARNESS download_part_depth_cleanup result=$unconfirmedExit download_calls=unconfirmed staging=retained")
                }
            }
        }

    private data class DownloadFixture(
        val messageId: Int,
        val mediaKey: String,
        val bytes: Long,
    )

    private fun trafficDelta(
        before: Long,
        after: Long,
    ): Long? = if (before >= 0L && after >= before) after - before else null

    private class DownloadArmProgress(
        destinations: List<File>,
    ) {
        private class WriteProgress {
            var bytes = 0L
            var firstNs = 0L
            var lastNs = 0L
        }

        private val writes = destinations.associate { it.absolutePath to WriteProgress() }

        @Synchronized
        fun onProgress(
            path: String,
            downloaded: Long,
            total: Long,
        ): Boolean {
            val write = writes[path] ?: return false
            // Native resume notifications carry a total before any new bytes are written.
            if (total == 0L && downloaded > write.bytes) {
                val now = SystemClock.elapsedRealtimeNanos()
                if (write.firstNs == 0L) write.firstNs = now
                write.lastNs = now
                write.bytes = downloaded
            }
            return true
        }

        @Synchronized
        fun peakOverlappingIntervals(): Int? {
            val files = writes.values
            if (files.any { it.lastNs <= it.firstNs }) return null
            // Each interval spans the first and last observed post-write callbacks for a file.
            return files.maxOf { file -> files.count { file.firstNs in it.firstNs until it.lastNs } }
        }
    }

    @Test
    fun measureLiveNetcode() =
        runBlocking {
            val app =
                InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitReadyBlocking())
            val client = app.client
            val repository = app.mediaRepository
            val samples = mutableListOf<String>()

            fun emit(line: String) {
                Log.i(tag, line)
                samples += line
            }

            emit("HARNESS start perf_enabled=${PerfLog.isEnabled()}")

            var connected: Outcome<Unit>? = null
            val connectMs = measure { connected = withTimeoutOrNull(60_000) { client.connect() } }
            assertOk("connect", connected)
            emit("HARNESS connect_cold ms=$connectMs result=ok")
            var warmConnect: Outcome<Unit>? = null
            val warmConnectMs =
                measure { warmConnect = withTimeoutOrNull(10_000) { client.connect() } }
            assertOk("warm connect", warmConnect)
            emit("HARNESS connect_warm ms=$warmConnectMs result=ok")

            val chatsOutcome = withTimeoutOrNull(60_000) { client.getChats() }
            assertOk("get chats", chatsOutcome)
            val chats = (chatsOutcome as Outcome.Ok).value
            emit("HARNESS chats count=${chats.size}")

            val media = collectMedia(client, chats, 6)
            emit(
                "HARNESS media candidates=${media.size} sizes=${
                    media.take(8).map { it.fileSize ?: 0 }
                }",
            )
            assumeTrue("no downloadable media on this account", media.isNotEmpty())

            // First-page history latency (dialog open) and thumbnail retrieval latency.
            val firstChat = media.first().id.chatId
            var historyOutcome: Outcome<List<Message>>? = null
            val historyMs =
                measure {
                    historyOutcome = withTimeoutOrNull(60_000) { client.getHistory(firstChat, 50) }
                }
            assertOk("first history page", historyOutcome)
            emit("HARNESS history_first_page chat_ms=$historyMs")

            val thumbTarget =
                media.firstOrNull { it.thumbCacheKey != null }
                    ?: run {
                        assumeTrue("no downloadable thumbnail on this account", false)
                        return@runBlocking
                    }
            thumbTarget.thumbCacheKey?.let { repository.removeCachedFile(it) }
            var thumbOutcome: Outcome<File>? = null
            val thumbMs =
                measure {
                    thumbOutcome =
                        withTimeoutOrNull(60_000) { repository.ensureLocalMessageThumb(thumbTarget) }
                }
            assertOk("first thumbnail retrieval", thumbOutcome)
            emit("HARNESS thumb_fetch ms=$thumbMs")
            var thumbCachedOutcome: Outcome<File>? = null
            val thumbCachedMs =
                measure {
                    thumbCachedOutcome =
                        withTimeoutOrNull(10_000) { repository.ensureLocalMessageThumb(thumbTarget) }
                }
            assertOk("cached thumbnail retrieval", thumbCachedOutcome)
            emit("HARNESS thumb_cache_hit ms=$thumbCachedMs")

            // Single-file throughput on the real user path (queue -> native -> publish).
            val target = media.maxByOrNull { it.fileSize ?: 0L } ?: media.first()
            val targetKey = target.mediaCacheKey
            if (targetKey != null) repository.removeCachedFile(targetKey)
            val size = target.fileSize ?: 0L
            var singleOutcome: Outcome<File>? = null
            val singleMs =
                measure {
                    singleOutcome =
                        withTimeoutOrNull(180_000) { repository.ensureLocalMessageMedia(target) }
                }
            assertOk("single download", singleOutcome)
            emit(
                "HARNESS download_single bytes=$size ms=$singleMs mib_s=${
                    mibPerSecond(
                        size,
                        singleMs,
                    )
                }",
            )

            // Same file again, cache cleared: separates first-use lane/transport cost from
            // steady-state throughput on the user path.
            if (targetKey != null) repository.removeCachedFile(targetKey)
            var warmOutcome: Outcome<File>? = null
            val warmMs =
                measure {
                    warmOutcome =
                        withTimeoutOrNull(180_000) { repository.ensureLocalMessageMedia(target) }
                }
            assertOk("warm single download", warmOutcome)
            emit(
                "HARNESS download_single_warm bytes=$size ms=$warmMs mib_s=${
                    mibPerSecond(
                        size,
                        warmMs,
                    )
                }",
            )

            // Warm-lane round trip: same 512 KiB chunk, fetched repeatedly (repo cache bypassed).
            // If this is close to the per-part time above, the part loop is latency-bound.
            val warmDir = File(app.cacheDir, "perf-warm").apply { mkdirs() }
            val warmLatencies =
                (1..3).mapNotNull { attempt ->
                    val warmFile = File(warmDir, "warm-$attempt.part")
                    var chunkOutcome: Outcome<String>? = null
                    val latency =
                        measure {
                            chunkOutcome =
                                withTimeoutOrNull(60_000) {
                                    client.downloadMessageMediaChunk(
                                        target.id.chatId,
                                        target.id.id,
                                        warmFile.absolutePath,
                                        0L,
                                    )
                                }
                        }
                    assertOk("warm chunk $attempt", chunkOutcome)
                    warmFile.delete()
                    latency
                }
            assertTrue("expected three successful warm chunks", warmLatencies.size == 3)
            emit("HARNESS rtt_warm_chunk ms=${warmLatencies.joinToString(",")} min=${warmLatencies.minOrNull() ?: 0}")

            // Parallel files: does a second and fourth concurrent download raise throughput?
            val others = media.filter { it.mediaCacheKey != null && it.id != target.id }.take(5)
            for (width in listOf(2, 4)) {
                val batch = others.take(width - 1)
                if (batch.size < width - 1) continue
                val jobs = batch + target
                jobs.forEach { it.mediaCacheKey?.let { key -> repository.removeCachedFile(key) } }
                val bytes = jobs.sumOf { it.fileSize ?: 0L }
                val parallelMs =
                    measure {
                        coroutineScope {
                            jobs
                                .map { message ->
                                    async(Dispatchers.IO) {
                                        repository.ensureLocalMessageMedia(
                                            message,
                                        )
                                    }
                                }.forEachIndexed { index, job ->
                                    assertOk(
                                        "parallel download $index",
                                        job.await(),
                                    )
                                }
                        }
                    }
                emit(
                    "HARNESS download_parallel width=$width bytes=$bytes ms=$parallelMs mib_s=${
                        mibPerSecond(
                            bytes,
                            parallelMs,
                        )
                    }",
                )
            }

            // Two large files together: the honest test of whether lanes scale.
            val large = media.sortedByDescending { it.fileSize ?: 0L }.take(2)
            if (large.size == 2 && (large[1].fileSize ?: 0L) > 1024L * 1024) {
                large.forEach { message ->
                    message.mediaCacheKey?.let { key ->
                        repository.removeCachedFile(
                            key,
                        )
                    }
                }
                val largeBytes = large.sumOf { it.fileSize ?: 0L }
                val largeMs =
                    measure {
                        coroutineScope {
                            large
                                .map { message ->
                                    async(Dispatchers.IO) {
                                        repository.ensureLocalMessageMedia(
                                            message,
                                        )
                                    }
                                }.forEachIndexed { index, job ->
                                    assertOk(
                                        "large parallel download $index",
                                        job.await(),
                                    )
                                }
                        }
                    }
                emit(
                    "HARNESS download_two_large bytes=$largeBytes ms=$largeMs mib_s=${
                        mibPerSecond(
                            largeBytes,
                            largeMs,
                        )
                    }",
                )
            }

            // Overlap proof: a history RPC must not serialize a media download.
            val overlapMessage = others.lastOrNull { it.mediaCacheKey != null }
            if (overlapMessage != null) {
                overlapMessage.mediaCacheKey?.let { repository.removeCachedFile(it) }
                val downloadStart = SystemClock.elapsedRealtime()
                val downloadEnd = AtomicLong(0L)
                val download =
                    async(Dispatchers.IO) {
                        val result =
                            withTimeoutOrNull(180_000) {
                                repository.ensureLocalMessageMedia(overlapMessage)
                            }
                        downloadEnd.set(SystemClock.elapsedRealtime())
                        result
                    }
                delay(150)
                val historyStart = SystemClock.elapsedRealtime()
                val history =
                    withTimeoutOrNull(60_000) { client.getHistory(overlapMessage.id.chatId, 50) }
                val historyEnd = SystemClock.elapsedRealtime()
                assertOk("overlap history", history)
                assertOk("overlap download", download.await())
                val completedAt = downloadEnd.get()
                val overlap = historyStart < completedAt && downloadStart < historyEnd
                assertTrue("history and media operations must overlap", overlap)
                emit(
                    "HARNESS overlap history=[${historyStart - downloadStart},${historyEnd - downloadStart}] " +
                        "download=[0,${completedAt - downloadStart}] overlap=$overlap history_ok=${history is Outcome.Ok}",
                )
            }

            val expected = DownloadSettings.concurrency
            client.applyDownloadConcurrency(expected.lanes, expected.parts)
            emit(
                "HARNESS concurrency expected=[${expected.lanes},${expected.parts}] " +
                    "applied=${client.downloadConcurrency()}",
            )

            // Device ceiling for the same network: one raw HTTP transfer, no Telegram path.
            var ceiling = 0L to 0L
            val ceilingWallMs =
                measure { ceiling = withContext(Dispatchers.IO) { rawHttpThroughput() } }
            val ceilingMs = if (ceiling.first > 0) ceiling.first else ceilingWallMs
            emit(
                "HARNESS http_ceiling bytes=${ceiling.second} ms=$ceilingMs mib_s=${
                    mibPerSecond(
                        ceiling.second,
                        ceilingMs,
                    )
                }",
            )

            // A single HTTP stream understates the device: measure the aggregate too.
            var parallelCeilingBytes = 0L
            val parallelCeilingMs =
                measure {
                    val results =
                        coroutineScope {
                            (1..3)
                                .map { async(Dispatchers.IO) { rawHttpThroughput() } }
                                .map { it.await() }
                        }
                    parallelCeilingBytes = results.sumOf { it.second }
                }
            emit(
                "HARNESS http_ceiling_parallel streams=3 bytes=$parallelCeilingBytes ms=$parallelCeilingMs " +
                    "mib_s=${mibPerSecond(parallelCeilingBytes, parallelCeilingMs)}",
            )

            // Repeat the same file to separate first-use cost from steady state. Pipeline
            // depth lives in native (`PIPELINE_PARTS`, swept by `curve-pipeline`).
            repeat(3) { round ->
                if (targetKey != null) repository.removeCachedFile(targetKey)
                var repeatOutcome: Outcome<File>? = null
                val millis =
                    measure {
                        repeatOutcome =
                            withTimeoutOrNull(240_000) { repository.ensureLocalMessageMedia(target) }
                    }
                assertOk("repeat download ${round + 1}", repeatOutcome)
                emit(
                    "HARNESS repeat round=${round + 1} bytes=$size ms=$millis mib_s=${
                        mibPerSecond(
                            size,
                            millis,
                        )
                    }",
                )
            }

            PerfLog.dump("perf:harness")
            emit("PERF-SUMMARY ${samples.filter { it.startsWith("HARNESS") }.joinToString(" | ")}")
            client.close()
        }

    /**
     * Open-path baseline: history, photo thumb, document, and profile.
     * Durations, kinds, and sizes only. Does not send, delete, or log message text.
     */
    @Test
    fun measureOpenPaths() =
        runBlocking {
            val app =
                InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitReadyBlocking())
            val client = app.client
            val repository = app.mediaRepository
            val samples = mutableListOf<String>()

            fun emit(line: String) {
                Log.i(tag, line)
                samples += line
            }

            emit("HARNESS open start perf_enabled=${PerfLog.isEnabled()}")

            var connected: Outcome<Unit>? = null
            val connectMs = measure { connected = withTimeoutOrNull(60_000) { client.connect() } }
            assertOk("connect", connected)
            emit("HARNESS connect ms=$connectMs")

            val chatsOutcome = withTimeoutOrNull(60_000) { client.getChats() }
            assertOk("get chats", chatsOutcome)
            val chats = (chatsOutcome as Outcome.Ok).value
            assumeTrue("no chats on this account", chats.isNotEmpty())
            val chatId = chats.first().id

            var roomHistory: List<Message> = emptyList()
            val roomHistoryMs = measure { roomHistory = app.warmup.messages(chatId, 50) }
            emit("HARNESS history_room ms=$roomHistoryMs count=${roomHistory.size}")

            var historyOutcome: Outcome<List<Message>>? = null
            val historyMs =
                measure {
                    historyOutcome = withTimeoutOrNull(60_000) { client.getHistory(chatId, 50) }
                }
            assertOk("first history page", historyOutcome)
            val history = (historyOutcome as Outcome.Ok).value
            emit("HARNESS history_first_page ms=$historyMs count=${history.size}")

            var historyRepeat: Outcome<List<Message>>? = null
            val historyRepeatMs =
                measure {
                    historyRepeat = withTimeoutOrNull(60_000) { client.getHistory(chatId, 50) }
                }
            assertOk("repeat history page", historyRepeat)
            emit("HARNESS history_repeat ms=$historyRepeatMs")

            val roomProfileHit = measureProfileHit(app, chatId)
            emit("HARNESS profile_room ms=${roomProfileHit.first} hit=${roomProfileHit.second}")

            var profileOutcome: Outcome<*>? = null
            val profileMs =
                measure { profileOutcome = withTimeoutOrNull(60_000) { client.getProfile(chatId) } }
            assertOk("profile", profileOutcome)
            emit("HARNESS profile_first ms=$profileMs")

            var profileRepeat: Outcome<*>? = null
            val profileRepeatMs =
                measure {
                    profileRepeat = withTimeoutOrNull(60_000) { client.getProfile(chatId) }
                }
            assertOk("repeat profile", profileRepeat)
            emit("HARNESS profile_repeat ms=$profileRepeatMs")

            val media = history + collectKinds(client, chats.drop(1), 24)
            val kindCounts = media.groupingBy { it.mediaKind ?: "none" }.eachCount()
            emit("HARNESS media_kinds ${kindCounts.entries.joinToString(",") { "${it.key}=${it.value}" }}")
            val photo = media.firstOrNull { it.mediaKind == "photo" && it.thumbCacheKey != null }
            if (photo != null) {
                photo.thumbCacheKey?.let { repository.removeCachedFile(it) }
                var thumbOutcome: Outcome<File>? = null
                val thumbMs =
                    measure {
                        thumbOutcome =
                            withTimeoutOrNull(60_000) { repository.ensureLocalMessageThumb(photo) }
                    }
                assertOk("photo thumb", thumbOutcome)
                emit("HARNESS photo_thumb ms=$thumbMs")
                var thumbCached: Outcome<File>? = null
                val thumbCachedMs =
                    measure {
                        thumbCached =
                            withTimeoutOrNull(10_000) { repository.ensureLocalMessageThumb(photo) }
                    }
                assertOk("photo thumb cache", thumbCached)
                emit("HARNESS photo_cache_hit ms=$thumbCachedMs")
            } else {
                emit("HARNESS photo_thumb skipped=none")
                emit("HARNESS photo_cache_hit skipped=none")
            }

            val document =
                media
                    .filter {
                        it.mediaKind == "document" &&
                            it.mediaCacheKey != null &&
                            (it.fileSize ?: 0L) in 1..(8L * 1024 * 1024)
                    }.minByOrNull { it.fileSize ?: Long.MAX_VALUE }
            if (document != null) {
                document.mediaCacheKey?.let { repository.removeCachedFile(it) }
                val size = document.fileSize ?: 0L
                var documentOutcome: Outcome<File>? = null
                val documentMs =
                    measure {
                        documentOutcome =
                            withTimeoutOrNull(120_000) { repository.ensureLocalMessageMedia(document) }
                    }
                assertOk("document", documentOutcome)
                emit("HARNESS document_fetch bytes=$size ms=$documentMs")
                var documentCached: Outcome<File>? = null
                val documentCachedMs =
                    measure {
                        documentCached =
                            withTimeoutOrNull(10_000) { repository.ensureLocalMessageMedia(document) }
                    }
                assertOk("document cache", documentCached)
                emit("HARNESS document_cache_hit ms=$documentCachedMs")
            } else {
                emit("HARNESS document_fetch skipped=none")
                emit("HARNESS document_cache_hit skipped=none")
            }

            emit("PERF-SUMMARY ${samples.filter { it.startsWith("HARNESS") }.joinToString(" | ")}")
        }

    @Test
    fun measureFolderBadges() =
        runBlocking {
            val arguments = InstrumentationRegistry.getArguments()
            assumeTrue(
                "requires a designated signed-in test account",
                arguments.getString("liveFolderBadges") == "true",
            )
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MonogramApp
            assertTrue("startup services", app.awaitReadyBlocking())
            val client = app.client
            var stage = "connect"
            var catalogRows = 0
            var catalogComplete: Boolean? = null
            val started = SystemClock.elapsedRealtime()

            fun markFolderStage(next: String) {
                stage = next
                Log.i(tag, "HARNESS folder_stage name=$next elapsed_ms=${SystemClock.elapsedRealtime() - started}")
            }
            withTimeout(20 * 60_000L) {
                markFolderStage("connect")
                checked("connect", client.connect())
                markFolderStage("authorization")
                assertTrue("sign in to the test account", checked("authorization", client.isAuthorized()))
                markFolderStage("filters")
                val folders = checked("get folders", client.getFolders()).filterCustomFolders()
                assertTrue("test account needs custom folders", folders.isNotEmpty())

                val lifecycle = LifecycleRegistry()
                try {
                    val component =
                        withContext(Dispatchers.Main.immediate) {
                            lifecycle.resume()
                            ChatsComponent(
                                DefaultComponentContext(lifecycle),
                                DefaultStoreFactory(),
                                client,
                                app.warmup,
                                app.sessionStore,
                                onOpenChat = { _, _, _ -> },
                            ).also { it.onFolderBadgeFiltersChanged(folders) }
                        }
                    markFolderStage("catalog")
                    val first =
                        withTimeout(8 * 60_000L) {
                            component.state.first {
                                catalogRows = it.folderBadgeCatalogRows.size
                                catalogComplete = it.folderBadgeCatalogComplete
                                catalogComplete == true
                            }
                        }
                    assertTrue("active account changed during the measurement", app.client === client)
                    markFolderStage("snapshot_comparison")
                    val snapshot = first.folderBadgeCatalogRows
                    val start = SystemClock.elapsedRealtimeNanos()
                    val before = folderChipItems(snapshot, folders, "", showMutedCounter = true)
                    val computeUs = (SystemClock.elapsedRealtimeNanos() - start) / 1_000
                    val expectedByFolder = folderSqlReference(snapshot, folders)
                    val beforeByFolder = before.associateBy { it.id }
                    val snapshotMismatches =
                        expectedByFolder.count { (id, expected) ->
                            val chip = beforeByFolder[id]
                            chip == null || chip.unread != expected.unmuted || chip.mutedUnread != expected.muted
                        }
                    Log.i(
                        tag,
                        "HARNESS folder_badges_sql folders=${folders.size} catalog_rows=${snapshot.size} " +
                            "cold_compute_us=$computeUs mismatches=$snapshotMismatches",
                    )
                    assertEquals("folder badge mismatches against SQL snapshot", 0, snapshotMismatches)
                    if (arguments.getString("liveFolderCrossCheck") != "true") return@withTimeout

                    markFolderStage("reference")
                    val reference = collectFolderReference(client, folders)
                    assertTrue("active account changed during the measurement", app.client === client)
                    markFolderStage("comparison")
                    val currentFolders = checked("recheck folders", client.getFolders()).filterCustomFolders()
                    val current = component.state.value
                    val catalogStable = current.folderBadgeCatalogComplete == true && currentFolders == folders
                    val actual = folderChipItems(current.folderBadgeCatalogRows, folders, "", showMutedCounter = true)
                    Log.i(
                        tag,
                        "HARNESS folder_reference_stability catalog_and_definitions_unchanged=$catalogStable " +
                            "totals_unchanged=${actual == before} reference_rows=${reference.size}",
                    )
                    assumeTrue("folder catalog or definitions changed during the reference traversal", catalogStable)
                    assumeTrue("badge totals changed during the reference traversal", actual == before)
                    val actualByFolder = actual.associateBy { it.id }
                    val mismatches =
                        folders.count { folder ->
                            val expected = folderUnreadBadge(visibleChats(reference, folders, folder.id))
                            val chip = actualByFolder[folder.id]
                            chip == null || chip.unread != expected.unmuted || chip.mutedUnread != expected.muted
                        }
                    Log.i(
                        tag,
                        "HARNESS folder_badges folders=${folders.size} catalog_rows=${current.folderBadgeCatalogRows.size} " +
                            "reference_rows=${reference.size} cold_compute_us=$computeUs mismatches=$mismatches",
                    )
                    assertEquals("folder badge mismatches against full reference", 0, mismatches)
                } finally {
                    Log.i(tag, "HARNESS folder_last_stage name=$stage catalog_rows=$catalogRows complete=$catalogComplete")
                    withContext(NonCancellable + Dispatchers.Main.immediate) { lifecycle.destroy() }
                }
            }
        }

    private fun List<Folder>.filterCustomFolders(): List<Folder> = filter { it.id != 0 && it.id != ARCHIVE_FOLDER_ID }

    private fun folderSqlReference(
        rows: List<Chat>,
        folders: List<Folder>,
    ): Map<Int, FolderUnreadBadge> =
        SQLiteDatabase.create(null).use { db ->
            fun Boolean.flag() = if (this) 1 else 0
            db.execSQL(
                """
                CREATE TABLE dialogs (
                    id INTEGER PRIMARY KEY, unread INTEGER, marked INTEGER, mentions INTEGER, reactions INTEGER,
                    muted INTEGER, archived INTEGER, hidden INTEGER, channel INTEGER, chat_group INTEGER,
                    bot INTEGER, contact INTEGER
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE TABLE membership (folder INTEGER, peer INTEGER, excluded INTEGER, PRIMARY KEY (folder, peer))")
            db.beginTransaction()
            try {
                for (row in rows) {
                    if (row.left || row.isMigratedServicePlaceholder()) continue
                    db.execSQL(
                        "INSERT INTO dialogs VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                        arrayOf<Any>(
                            row.id.value,
                            row.unreadCount,
                            row.unreadMark.flag(),
                            row.unreadMentionsCount,
                            row.unreadReactionsCount,
                            row.muted.flag(),
                            row.archived.flag(),
                            isHiddenInternalChat(row.id.value).flag(),
                            row.isChannel.flag(),
                            row.isGroup.flag(),
                            row.isBot.flag(),
                            row.isContact.flag(),
                        ),
                    )
                }
                for (folder in folders) {
                    val excluded = folder.excludeChatIds.toSet()
                    val included = folder.chatIds.toSet() + folder.pinnedChatIds
                    for (peer in included + excluded) {
                        db
                            .execSQL(
                                "INSERT INTO membership VALUES (?, ?, ?)",
                                arrayOf<Any>(folder.id, peer.value, (peer in excluded).flag()),
                            )
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            val query =
                """
                WITH unread_dialogs AS (
                    SELECT *, (muted AND mentions <= 0 AND reactions <= 0) AS muted_badge
                    FROM dialogs
                    WHERE unread > 0 OR marked OR mentions > 0 OR reactions > 0
                )
                SELECT count(*) - coalesce(sum(d.muted_badge), 0), coalesce(sum(d.muted_badge), 0)
                FROM unread_dialogs d
                LEFT JOIN membership m ON d.id = m.peer AND m.folder = ?
                WHERE m.excluded = 0 OR (m.peer IS NULL AND NOT d.hidden
                    AND (NOT ? OR NOT d.archived)
                    AND (NOT ? OR NOT d.muted_badge)
                    AND ((? AND d.channel) OR (? AND d.chat_group) OR (? AND d.bot)
                        OR (? AND NOT d.channel AND NOT d.chat_group AND d.contact)
                        OR (? AND NOT d.channel AND NOT d.chat_group AND NOT d.contact AND NOT d.bot)))
                """.trimIndent()
            folders.associate { folder ->
                val flags =
                    listOf(
                        folder.excludeArchived,
                        folder.excludeMuted,
                        folder.includeChannels,
                        folder.includeGroups,
                        folder.includeBots,
                        folder.includeContacts,
                        folder.includeNonContacts,
                    )
                val params = (listOf(folder.id.toString()) + flags.map { it.flag().toString() }).toTypedArray()
                db.rawQuery(query, params).use { cursor ->
                    check(cursor.moveToFirst())
                    folder.id to FolderUnreadBadge(unmuted = cursor.getInt(0), muted = cursor.getInt(1))
                }
            }
        }

    private suspend fun collectFolderReference(
        client: BridgedMtprotoClient,
        folders: List<Folder>,
    ): List<Chat> {
        val rows = mutableMapOf<PeerId, Chat>()
        for (scope in listOf(MAIN_FOLDER_WIRE_ID, ARCHIVE_FOLDER_WIRE_ID)) {
            var offset = DialogOffset(0, 0, 0L)
            val seen = mutableSetOf(offset)
            while (true) {
                val page =
                    checkedFolderReference("dialogs") {
                        client.loadMoreFolderChatsPage(scope, offset.date, offset.id, offset.peerId)
                    }
                page.chats.forEach { rows[it.id] = it }
                if (page.terminal == true) break
                offset = checkNotNull(page.nextOffset) { "reference traversal stopped before a terminal page" }
                check(seen.add(offset)) { "reference traversal repeated a cursor" }
            }
            Log.i(tag, "HARNESS folder_reference scope=$scope pages=${seen.size} rows=${rows.size}")
        }
        val explicit = folders.flatMapTo(mutableSetOf()) { (it.chatIds + it.pinnedChatIds) - it.excludeChatIds.toSet() } - rows.keys
        for (ids in explicit.chunked(100)) {
            checkedFolderReference("explicit_peers") { client.getFolderDialogs(ids) }.forEach { rows[it.id] = it }
            check(rows.keys.containsAll(ids)) { "reference traversal missed explicit peers" }
        }
        val defaults =
            NotifyDefaults(
                users = checked("users notification defaults", client.getNotifySettings("users")),
                chats = checked("chats notification defaults", client.getNotifySettings("chats")),
                broadcasts = checked("broadcast notification defaults", client.getNotifySettings("broadcasts")),
            )
        return rows.values.map { it.copy(muted = defaults.mutes(it)) }
    }

    private suspend fun <T> checkedFolderReference(
        stage: String,
        request: suspend () -> Outcome<T>,
    ): T {
        var retries = 0
        while (true) {
            when (val result = request()) {
                is Outcome.Ok -> {
                    return result.value
                }

                is Outcome.Err -> {
                    val error = result.telegramError
                    val wait = error.retryAfterSeconds
                    check(error.kind == TelegramError.Kind.Flood && wait != null && wait in 1..60 && retries < 2) {
                        "Reference $stage failed, kind=${error.kind}, retry_after_s=$wait"
                    }
                    retries++
                    Log.i(tag, "HARNESS folder_reference_wait stage=$stage seconds=$wait")
                    delay(wait * 1_000L)
                }
            }
        }
    }

    private fun <T> checked(
        step: String,
        outcome: Outcome<T>,
    ): T {
        assertTrue("$step failed", outcome is Outcome.Ok)
        return (outcome as Outcome.Ok).value
    }

    private suspend fun measureProfileHit(
        app: MonogramApp,
        chatId: PeerId,
    ): Pair<Long, Boolean> {
        var hit = false
        val millis = measure { hit = app.sessionStore.readProfile(chatId.value) != null }
        return millis to hit
    }

    private fun assertOk(
        label: String,
        outcome: Outcome<*>?,
    ) {
        assertTrue("$label failed or timed out: $outcome", outcome is Outcome.Ok)
    }

    private suspend fun collectKinds(
        client: BridgedMtprotoClient,
        chats: List<Chat>,
        limit: Int,
    ): List<Message> {
        val found = mutableListOf<Message>()
        for (chat in chats.take(limit)) {
            val page =
                withTimeoutOrNull(30_000) {
                    when (val outcome = client.getHistory(chat.id, 40)) {
                        is Outcome.Ok -> outcome.value
                        is Outcome.Err -> emptyList()
                    }
                } ?: continue
            found += page.filter { it.mediaKind != null }
            if (found.count { it.mediaKind == "document" && it.mediaCacheKey != null } >= 3 &&
                found.any { it.mediaKind == "photo" && it.thumbCacheKey != null }
            ) {
                break
            }
        }
        return found
    }

    private suspend fun collectMedia(
        client: BridgedMtprotoClient,
        chats: List<Chat>,
        limit: Int,
    ): List<Message> {
        val found = mutableListOf<Message>()
        for (chat in chats.take(limit)) {
            val history =
                withTimeoutOrNull(30_000) {
                    when (val outcome = client.getHistory(chat.id, 50)) {
                        is Outcome.Ok -> outcome.value
                        is Outcome.Err -> emptyList()
                    }
                } ?: continue
            found += history.filter { it.mediaCacheKey != null && (it.fileSize ?: 0L) in (64L * 1024)..(16L * 1024 * 1024) }
            if (found.size >= 8) break
        }
        return found.distinctBy { it.id }
    }

    private suspend inline fun measure(block: () -> Unit): Long {
        val start = SystemClock.elapsedRealtime()
        block()
        return SystemClock.elapsedRealtime() - start
    }

    private fun mibPerSecond(
        bytes: Long,
        millis: Long,
    ): String {
        if (bytes <= 0L || millis <= 0L) return "0.00"
        val seconds = millis / 1000.0
        return String.format(java.util.Locale.US, "%.2f", bytes / 1024.0 / 1024.0 / seconds)
    }

    /** Raw transfer over the emulator's network stack; skipped when unreachable. */
    private fun rawHttpThroughput(): Pair<Long, Long> {
        val bytes = 8 * 1024 * 1024
        val endpoints =
            listOf(
                "https://speed.cloudflare.com/__down?bytes=$bytes",
                "https://proof.ovh.net/files/10Mb.dat",
            )
        for (endpoint in endpoints) {
            val start = SystemClock.elapsedRealtime()
            var read = 0L
            val connection =
                runCatching { URL(endpoint).openConnection() as HttpURLConnection }.getOrNull()
                    ?: continue
            val ok =
                runCatching {
                    connection.connectTimeout = 15_000
                    connection.readTimeout = 30_000
                    connection.instanceFollowRedirects = true
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(256 * 1024)
                        while (read < bytes) {
                            val count = input.read(buffer)
                            if (count <= 0) break
                            read += count
                        }
                    }
                }.isSuccess
            connection.disconnect()
            if (ok && read > 0) return (SystemClock.elapsedRealtime() - start) to read
        }
        return 0L to 0L
    }
}
