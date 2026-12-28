package com.neoiptv.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.Timer
import java.util.TimerTask
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// QR contains only an expiring, single-use local session; never an IPTV account.
internal class PairTicket(
    val address: Inet4Address,
    val port: Int,
    val token: ByteArray,
    val key: ByteArray
) {
    fun asQrText(): String = Uri.Builder()
        .scheme("neoiptv").authority("pair")
        .appendQueryParameter("v", "1")
        .appendQueryParameter("ip", address.hostAddress)
        .appendQueryParameter("p", port.toString())
        .appendQueryParameter("t", encode(token))
        .appendQueryParameter("k", encode(key)).build().toString()

    companion object {
        private val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, FLAGS)

        fun parse(text: String): PairTicket? = runCatching {
            require(text.length <= 1024)
            val uri = Uri.parse(text)
            require(uri.scheme == "neoiptv" && uri.encodedAuthority == "pair" &&
                uri.path.isNullOrEmpty() && uri.fragment == null &&
                uri.getQueryParameter("v") == "1")
            val ip = requireNotNull(uri.getQueryParameter("ip"))
            val parts = ip.split(".")
            require(parts.size == 4)
            val bytes = parts.map {
                require(it.matches(Regex("[0-9]{1,3}")))
                val n = it.toInt()
                require(n in 0..255)
                n.toByte()
            }.toByteArray()
            val address = InetAddress.getByAddress(bytes) as Inet4Address
            require(address.isSiteLocalAddress)
            val port = requireNotNull(uri.getQueryParameter("p")).toInt()
            require(port in 1024..65535)
            val token = Base64.decode(requireNotNull(uri.getQueryParameter("t")), FLAGS)
            val key = Base64.decode(requireNotNull(uri.getQueryParameter("k")), FLAGS)
            require(token.size == 16 && key.size == 32)
            PairTicket(address, port, token, key)
        }.getOrNull()
    }
}

internal object TvPairing {
    const val SESSION_SECONDS = 180
    private const val MAGIC = 0x4E505131
    private const val MAX_FRAME = 65_536
    private const val REQUEST: Byte = 1
    private const val ACK: Byte = 2
    private val random = SecureRandom()

    private fun randomBytes(size: Int) = ByteArray(size).also { random.nextBytes(it) }

    fun localAddress(context: Context): Inet4Address? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        for (network in manager.allNetworks) {
            val capabilities = manager.getNetworkCapabilities(network) ?: continue
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val addresses = manager.getLinkProperties(network)?.linkAddresses.orEmpty()
            for (entry in addresses) {
                val ip = entry.address as? Inet4Address ?: continue
                if (ip.isSiteLocalAddress) return ip
            }
        }
        return null
    }

    fun validSource(source: Source): Boolean {
        val parsed = source.address.toHttpUrlOrNull() ?: return false
        if (source.name.isBlank() || source.name.length > 120 ||
            source.address.length > 12_000 || parsed.host.isBlank() ||
            source.user.length > 1024 || source.password.length > 1024) return false
        return !source.xtream || (source.user.isNotBlank() && source.password.isNotBlank())
    }

    fun qrBitmap(ticket: PairTicket, size: Int = 512): Bitmap {
        val matrix = QRCodeWriter().encode(ticket.asQrText(), BarcodeFormat.QR_CODE, size, size,
            mapOf(EncodeHintType.MARGIN to 4, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
        val pixels = IntArray(matrix.width * matrix.height)
        for (y in 0 until matrix.height) {
            for (x in 0 until matrix.width) {
                pixels[y * matrix.width + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    }

    fun open(context: Context): Server {
        val address = localAddress(context) ?: throw IOException("Yerel ağ bulunamadı")
        val listener = ServerSocket()
        try {
            // Only listen on the TV's private Wi-Fi/Ethernet IP, not every interface.
            listener.bind(InetSocketAddress(address, 0))
            listener.soTimeout = 1000
            return Server(listener, PairTicket(address, listener.localPort, randomBytes(16), randomBytes(32)))
        } catch (e: Exception) {
            runCatching { listener.close() }
            throw e
        }
    }

    private fun writeFrame(socket: Socket, ticket: PairTicket, direction: Byte, data: JSONObject) {
        val plain = data.toString().toByteArray(Charsets.UTF_8)
        require(plain.size <= MAX_FRAME - 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = randomBytes(12)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ticket.key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(ticket.token + byteArrayOf(direction))
        val encrypted = cipher.doFinal(plain)
        val out = DataOutputStream(socket.getOutputStream())
        out.writeInt(MAGIC)
        out.write(ticket.token)
        out.write(iv)
        out.writeInt(encrypted.size)
        out.write(encrypted)
        out.flush()
    }

    private fun readFrame(socket: Socket, ticket: PairTicket, direction: Byte): JSONObject {
        val input = DataInputStream(socket.getInputStream())
        require(input.readInt() == MAGIC)
        val token = ByteArray(16)
        input.readFully(token)
        require(MessageDigest.isEqual(ticket.token, token))
        val iv = ByteArray(12)
        input.readFully(iv)
        val size = input.readInt()
        require(size in 16..MAX_FRAME)
        val encrypted = ByteArray(size)
        input.readFully(encrypted)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(ticket.key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(ticket.token + byteArrayOf(direction))
        return JSONObject(String(cipher.doFinal(encrypted), Charsets.UTF_8))
    }

    // No remote service; the phone sends only to the scanned private address.
    fun send(ticket: PairTicket, source: Source) {
        require(validSource(source))
        val payload = JSONObject().put("name", source.name).put("xtream", source.xtream)
            .put("address", source.address).put("user", if (source.xtream) source.user else "")
            .put("password", if (source.xtream) source.password else "")
        Socket().use { socket ->
            // A malicious or stalled peer cannot keep the phone waiting indefinitely.
            val timeout = Timer("neo-pair-timeout", true)
            timeout.schedule(object : TimerTask() {
                override fun run() { runCatching { socket.close() } }
            }, 15_000L)
            try {
                socket.connect(InetSocketAddress(ticket.address, ticket.port), 5000)
                socket.soTimeout = 8000
                writeFrame(socket, ticket, REQUEST, payload)
                require(readFrame(socket, ticket, ACK).getBoolean("received"))
            } finally { timeout.cancel() }
        }
    }

    internal class Server(
        private val listener: ServerSocket,
        val ticket: PairTicket
    ) : AutoCloseable {
        private val expiresAt = SystemClock.elapsedRealtime() + SESSION_SECONDS * 1000L
        @Volatile private var closed = false
        private val lock = Any()
        private var active: Socket? = null

        // A successfully decrypted account consumes the session, even if TV rejects it.
        fun awaitAccount(): Source? {
            var invalid = 0
            try {
                while (!closed && SystemClock.elapsedRealtime() < expiresAt && invalid < 16) {
                    val socket = try { listener.accept() }
                    catch (_: SocketTimeoutException) { continue }
                    catch (_: IOException) { return null }
                    synchronized(lock) {
                        if (closed) {
                            runCatching { socket.close() }
                            return null
                        }
                        active = socket
                    }
                    try {
                        socket.soTimeout = 4000
                        require(socket.inetAddress is Inet4Address && socket.inetAddress.isSiteLocalAddress)
                        val data = readFrame(socket, ticket, REQUEST)
                        val xtream = data.getBoolean("xtream")
                        val account = Source(UUID.randomUUID().toString(), data.getString("name").trim(),
                            xtream, data.getString("address").trim(),
                            if (xtream) data.getString("user") else "",
                            if (xtream) data.getString("password") else "")
                        require(validSource(account))
                        require(!closed && SystemClock.elapsedRealtime() < expiresAt)
                        writeFrame(socket, ticket, ACK, JSONObject().put("received", true))
                        return account
                    } catch (_: Exception) {
                        invalid++
                    } finally {
                        runCatching { socket.close() }
                        synchronized(lock) { if (active === socket) active = null }
                    }
                }
                return null
            } finally { close() }
        }

        override fun close() {
            synchronized(lock) {
                closed = true
                runCatching { listener.close() }
                runCatching { active?.close() }
                active = null
            }
        }
    }
}
