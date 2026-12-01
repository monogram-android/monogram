package org.monogram.network.bridge.updates

import org.junit.Assert.assertEquals
import org.junit.Test
import org.monogram.core.models.PeerId
import org.monogram.network.bridge.MtprotoUpdate
import uniffi.monogram_mtproto.UpdateEventDto

class ChannelDifferenceMappingTest {
    @Test
    fun channelDifferenceInvalidationMarkerSurvivesMapping() {
        assertEquals(
            listOf(MtprotoUpdate.Ignored("channel_difference_too_long:-10042")),
            UpdateEventDto.Ignored("channel_difference_too_long:-10042").toMtprotoUpdates(),
        )
    }

    @Test
    fun channelHistoryLostUsesExistingHistoryInvalidation() {
        assertEquals(
            listOf(MtprotoUpdate.Ignored("channel_difference_too_long:-10042")),
            UpdateEventDto.ChannelHistoryLost(-10042L).toMtprotoUpdates(),
        )
    }

    @Test
    fun messagePinsChangedTargetsTheAffectedDialog() {
        assertEquals(
            listOf(MtprotoUpdate.MessagePinsChanged(PeerId(-10042L))),
            UpdateEventDto.MessagePinsChanged(-10042L).toMtprotoUpdates(),
        )
    }
}
