package com.neoiptv.player

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class StoredCatalog(
    val savedAt: Long,
    val items: List<Media>
) {
    fun fresh(now: Long = System.currentTimeMillis()): Boolean =
        savedAt > 0L && now >= savedAt && now - savedAt < DAY_MS

    companion object {
        const val DAY_MS = 24L * 60L * 60L * 1000L
    }
}

// Only the visible dashboard rows, never the full catalog.
data class StoredHomeShelf(
    val savedAt: Long,
    val year: Int,
    val newest: List<Media>,
    val rated: List<Media>
) {
    companion object { const val LIMIT = 14 }
}

/*
 * App-private, encrypted, compressed snapshots.
 * Network URLs can contain account credentials, so never store them in
 * plaintext or in shared/external storage.
 */
class CatalogStore(context: Context) {
    private val dir = File(context.noBackupFilesDir, "neo_catalog_v1")

    companion object {
        private const val MAGIC = 0x4E454F31
        private const val ALIAS = "neo_iptv_catalog_aes_v1"
        private const val MAX_BYTES = 32 * 1024 * 1024
        private const val MAX_ITEMS = 300_000
        private const val HOME_MAX_BYTES = 2 * 1024 * 1024
        private val lock = Any()
        private var allowed = emptyMap<String, String>()
    }

    private fun hash(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }

    private fun fingerprint(source: Source): String =
        hash(JSONArray().put(source.id).put(source.xtream).put(source.address)
            .put(source.user).put(source.password).toString())

    private fun prefix(source: Source) = hash(source.id)

    // Keep the old catalog names and associated data exactly compatible.
    private fun fileName(source: Source, kind: Kind, home: Boolean = false): String {
        val suffix = if (home) "HOME_${kind.name}" else if (source.xtream) kind.name else "M3U"
        return "${prefix(source)}_${suffix}.bin"
    }

    private fun file(source: Source, kind: Kind, home: Boolean = false) =
        AtomicFile(File(dir, fileName(source, kind, home)))

    private fun aad(source: Source, kind: Kind, home: Boolean = false): ByteArray =
        (fileName(source, kind, home) + ":" + fingerprint(source)).toByteArray(Charsets.UTF_8)

    // Call only after the profile list is successfully saved/read.
    // In-flight requests cannot recreate files for a removed or edited account.
    fun setProfiles(profiles: List<Source>) {
        synchronized(lock) {
            val next = profiles.associate { prefix(it) to fingerprint(it) }
            val obsolete = allowed.filter { (id, proof) -> next[id] != proof }.keys
            allowed = next
            runCatching {
                dir.listFiles()?.forEach { entry ->
                    val id = entry.name.substringBefore('_')
                    if (id !in next || id in obsolete) entry.delete()
                }
            }
        }
    }

    private fun authorized(source: Source): Boolean =
        allowed[prefix(source)] == fingerprint(source)

    private fun key(): SecretKey = synchronized(lock) {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build())
                generateKey()
            }
    }

    private class LimitedBytes(private val limit: Int = MAX_BYTES) : ByteArrayOutputStream() {
        override fun write(b: Int) {
            if (count >= limit) throw IOException("Cache size limit")
            super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > limit - count) throw IOException("Cache size limit")
            super.write(b, off, len)
        }
    }

    private fun decrypt(source: Source, kind: Kind, home: Boolean, limit: Int): ByteArray? {
        val (iv, encrypted) = synchronized(lock) {
            if (!authorized(source)) return null
            file(source, kind, home).openRead().use { raw ->
                if (raw.channel.size() !in 33L..(limit.toLong() + 64L)) return null
                val input = DataInputStream(raw)
                if (input.readInt() != MAGIC) return null
                val ivSize = input.readUnsignedByte()
                if (ivSize != 12) return null
                val iv = ByteArray(ivSize)
                input.readFully(iv)
                iv to input.readBytes()
            }
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad(source, kind, home))
        return cipher.doFinal(encrypted)
    }

    fun read(source: Source, kind: Kind): StoredCatalog? {
        return try {
            val zipped = decrypt(source, kind, false, MAX_BYTES) ?: return null
            GZIPInputStream(ByteArrayInputStream(zipped)).bufferedReader(Charsets.UTF_8).use { reader ->
                val header = JSONObject(reader.readLine() ?: return null)
                val savedAt = header.getLong("savedAt")
                val total = header.getInt("count")
                if (savedAt <= 0L || total !in 0..MAX_ITEMS) return null
                val result = ArrayList<Media>(total)
                repeat(total) {
                    val line = reader.readLine() ?: return null
                    val media = Media.from(JSONObject(line))
                    if (!media.id.startsWith(source.id + ":")) return null
                    if (source.xtream && media.kind != kind) return null
                    result.add(media)
                }
                if (reader.readLine() != null) return null
                StoredCatalog(savedAt, result)
            }
        } catch (_: Exception) {
            // Missing, outdated format, corrupt or edited-account cache:
            // caller can fetch from the provider. No credentials are logged.
            null
        }
    }

    fun write(source: Source, kind: Kind, snapshot: StoredCatalog): Boolean {
        if (snapshot.savedAt <= 0L || snapshot.items.size > MAX_ITEMS) return false
        return try {
            val bytes = LimitedBytes()
            GZIPOutputStream(bytes).bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(JSONObject().put("savedAt", snapshot.savedAt)
                    .put("count", snapshot.items.size).toString())
                writer.newLine()
                snapshot.items.forEach { media ->
                    writer.write(media.json().toString())
                    writer.newLine()
                }
            }
            encrypt(source, kind, false, bytes.toByteArray())
        } catch (_: Exception) {
            false
        }
    }

    private fun encrypt(source: Source, kind: Kind, home: Boolean, zipped: ByteArray): Boolean {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(aad(source, kind, home))
        val encrypted = cipher.doFinal(zipped)
        synchronized(lock) {
            if (!authorized(source)) return false
            if (!dir.exists() && !dir.mkdirs()) return false
            val target = file(source, kind, home)
            val raw = target.startWrite()
            try {
                val out = DataOutputStream(raw)
                out.writeInt(MAGIC)
                out.writeByte(cipher.iv.size)
                out.write(cipher.iv)
                out.write(encrypted)
                out.flush()
                target.finishWrite(raw)
            } catch (e: Exception) {
                target.failWrite(raw)
                throw e
            }
        }
        return true
    }

    private fun homeKindMatches(source: Source, kind: Kind, media: Media): Boolean =
        media.id.startsWith(source.id + ":") &&
            (media.kind == kind || (!source.xtream && kind == Kind.SERIES && media.kind == Kind.EPISODE))

    fun readHome(source: Source, kind: Kind): StoredHomeShelf? {
        if (kind !in listOf(Kind.MOVIE, Kind.SERIES)) return null
        return try {
            val zipped = decrypt(source, kind, true, HOME_MAX_BYTES) ?: return null
            GZIPInputStream(ByteArrayInputStream(zipped)).bufferedReader(Charsets.UTF_8).use { reader ->
                val header = JSONObject(reader.readLine() ?: return null)
                val at = header.getLong("savedAt")
                val year = header.getInt("year")
                val newestCount = header.getInt("newest")
                val ratedCount = header.getInt("rated")
                if (at <= 0L || year !in 1800..2200 ||
                    newestCount !in 0..StoredHomeShelf.LIMIT || ratedCount !in 0..StoredHomeShelf.LIMIT) return null
                val items = ArrayList<Media>(newestCount + ratedCount)
                repeat(newestCount + ratedCount) {
                    val media = Media.from(JSONObject(reader.readLine() ?: return null))
                    if (!homeKindMatches(source, kind, media)) return null
                    items.add(media)
                }
                if (reader.readLine() != null) return null
                StoredHomeShelf(at, year, items.take(newestCount), items.drop(newestCount))
            }
        } catch (_: Exception) { null }
    }

    fun writeHome(source: Source, kind: Kind, shelf: StoredHomeShelf): Boolean {
        if (kind !in listOf(Kind.MOVIE, Kind.SERIES) || shelf.savedAt <= 0L ||
            shelf.year !in 1800..2200 ||
            shelf.newest.size > StoredHomeShelf.LIMIT || shelf.rated.size > StoredHomeShelf.LIMIT) return false
        val items = shelf.newest + shelf.rated
        if (items.any { !homeKindMatches(source, kind, it) }) return false
        return try {
            val bytes = LimitedBytes(HOME_MAX_BYTES)
            GZIPOutputStream(bytes).bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(JSONObject().put("savedAt", shelf.savedAt).put("year", shelf.year)
                    .put("newest", shelf.newest.size).put("rated", shelf.rated.size).toString())
                writer.newLine()
                items.forEach { media ->
                    writer.write(media.json().toString()); writer.newLine()
                }
            }
            encrypt(source, kind, true, bytes.toByteArray())
        } catch (_: Exception) { false }
    }
}

// Optional app-private artwork cache. Only image bytes and a one-way URL hash
// are stored, never the provider URL or account credentials in plaintext.
object ArtworkStore {
    private const val MAX_IMAGE_BYTES = 3 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 40L * 1024L * 1024L
    private const val MAX_FILES = 180
    private val lock = Any()

    private fun directory(context: Context) = File(context.cacheDir, "neo_artwork_v1")

    private fun target(context: Context, address: String): File {
        val name = MessageDigest.getInstance("SHA-256")
            .digest(address.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }
        return File(directory(context), "$name.img")
    }

    fun read(context: Context, address: String): ByteArray? = synchronized(lock) {
        try {
            val file = target(context, address)
            val age = System.currentTimeMillis() - file.lastModified()
            if (!file.isFile || file.length() !in 1L..MAX_IMAGE_BYTES.toLong() ||
                age !in (0L until StoredCatalog.DAY_MS)) null
            else file.readBytes()
        } catch (_: Exception) { null }
    }

    fun write(context: Context, address: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return
        synchronized(lock) {
            try {
                val dir = directory(context)
                if (!dir.exists() && !dir.mkdirs()) return
                val atomic = AtomicFile(target(context, address))
                val stream = atomic.startWrite()
                try {
                    stream.write(bytes); atomic.finishWrite(stream)
                } catch (e: Exception) {
                    atomic.failWrite(stream); throw e
                }
                val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".img") }
                    .orEmpty().sortedBy { it.lastModified() }
                val now = System.currentTimeMillis()
                var total = files.sumOf { it.length() }
                var count = files.size
                for (file in files) {
                    if (total <= MAX_TOTAL_BYTES && count <= MAX_FILES &&
                        (now - file.lastModified()) in (0L until StoredCatalog.DAY_MS)) continue
                    val size = file.length()
                    if (file.delete()) { total -= size; count-- }
                }
            } catch (_: Exception) { /* Artwork cache is optional. */ }
        }
    }
}
