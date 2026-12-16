package org.monogram

import android.os.Bundle
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONException
import org.json.JSONObject
import org.monogram.core.common.PerfLog
import uniffi.monogram_mtproto.perfSetEnabled
import uniffi.monogram_mtproto.perfSnapshot

internal class LiveSendComparisonEvidence(
    private val variant: Variant,
    private val setRecording: (Boolean) -> Unit = ::perfSetEnabled,
    private val snapshotAndReset: () -> String = { perfSnapshot(true) },
    private val infoLogging: () -> Boolean = ::comparisonInfoLogging,
) {
    enum class Fixture(val scope: String, val counters: Set<String>, val ops: Set<String>) {
        UPLOAD(
            "comparison.upload",
            setOf("entered", "reporter_present", "big_part_rpc", "small_part_rpc", "windows_started", "windows_drained", "refills_dispatched"),
            setOf("part_bytes", "parts_total", "in_flight", "first_window_parts", "completed_us"),
        ),
        ALBUM(
            "comparison.album",
            setOf("options_calls", "pfs", "eligible", "selected_staged", "selected_serial", "pfs_lane_ready", "pfs_lane_unready"),
            setOf("items", "staged_us", "serial_us"),
        ),
    }

    enum class Variant(val argument: String, val fixture: Fixture) {
        UPLOAD_REFILL("upload-refill", Fixture.UPLOAD),
        UPLOAD_BARRIER("upload-barrier", Fixture.UPLOAD),
        ALBUM_STAGED("album-staged", Fixture.ALBUM),
        ALBUM_SERIAL("album-serial", Fixture.ALBUM),
    }

    enum class Verdict(val result: String) {
        VERIFIED("verified"),
        CAPTURE_UNAVAILABLE("inconclusive"),
        PROBE_MISSING("inconclusive"),
        INVALID_SNAPSHOT("inconclusive"),
        INCOMPLETE_OR_MIXED("inconclusive"),
        UNSUPPORTED_PROFILE("unsupported_profile"),
        UNEXPECTED_PATH("invalid_path"),
    }

    data class Assessment(val verdict: Verdict, val metrics: Map<String, Long> = emptyMap())

    private var snapshot: String? = null

    suspend fun <T> capture(send: suspend () -> T): T {
        snapshot = null
        requireInfoLogging()
        var returned = false
        try {
            val opened = runCatching {
                setRecording(true)
                val baseline = JSONObject(snapshotAndReset())
                baseline.getJSONArray("counters")
                baseline.getJSONArray("ops")
            }
            if (opened.isFailure) {
                throw AssertionError("Could not open the native comparison recorder")
            }
            currentCoroutineContext().ensureActive()
            return send().also { returned = true }
        } finally {
            try {
                if (returned) snapshot = runCatching(snapshotAndReset).getOrNull()
            } finally {
                // INFO preflight and an isolated trial give this harness ownership of the recorder.
                if (runCatching { setRecording(false) }.isFailure) {
                    snapshot = null
                    Log.w(PerfLog.TAG, "HARNESS live_send_comparison result=inconclusive detail=restore_failed")
                }
            }
            if (!infoLogging()) snapshot = null
        }
    }

    fun verifyAfterReceipt(fixtureQuantity: Long) {
        val (verdict, metrics) = assess(variant, snapshot, fixtureQuantity)
        snapshot = null
        val detail = verdict.name.lowercase()
        val fields = metrics.entries.joinToString("") { (name, value) -> " ${variant.fixture.scope}.$name=$value" }
        Log.i(
            PerfLog.TAG,
            "HARNESS live_send_comparison variant=${variant.argument} receipt=verified result=${verdict.result} detail=$detail$fields",
        )
        if (verdict != Verdict.VERIFIED) {
            throw AssertionError("Send receipt verified. Comparison evidence ${verdict.result} ($detail)")
        }
    }

    private fun requireInfoLogging() {
        check(infoLogging()) { "Set log.tag.monogram.perf to INFO for live send comparison evidence" }
    }

    companion object {
        fun fromArguments(arguments: Bundle, fixture: Fixture): LiveSendComparisonEvidence? {
            if (!arguments.containsKey("liveSendComparisonVariant")) return null
            val expected = arguments.getString("liveSendComparisonVariant")
            val variant = Variant.entries.singleOrNull {
                it.fixture == fixture && it.argument == expected
            } ?: throw AssertionError("Specify a liveSendComparisonVariant for the selected fixture")
            if (arguments.getString("liveSendComparisonArtifactVerified") != "true") {
                throw AssertionError("Verify the installed native artifact contains the expected probe and variant, then set liveSendComparisonArtifactVerified=true")
            }
            return LiveSendComparisonEvidence(variant).also { it.requireInfoLogging() }
        }

        fun assess(variant: Variant, snapshot: String?, fixtureQuantity: Long): Assessment {
            if (snapshot == null) return Assessment(Verdict.CAPTURE_UNAVAILABLE)
            val metrics = try {
                readMetrics(JSONObject(snapshot), variant.fixture)
            } catch (_: JSONException) {
                return Assessment(Verdict.INVALID_SNAPSHOT)
            } catch (_: IllegalArgumentException) {
                return Assessment(Verdict.INVALID_SNAPSHOT)
            }
            if (metrics.isEmpty()) return Assessment(Verdict.PROBE_MISSING)
            val verdict = when (variant.fixture) {
                Fixture.UPLOAD -> uploadVerdict(variant, metrics, fixtureQuantity)
                Fixture.ALBUM -> albumVerdict(variant, metrics, fixtureQuantity)
            }
            return Assessment(
                verdict,
                if (verdict == Verdict.VERIFIED) variant.fixture.counters.associateWith { metrics[it] ?: 0L } + metrics
                else metrics,
            )
        }

        private fun readMetrics(snapshot: JSONObject, fixture: Fixture): Map<String, Long> = buildMap {
            val prefix = "${fixture.scope}."
            val counters = snapshot.getJSONArray("counters")
            for (index in 0 until counters.length()) {
                val row = counters.getJSONArray(index)
                val key = row.getString(0)
                val name = key.removePrefix(prefix)
                if (key == name || name !in fixture.counters) continue
                val value = nonnegativeLong(row.get(1))
                require(put(name, value) == null)
            }
            val ops = snapshot.getJSONArray("ops")
            for (index in 0 until ops.length()) {
                val row = ops.getJSONObject(index)
                val key = row.getString("op")
                val name = key.removePrefix(prefix)
                if (key == name || name !in fixture.ops) continue
                val sum = nonnegativeLong(row.get("sum_us"))
                require(nonnegativeLong(row.get("count")) == 1L && nonnegativeLong(row.get("max_us")) == sum)
                require(put(name, sum) == null)
            }
        }

        private fun nonnegativeLong(value: Any): Long {
            val number = when (value) {
                is Int -> value.toLong()
                is Long -> value
                else -> throw IllegalArgumentException()
            }
            require(number >= 0L)
            return number
        }

        private fun uploadVerdict(variant: Variant, metrics: Map<String, Long>, fixtureBytes: Long): Verdict {
            fun value(name: String) = metrics[name] ?: 0L
            val partBytes = value("part_bytes")
            val parts = value("parts_total")
            val firstWindow = value("first_window_parts")
            val windowsStarted = value("windows_started")
            if (value("entered") != 1L || value("completed_us") <= 0L ||
                partBytes <= 0L || parts != 1 + (fixtureBytes - 1) / partBytes ||
                firstWindow <= 0L || firstWindow != minOf(parts, value("in_flight")) ||
                windowsStarted <= 0L || windowsStarted != value("windows_drained")
            ) return Verdict.INCOMPLETE_OR_MIXED
            if (firstWindow >= parts) return Verdict.INCOMPLETE_OR_MIXED
            val refilled = value("refills_dispatched") > 0L
            if (value("big_part_rpc") != 1L || value("small_part_rpc") != 0L ||
                value("reporter_present") != 0L || refilled != (variant == Variant.UPLOAD_REFILL)
            ) return Verdict.UNEXPECTED_PATH
            if (!refilled && windowsStarted != 1 + (parts - 1) / firstWindow) return Verdict.INCOMPLETE_OR_MIXED
            return Verdict.VERIFIED
        }

        private fun albumVerdict(variant: Variant, metrics: Map<String, Long>, fixtureItems: Long): Verdict {
            fun value(name: String) = metrics[name] ?: 0L
            if (value("options_calls") != 1L || value("items") != fixtureItems) return Verdict.INCOMPLETE_OR_MIXED
            val staged = value("selected_staged") == 1L && value("selected_serial") == 0L &&
                value("staged_us") > 0L && "serial_us" !in metrics
            val serial = value("selected_serial") == 1L && value("selected_staged") == 0L &&
                value("serial_us") > 0L && "staged_us" !in metrics
            if (!staged && !serial) return Verdict.INCOMPLETE_OR_MIXED
            val ready = value("pfs_lane_ready")
            val unready = value("pfs_lane_unready")
            if (serial && value("pfs") == 0L && value("eligible") == 0L && ready == 0L && unready == 0L) {
                return Verdict.UNSUPPORTED_PROFILE
            }
            val expectedReady = if (staged) 2L else 1L
            if (value("pfs") != 1L || value("eligible") != 1L || unready != 0L ||
                ready != expectedReady
            ) return Verdict.INCOMPLETE_OR_MIXED
            return if (staged == (variant == Variant.ALBUM_STAGED)) Verdict.VERIFIED else Verdict.UNEXPECTED_PATH
        }
    }
}

private fun comparisonInfoLogging(): Boolean =
    Log.isLoggable(PerfLog.TAG, Log.INFO) && !Log.isLoggable(PerfLog.TAG, Log.DEBUG) && !PerfLog.isEnabled()

internal suspend fun <T> LiveSendComparisonEvidence?.captureComparisonSend(send: suspend () -> T): T =
    if (this == null) send() else capture(send)
