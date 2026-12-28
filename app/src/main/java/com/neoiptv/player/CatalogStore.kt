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

    private fun fileName(source: Source, kind: Kind): String =
        "${prefix(source)}_${if (source.xtream) kind.name else "M3U"}.bin"

    private fun file(source: Source, kind: Kind) = AtomicFile(File(dir, fileName(source, kind)))

    private fun aad(source: Source, kind: Kind): ByteArray =
        (fileName(source, kind) + ":" + fingerprint(source)).toByteArray(Charsets.UTF_8)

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

    private class LimitedBytes : ByteArrayOutputStream() {
        override fun write(b: Int) {
            if (count >= MAX_BYTES) throw IOException("Cache size limit")
            super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > MAX_BYTES - count) throw IOException("Cache size limit")
            super.write(b, off, len)
        }
    }

    fun read(source: Source, kind: Kind): StoredCatalog? {
        return try {
            val (iv, encrypted) = synchronized(lock) {
                if (!authorized(source)) return null
                file(source, kind).openRead().use { raw ->
                    if (raw.channel.size() !in 33L..(MAX_BYTES.toLong() + 64L)) return null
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
            cipher.updateAAD(aad(source, kind))
            // Authenticate all bytes before parsing any catalog item.
            val zipped = cipher.doFinal(encrypted)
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
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(aad(source, kind))
            val encrypted = cipher.doFinal(bytes.toByteArray())
            synchronized(lock) {
                if (!authorized(source)) return false
                if (!dir.exists() && !dir.mkdirs()) return false
                val target = file(source, kind)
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
            true
        } catch (_: Exception) {
            false
        }
    }
}
