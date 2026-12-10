package com.tapdesk

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/**
 * TCP connection to the PC agent. Input messages go out in order from a single writer thread.
 * bitrate: Mbit/s, fps, height: 0 = the PC monitor's native resolution.
 */
class Connection(
    private val address: String,
    private val port: Int,
    private val password: String,
    private val bitrate: Int,
    private val fps: Int,
    private val height: Int,
) {
    private val socket = Socket()
    private val writer = Executors.newSingleThreadExecutor()
    lateinit var input: DataInputStream
        private set
    private lateinit var output: DataOutputStream

    fun open() {
        socket.connect(InetSocketAddress(address, port), 5000)
        socket.tcpNoDelay = true
        input = DataInputStream(BufferedInputStream(socket.getInputStream(), 1 shl 16))
        output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        val s = password.toByteArray()
        output.write("TPD1".toByteArray())
        output.writeByte(s.size)
        output.write(s)
        output.writeByte(bitrate)
        output.writeByte(fps)
        output.writeShort(height)
        output.flush()
        if (input.readUnsignedByte() != 1) throw WrongPassword()
    }

    private fun send(block: DataOutputStream.() -> Unit) {
        // Messages sent before the connection is up (before open() returns) are skipped.
        if (writer.isShutdown || !::output.isInitialized) return
        writer.execute {
            try {
                output.block()
                output.flush()
            } catch (_: IOException) {
            }
        }
    }

    /** sc: set-1 scancode; extended keys are 0xE0xx. */
    fun key(sc: Int, down: Boolean) = send { writeByte(1); writeShort(sc); writeByte(if (down) 1 else 0) }

    fun mouseMove(dx: Int, dy: Int) = send {
        writeByte(2); writeShort(dx.coerceIn(-32768, 32767)); writeShort(dy.coerceIn(-32768, 32767))
    }

    /** button: 0 left, 1 right, 2 middle */
    fun mouseButton(button: Int, down: Boolean) = send { writeByte(3); writeByte(button); writeByte(if (down) 1 else 0) }

    fun wheel(amount: Int) = send { writeByte(4); writeShort(amount) }

    /** Round-trip measurement: the PC sends this timestamp back through the video queue. */
    fun ping() = send { writeByte(6); writeLong(System.nanoTime()) }

        /** Switches to the next monitor on the PC (when there is more than one). */
    fun nextScreen() = send { writeByte(8) }

    /** Quality change while streaming: the PC restarts the encoder with these settings. */
    fun requestQuality(s: Level) = send { writeByte(7); writeByte(s.bitrate); writeByte(s.fps); writeShort(s.height) }

    fun typeText(message: String) {
        val b = message.toByteArray()
        if (b.isEmpty() || b.size > 65535) return
        send { writeByte(5); writeShort(b.size); write(b) }
    }

    fun close() {
        writer.shutdown()
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }
}

class WrongPassword : IOException("wrong password")
