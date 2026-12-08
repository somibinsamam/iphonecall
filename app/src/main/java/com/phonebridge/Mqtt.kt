package com.phonebridge

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Minimal MQTT 3.1.1 client (QoS 0, clean session, last-will, keep-alive, auto-reconnect).
 * No external library, so it behaves the same on Android and in desktop tests.
 */
class Mqtt(
    private val host: String,
    private val port: Int,
    private val tls: Boolean,
    private val clientId: String,
    private val keepAliveSec: Int,
    private val will: Will?,
    private val listener: Listener,
) {
    class Will(val topic: String, val payload: ByteArray, val retain: Boolean)

    interface Listener {
        fun onConnected()
        fun onDisconnected(reason: String?)
        fun onMessage(topic: String, payload: ByteArray)
    }

    private class Packet(val type: Int, val flags: Int, val data: ByteArray)

    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile var isConnected = false
        private set
    @Volatile private var lastTx = 0L
    private var thread: Thread? = null
    private val writeLock = Any()
    private var nextId = 1

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "pb-mqtt").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try { write(byteArrayOf(0xE0.toByte(), 0)) } catch (_: Exception) {}
        closeSocket()
        thread?.interrupt()
    }

    fun publish(topic: String, payload: ByteArray, retain: Boolean = false): Boolean {
        val body = ByteArrayOutputStream()
        writeStr(body, topic)
        body.write(payload)
        return try {
            write(packet(0x30 or (if (retain) 1 else 0), body.toByteArray()))
            true
        } catch (e: Exception) {
            false
        }
    }

    fun subscribe(topic: String): Boolean {
        val body = ByteArrayOutputStream()
        val id = synchronized(writeLock) { val v = nextId; nextId = if (nextId >= 65535) 1 else nextId + 1; v }
        body.write(id shr 8)
        body.write(id and 0xff)
        writeStr(body, topic)
        body.write(0) // QoS 0
        return try {
            write(packet(0x82, body.toByteArray()))
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun runLoop() {
        var backoff = 1000L
        while (running) {
            try {
                val input = connect()
                backoff = 1000L
                isConnected = true
                listener.onConnected()
                readLoop(input)
            } catch (e: Exception) {
                if (running) {
                    isConnected = false
                    listener.onDisconnected(e.message ?: e.javaClass.simpleName)
                }
            } finally {
                isConnected = false
                closeSocket()
            }
            if (!running) break
            try { Thread.sleep(backoff) } catch (_: InterruptedException) {}
            backoff = (backoff * 2).coerceAtMost(30_000L)
        }
    }

    private fun connect(): DataInputStream {
        val raw = Socket()
        raw.connect(InetSocketAddress(host, port), 15_000)
        raw.tcpNoDelay = true
        val s: Socket = if (tls) {
            val f = SSLSocketFactory.getDefault() as SSLSocketFactory
            val ssl = f.createSocket(raw, host, port, true) as SSLSocket
            // Check the certificate belongs to this host during the handshake.
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            ssl.soTimeout = 15_000
            ssl.startHandshake()
            // Second check with Android's own verifier (on desktop Java this verifier always says no).
            val onAndroid = System.getProperty("java.vendor")?.contains("Android") == true
            if (onAndroid && !HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                ssl.close()
                throw IOException("TLS certificate does not match $host")
            }
            ssl
        } else raw
        s.soTimeout = 15_000
        socket = s
        out = BufferedOutputStream(s.getOutputStream())

        val body = ByteArrayOutputStream()
        writeStr(body, "MQTT")
        body.write(4) // protocol level 3.1.1
        var flags = 0x02 // clean session
        if (will != null) flags = flags or 0x04 or (if (will.retain) 0x20 else 0)
        body.write(flags)
        body.write(keepAliveSec shr 8)
        body.write(keepAliveSec and 0xff)
        writeStr(body, clientId)
        if (will != null) {
            writeStr(body, will.topic)
            body.write(will.payload.size shr 8)
            body.write(will.payload.size and 0xff)
            body.write(will.payload)
        }
        write(packet(0x10, body.toByteArray()))

        val input = DataInputStream(BufferedInputStream(s.getInputStream()))
        val ack = readPacket(input, 15_000) ?: throw IOException("No answer from the MQTT broker")
        if (ack.type != 2 || ack.data.size < 2) throw IOException("Unexpected reply from the MQTT broker")
        val rc = ack.data[1].toInt()
        if (rc != 0) throw IOException("MQTT broker refused the connection (code $rc)")
        return input
    }

    private fun readLoop(input: DataInputStream) {
        var lastRx = System.currentTimeMillis()
        while (running) {
            val p = readPacket(input, 10_000)
            val now = System.currentTimeMillis()
            if (p != null) {
                lastRx = now
                when (p.type) {
                    3 -> onPublish(p)
                    else -> {} // CONNACK, SUBACK, PINGRESP: nothing to do
                }
            }
            if (now - lastTx >= keepAliveSec * 500L) write(byteArrayOf(0xC0.toByte(), 0)) // PINGREQ
            if (now - lastRx > keepAliveSec * 1500L) throw IOException("MQTT keep-alive timeout")
        }
    }

    private fun onPublish(p: Packet) {
        val d = p.data
        if (d.size < 2) return
        val tl = ((d[0].toInt() and 0xff) shl 8) or (d[1].toInt() and 0xff)
        if (d.size < 2 + tl) return
        val topic = String(d, 2, tl, Charsets.UTF_8)
        var pos = 2 + tl
        val qos = (p.flags shr 1) and 3
        if (qos > 0) {
            if (d.size < pos + 2) return
            if (qos == 1) write(byteArrayOf(0x40, 2, d[pos], d[pos + 1])) // PUBACK
            pos += 2
        }
        listener.onMessage(topic, d.copyOfRange(pos, d.size))
    }

    /** Returns null if nothing arrived within [idleMs] (at a packet boundary). */
    private fun readPacket(input: DataInputStream, idleMs: Int): Packet? {
        val s = socket ?: throw IOException("closed")
        s.soTimeout = idleMs
        val b0 = try { input.read() } catch (e: SocketTimeoutException) { return null }
        if (b0 < 0) throw EOFException("Connection closed by the MQTT broker")
        s.soTimeout = 30_000
        var mult = 1
        var len = 0
        var count = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("Connection closed by the MQTT broker")
            len += (b and 127) * mult
            mult *= 128
            count++
            if ((b and 128) == 0) break
            if (count >= 4) throw IOException("Bad MQTT packet length")
        }
        val data = ByteArray(len)
        input.readFully(data)
        return Packet(b0 shr 4, b0 and 0x0f, data)
    }

    private fun write(bytes: ByteArray) {
        synchronized(writeLock) {
            val o = out ?: throw IOException("not connected")
            o.write(bytes)
            o.flush()
            lastTx = System.currentTimeMillis()
        }
    }

    private fun closeSocket() {
        synchronized(writeLock) { out = null }
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    private fun packet(header: Int, body: ByteArray): ByteArray {
        val b = ByteArrayOutputStream(body.size + 5)
        b.write(header)
        var x = body.size
        do {
            var e = x % 128
            x /= 128
            if (x > 0) e = e or 128
            b.write(e)
        } while (x > 0)
        b.write(body)
        return b.toByteArray()
    }

    private fun writeStr(b: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        b.write(bytes.size shr 8)
        b.write(bytes.size and 0xff)
        b.write(bytes)
    }
}
