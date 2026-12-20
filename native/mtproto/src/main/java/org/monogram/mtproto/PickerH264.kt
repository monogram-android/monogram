package org.monogram.mtproto

import android.graphics.Bitmap
import androidx.annotation.Keep
import java.nio.ByteBuffer

@Keep
object PickerH264 {
    private val loaded by lazy {
        try {
            System.loadLibrary("monogram_mtproto")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    fun open(): Long = if (loaded) create() else 0L

    external fun decode(handle: Long, packet: ByteBuffer, size: Int, backBuffer: Bitmap?): Int

    external fun destroy(handle: Long)

    private external fun create(): Long
}
