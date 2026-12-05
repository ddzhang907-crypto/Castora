package com.echo.xcast.receiver

import android.os.Build
import android.os.ParcelFileDescriptor
import java.net.DatagramSocket
import java.nio.ByteBuffer

// Kept at this JVM name for the native xcast_udp binding.
internal object NativeUdp {
    private val loaded = runCatching { System.loadLibrary("xcast_udp") }.isSuccess
    fun openSocket(socket: DatagramSocket, retainBorrowed: (ParcelFileDescriptor) -> Unit): Long = if (!loaded) 0 else runCatching {
        val descriptor = ParcelFileDescriptor.fromDatagramSocket(socket) ?: return@runCatching 0L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) descriptor.use { open(it.fd) }
        else {
            retainBorrowed(descriptor)
            open(descriptor.fd) // Native dup is owned and closed exclusively by the reader.
        }
    }.getOrDefault(0)
    private external fun open(fd: Int): Long
    external fun receive(handle: Long, data: ByteBuffer, metadata: LongArray): Int
    external fun close(handle: Long)
}
