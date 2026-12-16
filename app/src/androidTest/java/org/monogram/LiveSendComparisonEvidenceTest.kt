package org.monogram

import android.os.Bundle
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.LiveSendComparisonEvidence.Fixture
import org.monogram.LiveSendComparisonEvidence.Variant
import org.monogram.LiveSendComparisonEvidence.Verdict

class LiveSendComparisonEvidenceTest {
    @Test
    fun requiresMatchingVariantAndArtifactAttestation() {
        val arguments = Bundle()
        assertNull(LiveSendComparisonEvidence.fromArguments(arguments, Fixture.UPLOAD))

        arguments.putString("liveSendComparisonVariant", "album-staged")
        assertThrows(AssertionError::class.java) { LiveSendComparisonEvidence.fromArguments(arguments, Fixture.UPLOAD) }

        arguments.putString("liveSendComparisonVariant", "upload-refill")
        val failure = assertThrows(AssertionError::class.java) {
            LiveSendComparisonEvidence.fromArguments(arguments, Fixture.UPLOAD)
        }
        assertTrue(failure.message.orEmpty().contains("liveSendComparisonArtifactVerified=true"))
    }

    @Test
    fun recordsOneSendAndRestoresBeforeReturningOrPropagatingTimeout() {
        val events = mutableListOf<String>()
        val evidence = LiveSendComparisonEvidence(
            Variant.UPLOAD_REFILL,
            setRecording = { events += "recording=$it" },
            snapshotAndReset = {
                events += "snapshot"
                """{"counters":[],"ops":[]}"""
            },
            infoLogging = { true },
        )
        val result = runBlocking {
            evidence.capture {
                events += "send"
                42
            }
        }
        assertEquals(42, result)
        assertEquals(listOf("recording=true", "snapshot", "send", "snapshot", "recording=false"), events)

        events.clear()
        assertThrows(TimeoutCancellationException::class.java) {
            runBlocking<Unit> {
                evidence.capture<Unit> {
                    events += "send"
                    withTimeout(1L) { awaitCancellation() }
                }
            }
        }
        assertEquals(listOf("recording=true", "snapshot", "send", "recording=false"), events)
    }

    @Test
    fun failedPreflightDoesNotEnterSend() {
        val events = mutableListOf<Boolean>()
        val evidence = LiveSendComparisonEvidence(
            Variant.ALBUM_SERIAL,
            setRecording = { events += it },
            snapshotAndReset = { "{}" }, // Native serialization failures can return an empty object.
            infoLogging = { true },
        )
        val failure = assertThrows(AssertionError::class.java) {
            runBlocking { evidence.capture { throw AssertionError("send reached") } }
        }
        assertEquals("Could not open the native comparison recorder", failure.message)
        assertEquals(listOf(true, false), events)
    }

    @Test
    fun rejectsLogPreflightBeforeTouchingTheRecorder() {
        val evidence = LiveSendComparisonEvidence(
            Variant.UPLOAD_BARRIER,
            setRecording = { throw AssertionError("recorder reached") },
            snapshotAndReset = { throw AssertionError("snapshot reached") },
            infoLogging = { false },
        )
        assertThrows(IllegalStateException::class.java) {
            runBlocking<Unit> { evidence.capture { throw AssertionError("send reached") } }
        }
    }

    @Test
    fun verifiesUploadVariantsAndRejectsMissingOrMixedEvidence() {
        val ops = mapOf(
            "part_bytes" to 250_000L, "parts_total" to 400L, "in_flight" to 4L,
            "first_window_parts" to 4L, "completed_us" to 99L,
        )
        val counters = mapOf("entered" to 1L, "big_part_rpc" to 1L, "windows_started" to 100L, "windows_drained" to 100L)
        fun assess(variant: Variant, snapshot: String?) = LiveSendComparisonEvidence.assess(variant, snapshot, 100_000_000L)

        val barrier = snapshot(Fixture.UPLOAD, counters, ops)
        val refill = snapshot(Fixture.UPLOAD, counters + ("refills_dispatched" to 7L), ops)
        assertEquals(Verdict.VERIFIED, assess(Variant.UPLOAD_REFILL, refill).verdict)
        assertEquals(Verdict.VERIFIED, assess(Variant.UPLOAD_BARRIER, barrier).verdict)
        assertEquals(0L, assess(Variant.UPLOAD_BARRIER, barrier).metrics.getValue("refills_dispatched"))
        assertEquals(Verdict.UNEXPECTED_PATH, assess(Variant.UPLOAD_REFILL, barrier).verdict)
        assertEquals(Verdict.UNEXPECTED_PATH, assess(Variant.UPLOAD_BARRIER, refill).verdict)
        assertEquals(Verdict.PROBE_MISSING, assess(Variant.UPLOAD_REFILL, """{"ops":[],"counters":[]}""").verdict)
        assertEquals(Verdict.INCOMPLETE_OR_MIXED, assess(Variant.UPLOAD_REFILL, snapshot(Fixture.UPLOAD, counters + ("entered" to 2L), ops)).verdict)
        val mixedTiming = refill.replace(""""count":1,"sum_us":99""", """"count":2,"sum_us":99""")
        assertEquals(Verdict.INVALID_SNAPSHOT, assess(Variant.UPLOAD_REFILL, mixedTiming).verdict)
        val partial = snapshot(Fixture.UPLOAD, counters - "windows_drained", ops)
        assertEquals(Verdict.INCOMPLETE_OR_MIXED, assess(Variant.UPLOAD_BARRIER, partial).verdict)
        assertTrue("refills_dispatched" !in assess(Variant.UPLOAD_BARRIER, partial).metrics)
        val truncated = snapshot(Fixture.UPLOAD, counters + mapOf("windows_started" to 1L, "windows_drained" to 1L), ops)
        assertEquals(Verdict.INCOMPLETE_OR_MIXED, assess(Variant.UPLOAD_BARRIER, truncated).verdict)
    }

    @Test
    fun verifiesEligibleAlbumPathsAndDistinguishesUnsupportedProfile() {
        val options = mapOf("options_calls" to 1L)
        val eligible = options + mapOf("pfs" to 1L, "eligible" to 1L)
        val staged = eligible + mapOf("selected_staged" to 1L, "pfs_lane_ready" to 2L)
        val serial = eligible + mapOf("selected_serial" to 1L, "pfs_lane_ready" to 1L)
        val stagedOps = mapOf("items" to 10L, "staged_us" to 51L)
        val serialOps = mapOf("items" to 10L, "serial_us" to 53L)
        fun assess(variant: Variant, counters: Map<String, Long>, ops: Map<String, Long>) =
            LiveSendComparisonEvidence.assess(variant, snapshot(Fixture.ALBUM, counters, ops), 10)

        assertEquals(Verdict.VERIFIED, assess(Variant.ALBUM_STAGED, staged, stagedOps).verdict)
        assertEquals(Verdict.VERIFIED, assess(Variant.ALBUM_SERIAL, serial, serialOps).verdict)
        assertEquals(Verdict.UNEXPECTED_PATH, assess(Variant.ALBUM_STAGED, serial, serialOps).verdict)
        assertEquals(Verdict.INCOMPLETE_OR_MIXED, assess(Variant.ALBUM_STAGED, staged + ("pfs_lane_ready" to 1L), stagedOps).verdict)
        assertEquals(Verdict.UNSUPPORTED_PROFILE, assess(Variant.ALBUM_SERIAL, options + ("selected_serial" to 1L), serialOps).verdict)

        val evidence = assess(Variant.ALBUM_STAGED, staged + ("unrecognized" to 42L), stagedOps + ("private" to 79L))
        assertEquals(Verdict.VERIFIED, evidence.verdict)
        assertTrue("unrecognized" !in evidence.metrics && "private" !in evidence.metrics)
    }

    private fun snapshot(fixture: Fixture, counters: Map<String, Long>, ops: Map<String, Long>): String {
        val counterRows = counters.entries.joinToString(",") { (name, value) -> """["${fixture.scope}.$name",$value]""" }
        val opRows = ops.entries.joinToString(",") { (name, value) ->
            """{"op":"${fixture.scope}.$name","count":1,"sum_us":$value,"max_us":$value,"samples":[]}"""
        }
        return """{"counters":[$counterRows],"ops":[$opRows]}"""
    }
}
