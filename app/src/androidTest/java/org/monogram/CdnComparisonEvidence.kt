package org.monogram

import org.json.JSONException
import org.json.JSONObject

internal object CdnComparisonEvidence {
    enum class Arm(val argument: String, val bytesPerRequest: Long, val initialWindow: Long) {
        SERIAL("cdn-128k-serial", 128 * 1024L, 1),
        ROLLING("cdn-512k-rolling", 512 * 1024L, 4),
    }

    data class Assessment(
        val result: String,
        val publishedUs: Long? = null,
        val requests: Long? = null,
        val mediaFloodWaits: Long? = null,
    )

    private data class Samples(val count: Long, val sum: Long, val max: Long) {
        fun allEqual(value: Long): Boolean = max == value && sum / count == value && sum % count == 0L
    }

    fun assess(arm: Arm, snapshot: String?): Assessment {
        if (snapshot == null) return Assessment("capture_missing")
        return try {
            assess(arm, JSONObject(snapshot))
        } catch (_: JSONException) {
            Assessment("invalid_snapshot")
        } catch (_: IllegalArgumentException) {
            Assessment("invalid_snapshot")
        }
    }

    private fun assess(arm: Arm, snapshot: JSONObject): Assessment {
        val counters = buildMap {
            val rows = snapshot.getJSONArray("counters")
            for (index in 0 until rows.length()) {
                val row = rows.getJSONArray(index)
                val name = row.getString(0)
                if (name.startsWith(PREFIX) || name in MEDIA_COUNTERS) {
                    require(put(name, number(row.get(1))) == null)
                }
            }
        }
        val ops = buildMap {
            val rows = snapshot.getJSONArray("ops")
            for (index in 0 until rows.length()) {
                val row = rows.getJSONObject(index)
                val name = row.getString("op")
                if (!name.startsWith(PREFIX)) continue
                val samples = Samples(number(row.get("count")), number(row.get("sum_us")), number(row.get("max_us")))
                require(samples.count > 0 && samples.sum >= samples.max)
                require(put(name, samples) == null)
            }
        }
        fun counter(name: String): Long = counters["$PREFIX$name"] ?: 0L
        fun op(name: String): Samples? = ops["$PREFIX$name"]

        if (counter("attempted") == 0L) return Assessment("no_cdn_attempt_or_probe")
        if (counter("attempted") != 1L) return Assessment("mixed_capture")
        if (counter("byte_limit_rejected") != 0L) return Assessment("byte_limit_rejected")
        if (counter("origin_fallback") != 0L) return Assessment("origin_fallback")
        if (counter("reupload_needed") != 0L) return Assessment("reupload_observed")
        if (counter("published") != 1L) return Assessment("cdn_not_published")

        val duration = op("published_us") ?: return Assessment("incomplete_capture")
        val initial = op("initial_window_parts") ?: return Assessment("incomplete_capture")
        val limits = op("requested_limit_bytes") ?: return Assessment("incomplete_capture")
        val replies = op("reply_payload_bytes") ?: return Assessment("incomplete_capture")
        if (initial.count != 1L || !initial.allEqual(arm.initialWindow) || !limits.allEqual(arm.bytesPerRequest)) {
            return Assessment("unexpected_arm")
        }
        if (duration.count != 1L || duration.sum != duration.max || duration.sum == 0L ||
            replies.sum == 0L || replies.max > arm.bytesPerRequest || replies.count > limits.count ||
            limits.count < arm.initialWindow || limits.count != counter("rpc_completions")
        ) {
            return Assessment("incomplete_capture")
        }
        val floodWaits = counters[FLOOD]
        val floodObservation = if (floodWaits != null || counters.containsKey(OTHER_RESPONSE)) floodWaits ?: 0L else null
        return Assessment("verified", duration.sum, limits.count, floodObservation)
    }

    private fun number(value: Any): Long =
        (when (value) {
            is Long -> value
            is Int -> value.toLong()
            else -> null
        })?.takeIf { it >= 0L } ?: throw IllegalArgumentException("Expected a nonnegative integer")

    private const val PREFIX = "comparison.cdn."
    private const val FLOOD = "media.rpc.flood_wait"
    private const val OTHER_RESPONSE = "media.rpc.other_response"
    private val MEDIA_COUNTERS = setOf(FLOOD, OTHER_RESPONSE)
}
