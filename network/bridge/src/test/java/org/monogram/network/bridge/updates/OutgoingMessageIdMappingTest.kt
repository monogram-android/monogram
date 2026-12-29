package org.monogram.network.bridge.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.monogram.network.bridge.MtprotoUpdate
import uniffi.monogram_mtproto.FfiConverterTypeUpdateEventDto
import uniffi.monogram_mtproto.UpdateEventDto
import java.nio.ByteBuffer

class OutgoingMessageIdMappingTest {
    @Test
    fun typedAndLegacyConfirmationsMapToTheSameUpdate() {
        val event = UpdateEventDto.OutgoingMessageId(Long.MIN_VALUE, 44)
        val converter = FfiConverterTypeUpdateEventDto
        val buffer = ByteBuffer.allocate(converter.allocationSize(event).toInt())
        converter.write(event, buffer)
        buffer.flip()

        val expected = listOf(MtprotoUpdate.OutgoingMessageId(Long.MIN_VALUE, 44))
        assertEquals(expected, converter.read(buffer).toMtprotoUpdates())
        assertEquals(0, buffer.remaining())
        assertEquals(expected, UpdateEventDto.Ignored("UpdateMessageId:${Long.MIN_VALUE}:44").toMtprotoUpdates())
    }

    @Test
    fun invalidConfirmationsDoNotBindPendingSends() {
        assertTrue(UpdateEventDto.OutgoingMessageId(0, 44).toMtprotoUpdates().isEmpty())
        assertTrue(UpdateEventDto.OutgoingMessageId(99, 0).toMtprotoUpdates().isEmpty())
        assertTrue(UpdateEventDto.Ignored("UpdateMessageId:99:0").toMtprotoUpdates().isEmpty())
    }
}
