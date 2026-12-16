package org.monogram

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class CdnComparisonEvidenceTest {
    @Test
    fun acceptsBothSingleCompletedArms() {
        for (arm in CdnComparisonEvidence.Arm.entries) {
            assertEquals(
                CdnComparisonEvidence.Assessment("verified", publishedUs = 17L, requests = 8L, mediaFloodWaits = 0L),
                CdnComparisonEvidence.assess(arm, payload(arm).toString()),
            )
        }
    }

    @Test
    fun rejectsOriginFallbackEvenIfAnOutputWasProduced() {
        val data = payload(serial)
        data.getJSONArray("counters").put(counter("comparison.cdn.origin_fallback", 1))
        assertEquals("origin_fallback", CdnComparisonEvidence.assess(serial, data.toString()).result)
    }

    @Test
    fun rejectsWrongArmAndIncompleteResponseCounts() {
        val data = payload(serial)
        assertEquals("unexpected_arm", CdnComparisonEvidence.assess(rolling, data.toString()).result)
        data.getJSONArray("counters").put(2, counter("comparison.cdn.rpc_completions", 7))
        assertEquals("incomplete_capture", CdnComparisonEvidence.assess(serial, data.toString()).result)
    }

    @Test
    fun rejectsMixedCapturesAndDuplicateCounterRows() {
        val data = payload(serial)
        data.getJSONArray("counters").put(0, counter("comparison.cdn.attempted", 2))
        assertEquals("mixed_capture", CdnComparisonEvidence.assess(serial, data.toString()).result)
        data.getJSONArray("counters").put(counter("comparison.cdn.attempted", 2))
        assertEquals("invalid_snapshot", CdnComparisonEvidence.assess(serial, data.toString()).result)
    }

    @Test
    fun distinguishesMissingRecorderAndMissingCdnPath() {
        assertEquals("capture_missing", CdnComparisonEvidence.assess(serial, null).result)
        val data = JSONObject().put("ops", JSONArray()).put("counters", JSONArray())
        assertEquals("no_cdn_attempt_or_probe", CdnComparisonEvidence.assess(serial, data.toString()).result)
    }

    private fun payload(arm: CdnComparisonEvidence.Arm): JSONObject {
        val size = arm.bytesPerRequest
        return JSONObject()
            .put(
                "counters",
                JSONArray()
                    .put(counter("comparison.cdn.attempted", 1))
                    .put(counter("comparison.cdn.published", 1))
                    .put(counter("comparison.cdn.rpc_completions", 8))
                    .put(counter("media.rpc.other_response", 8)),
            )
            .put(
                "ops",
                JSONArray()
                    .put(op("initial_window_parts", 1, arm.initialWindow, arm.initialWindow))
                    .put(op("requested_limit_bytes", 8, size * 8, size))
                    .put(op("reply_payload_bytes", 8, size * 7 + 1, size))
                    .put(op("published_us", 1, 17, 17)),
            )
    }

    private fun counter(name: String, value: Long): JSONArray = JSONArray().put(name).put(value)

    private fun op(name: String, count: Long, sum: Long, max: Long): JSONObject =
        JSONObject().put("op", "comparison.cdn.$name").put("count", count).put("sum_us", sum).put("max_us", max)

    private val serial = CdnComparisonEvidence.Arm.SERIAL
    private val rolling = CdnComparisonEvidence.Arm.ROLLING
}
