package org.monogram.mtproto

import uniffi.monogram_mtproto.MtprotoException
import uniffi.monogram_mtproto.VpxFrame
import uniffi.monogram_mtproto.createVpxDecoder
import uniffi.monogram_mtproto.decodeVpxAlphaPacket
import uniffi.monogram_mtproto.decodeVpxAlphaPacketSized
import uniffi.monogram_mtproto.decodeVpxPacket
import uniffi.monogram_mtproto.decodeVpxPacketSized
import uniffi.monogram_mtproto.destroyVpxDecoder
import uniffi.monogram_mtproto.uniffiEnsureInitialized

/** Slim libvpx VP9 decode for video stickers. */
object VpxNative {
    init {
        runCatching {
            MtprotoNativeLoader.loadOrStub()
            uniffiEnsureInitialized()
        }
    }

    @Throws(MtprotoException::class)
    fun create(): Long = createVpxDecoder().toLong()

    fun destroy(handle: Long) {
        runCatching { destroyVpxDecoder(handle.toULong()) }
    }

    @Throws(MtprotoException::class)
    fun decode(handle: Long, packet: ByteArray, maxSide: Int? = null): VpxFrame? =
        if (maxSide == null) decodeVpxPacket(handle.toULong(), packet)
        else decodeVpxPacketSized(handle.toULong(), packet, maxSide.coerceAtLeast(1).toUInt())

    @Throws(MtprotoException::class)
    fun decodeAlpha(handle: Long, packet: ByteArray, maxSide: Int? = null) =
        if (maxSide == null) decodeVpxAlphaPacket(handle.toULong(), packet)
        else decodeVpxAlphaPacketSized(handle.toULong(), packet, maxSide.coerceAtLeast(1).toUInt())
}
