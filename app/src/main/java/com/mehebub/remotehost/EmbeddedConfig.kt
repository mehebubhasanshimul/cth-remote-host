package com.mehebub.remotehost

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Personalized-APK config (v1.3.0).
 *
 * The relay serves a per-invite Host APK with the device name/code/PIN
 * embedded in the APK Signing Block as a custom ID-value pair
 * (Walle-style channel packaging). The v2 signature stays valid, so
 * the mother only installs the APK and taps the big Start button —
 * no setup link, no typing. On first run the config is read from
 * this app's own APK file and saved to prefs in the background.
 * Generic APKs have no such block and keep the preset/invite flow.
 */
object EmbeddedConfig {
    const val BLOCK_ID = 0x43544831 // "CTH1"
    private val MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)

    data class Config(val code: String, val pin: String, val name: String)

    /** Apply embedded config once; returns the device name if applied. */
    fun applyIfPresent(context: Context): String? {
        val cfg = read(context) ?: return null
        if (cfg.code.length !in 6..9 || !cfg.code.all { it.isDigit() }) return null
        if (cfg.pin.length != 4 || !cfg.pin.all { it.isDigit() }) return null
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (prefs.getString("embedded_code", "") == cfg.code &&
            prefs.getString("code", "") == cfg.code
        ) return null // already applied on a previous run
        prefs.edit()
            .putString("code", cfg.code)
            .putString("password", cfg.pin)
            .putString("device_name", cfg.name.take(40))
            .putString("embedded_code", cfg.code)
            .apply()
        return cfg.name.ifBlank { "এই ফোন" }
    }

    fun read(context: Context): Config? {
        return try {
            val apk = File(context.applicationInfo.sourceDir)
            RandomAccessFile(apk, "r").use { raf ->
                val len = raf.length()
                // Find End Of Central Directory (scan last 64KB + 22).
                val scan = minOf(len, 65557L).toInt()
                val tail = ByteArray(scan)
                raf.seek(len - scan)
                raf.readFully(tail)
                var eocd = -1
                for (i in scan - 22 downTo 0) {
                    if (tail[i] == 0x50.toByte() && tail[i + 1] == 0x4B.toByte() &&
                        tail[i + 2] == 0x05.toByte() && tail[i + 3] == 0x06.toByte()
                    ) { eocd = i; break }
                }
                if (eocd < 0) return null
                val cdOffset = ByteBuffer.wrap(tail, eocd + 16, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                if (cdOffset < 32 || cdOffset > len) return null
                // Signing block footer: [size:8][magic:16] right before CD.
                val footer = ByteArray(24)
                raf.seek(cdOffset - 24)
                raf.readFully(footer)
                if (!footer.copyOfRange(8, 24).contentEquals(MAGIC)) return null
                val blockSize = ByteBuffer.wrap(footer, 0, 8)
                    .order(ByteOrder.LITTLE_ENDIAN).long
                val blockStart = cdOffset - (blockSize + 8)
                if (blockStart < 0 || blockSize > 16 * 1024 * 1024) return null
                val pairsLen = (blockSize - 24).toInt()
                if (pairsLen <= 0) return null
                val pairs = ByteArray(pairsLen)
                raf.seek(blockStart + 8)
                raf.readFully(pairs)
                val buf = ByteBuffer.wrap(pairs).order(ByteOrder.LITTLE_ENDIAN)
                while (buf.remaining() >= 12) {
                    val pairLen = buf.long
                    if (pairLen < 4 || pairLen > buf.remaining()) break
                    val id = buf.int
                    val value = ByteArray((pairLen - 4).toInt())
                    buf.get(value)
                    if (id == BLOCK_ID) {
                        val json = JSONObject(String(value, Charsets.UTF_8))
                        return Config(
                            json.optString("code").trim(),
                            json.optString("pin").trim(),
                            json.optString("name").trim().take(40)
                        )
                    }
                }
                null
            }
        } catch (e: Exception) {
            null
        }
    }
}
