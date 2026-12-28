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
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.ByteArrayInputStream
import java.io.InputStream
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
    // An ordinary camera sees an HTTP URL. The secret is in the fragment,
    // which browsers do not send with the HTTP page request.
    fun asQrText(): String = Uri.Builder()
        .scheme("http").encodedAuthority("${address.hostAddress}:$port").path("/pair")
        .encodedFragment("v=1&t=${encode(token)}&k=${encode(key)}")
        .build().toString()

    companion object {
        private val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        private fun encode(bytes: ByteArray) = Base64.encodeToString(bytes, FLAGS)

        fun parse(text: String): PairTicket? = runCatching {
            require(text.length <= 1024)
            val uri = Uri.parse(text)
            val params: Uri
            val ip: String
            val port: Int
            if (uri.scheme == "http") {
                require(uri.path == "/pair" && uri.encodedQuery == null && uri.userInfo == null)
                ip = requireNotNull(uri.host)
                port = uri.port
                require(uri.encodedAuthority == "$ip:$port")
                params = Uri.parse("neoiptv://pair?" + requireNotNull(uri.encodedFragment))
            } else {
                // Previous 3.8 app-only QR codes remain readable by the 3.9 phone app.
                require(uri.scheme == "neoiptv" && uri.encodedAuthority == "pair" &&
                    uri.path.isNullOrEmpty() && uri.fragment == null)
                params = uri
                ip = requireNotNull(params.getQueryParameter("ip"))
                port = requireNotNull(params.getQueryParameter("p")).toInt()
            }
            require(params.getQueryParameter("v") == "1")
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
            require(port in 1024..65535)
            val token = Base64.decode(requireNotNull(params.getQueryParameter("t")), FLAGS)
            val key = Base64.decode(requireNotNull(params.getQueryParameter("k")), FLAGS)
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

    private fun makeFrame(ticket: PairTicket, direction: Byte, data: JSONObject): ByteArray {
        val plain = data.toString().toByteArray(Charsets.UTF_8)
        require(plain.size <= MAX_FRAME - 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val iv = randomBytes(12)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ticket.key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(ticket.token + byteArrayOf(direction))
        val encrypted = cipher.doFinal(plain)
        val buffer = ByteArrayOutputStream()
        val out = DataOutputStream(buffer)
        out.writeInt(MAGIC)
        out.write(ticket.token)
        out.write(iv)
        out.writeInt(encrypted.size)
        out.write(encrypted)
        out.flush()
        return buffer.toByteArray()
    }

    private fun writeFrame(socket: Socket, ticket: PairTicket, direction: Byte, data: JSONObject) {
        socket.getOutputStream().apply { write(makeFrame(ticket, direction, data)); flush() }
    }

    private fun readFrame(stream: InputStream, ticket: PairTicket, direction: Byte): JSONObject {
        val input = DataInputStream(stream)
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
                require(readFrame(socket.getInputStream(), ticket, ACK).getBoolean("received"))
            } finally { timeout.cancel() }
        }
    }

    private fun accountFrom(data: JSONObject): Source {
        val xtream = data.getBoolean("xtream")
        val account = Source(UUID.randomUUID().toString(), data.getString("name").trim(),
            xtream, data.getString("address").trim(),
            if (xtream) data.getString("user") else "",
            if (xtream) data.getString("password") else "")
        require(validSource(account))
        return account
    }

    // Strict, one-request HTTP parser; no file serving, redirects, cookies or CORS.
    private fun line(input: InputStream, limit: Int): String {
        val out = ByteArrayOutputStream()
        while (out.size() < limit) {
            val c = input.read()
            if (c < 0) throw IOException("Incomplete HTTP request")
            if (c == 13) {
                require(input.read() == 10)
                return out.toString("US-ASCII")
            }
            require(c == 9 || c in 32..126)
            out.write(c)
        }
        throw IOException("HTTP line too long")
    }

    private fun respond(socket: Socket, status: String, type: String, body: ByteArray) {
        val headers = "HTTP/1.1 $status\r\n" +
            "Content-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Connection: close\r\nCache-Control: no-store, max-age=0\r\n" +
            "Referrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\n" +
            "X-Frame-Options: DENY\r\n" +
            "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; " +
            "style-src 'unsafe-inline'; connect-src 'self'; form-action 'none'; " +
            "base-uri 'none'; frame-ancestors 'none'\r\n\r\n"
        socket.getOutputStream().apply {
            write(headers.toByteArray(Charsets.US_ASCII))
            write(body)
            flush()
        }
    }

    private fun http(socket: Socket, input: InputStream, ticket: PairTicket,
                     stillOpen: () -> Boolean): Source? {
        val request = line(input, 2048).split(' ')
        require(request.size == 3 && request[2] in listOf("HTTP/1.1", "HTTP/1.0"))
        val headers = mutableMapOf<String, String>()
        var total = 0
        while (true) {
            val raw = line(input, 4096)
            total += raw.length + 2
            require(total <= 16_384)
            if (raw.isEmpty()) break
            val colon = raw.indexOf(':')
            require(colon > 0)
            val key = raw.substring(0, colon).lowercase(java.util.Locale.ROOT)
            require(key.matches(Regex("[a-z0-9-]+")) && key !in headers)
            headers[key] = raw.substring(colon + 1).trim()
        }
        val authority = "${ticket.address.hostAddress}:${ticket.port}"
        require(headers["host"] == authority && "transfer-encoding" !in headers)
        require(stillOpen())
        if (request[0] == "GET" && (request[1] == "/pair" || request[1] == "/")) {
            respond(socket, "200 OK", "text/html; charset=utf-8", PairWeb.page.toByteArray(Charsets.UTF_8))
            return null
        }
        if (request[0] == "GET" && request[1] == "/favicon.ico") {
            respond(socket, "204 No Content", "text/plain", ByteArray(0))
            return null
        }
        if (request[0] != "POST" || request[1] != "/pair") {
            respond(socket, "404 Not Found", "text/plain", ByteArray(0))
            return null
        }
        require(headers["origin"] == "http://$authority")
        require(headers["content-type"] == "application/octet-stream")
        val size = requireNotNull(headers["content-length"]).toInt()
        require(size in 52..(MAX_FRAME + 36))
        val body = ByteArray(size)
        DataInputStream(input).readFully(body)
        val bytes = ByteArrayInputStream(body)
        val account = accountFrom(readFrame(bytes, ticket, REQUEST))
        require(bytes.available() == 0 && stillOpen())
        respond(socket, "200 OK", "application/octet-stream",
            makeFrame(ticket, ACK, JSONObject().put("received", true)))
        return account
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
                    val timeout = Timer("neo-pair-peer", true)
                    timeout.schedule(object : TimerTask() {
                        override fun run() { runCatching { socket.close() } }
                    }, 10_000L)
                    try {
                        socket.soTimeout = 4000
                        require(socket.inetAddress is Inet4Address && socket.inetAddress.isSiteLocalAddress)
                        val input = BufferedInputStream(socket.getInputStream())
                        input.mark(4)
                        val prefix = DataInputStream(input).readInt()
                        input.reset()
                        fun stillOpen() = !closed && SystemClock.elapsedRealtime() < expiresAt
                        if (prefix == MAGIC) {
                            val account = accountFrom(readFrame(input, ticket, REQUEST))
                            require(stillOpen())
                            writeFrame(socket, ticket, ACK, JSONObject().put("received", true))
                            return account
                        } else {
                            val account = http(socket, input, ticket, ::stillOpen)
                            if (account != null) return account
                        }
                    } catch (_: Exception) {
                        invalid++
                    } finally {
                        timeout.cancel()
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
