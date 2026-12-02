package com.javcabr.printerbridge.usb

import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * A simulated Klipper board for tests: a TCP connection to `tools/klipper_sim_mcu_bridge.py`, which runs Klipper's own
 * firmware (the "linux process" MCU built from a Klipper checkout) and relays its serial port. klippy talks to it through
 * the same raw-byte relay as to a real board, so this exercises the relay, the Python/Kotlin byte handling, klippy's
 * identify/config/clock-sync handshake and real-time timing with real Klipper firmware. On the emulator the laptop is
 * `10.0.2.2`. The host MCU has no GPIO, so the test config has no pins ([com.javcabr.printerbridge.printer.KlipperPaths.simUsbConfig]).
 */
class SimKlipperUsbIo(address: String) : UsbIo, CdcControl {
    private val socket = Socket()
    @Volatile private var closed = false

    init {
        val host = address.substringBeforeLast(':')
        val port = address.substringAfterLast(':').toIntOrNull() ?: throw IOException("sim MCU address must be host:port, got '$address'")
        try { socket.connect(InetSocketAddress(host, port), 3000) }
        catch (e: IOException) { throw IOException("cannot reach the simulated Klipper MCU at $address (run tools/klipper_sim_mcu_bridge.py, and for the emulator adb reverse/10.0.2.2): ${e.message}", e) }
        socket.tcpNoDelay = true
        Log.i(TAG, "connected to simulated Klipper MCU at $address")
    }

    override fun maxPacketSize() = 64
    override fun controlOut(request: Int, value: Int, index: Int, timeoutMs: Int) = 0
    override fun controlIn(request: Int, value: Int, index: Int, length: Int, timeoutMs: Int): ByteArray? = ByteArray(length)
    override fun setLineCoding(baud: Int) = true
    override fun setControlLines(dtr: Boolean, rts: Boolean) = true

    override fun bulkRead(size: Int, timeoutMs: Int): ByteArray {
        if (closed) throw IOException("closed")
        socket.soTimeout = timeoutMs.coerceAtLeast(1)
        val buf = ByteArray(size)
        return try {
            val n = socket.getInputStream().read(buf)
            if (n < 0) throw IOException("simulated MCU closed the connection")
            buf.copyOf(n)
        } catch (e: SocketTimeoutException) { ByteArray(0) }
    }

    override fun bulkWrite(data: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        return try { socket.getOutputStream().write(data); socket.getOutputStream().flush(); data.size } catch (e: IOException) { -1 }
    }

    override fun close() { closed = true; try { socket.close() } catch (_: IOException) {} }

    companion object { const val TAG = "PrinterBridge.simklipper" }
}
