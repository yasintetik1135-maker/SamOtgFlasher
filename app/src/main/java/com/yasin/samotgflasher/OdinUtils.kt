package com.yasin.samotgflasher

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

object OdinUtils {

    data class TarEntryInfo(val name: String, val offset: Int, val size: Int)

    private fun readCString(data: ByteArray, start: Int, maxLen: Int): String {
        var end = start
        while (end < start + maxLen && end < data.size && data[end] != 0.toByte()) end++
        return String(data, start, end - start, StandardCharsets.US_ASCII)
    }

    fun listTarEntries(raw: ByteArray): List<TarEntryInfo> {
        val list = mutableListOf<TarEntryInfo>()
        var pos = 0
        while (pos + 512 <= raw.size) {
            val header = raw.copyOfRange(pos, pos + 512)
            if (header.all { it == 0.toByte() }) break
            val name = readCString(header, 0, 100)
            val sizeOct = readCString(header, 124, 12).trim()
            val size = sizeOct.toIntOrNull(8) ?: 0
            pos += 512
            if (name.isNotBlank() && size > 0 && pos + size <= raw.size) {
                list.add(TarEntryInfo(name, pos, size))
            }
            val blocks = (size + 511) / 512
            pos += blocks * 512
        }
        return list
    }

    fun verifyTarMd5(raw: ByteArray): Pair<Boolean, String> {
        // .tar.md5 sonundaki metin satırı: "<32-hex-md5>  dosya_adi\n"
        val tailStart = maxOf(0, raw.size - 512)
        val tail = String(raw, tailStart, raw.size - tailStart, StandardCharsets.US_ASCII).trimEnd('\u0000', '\r', '\n')
        val lastLineIdx = tail.lastIndexOf('\n')
        val lastLine = if (lastLineIdx >= 0) tail.substring(lastLineIdx + 1).trim() else tail.trim()
        val parts = lastLine.split(Regex("\\s+"))
        if (parts.isEmpty() || parts[0].length != 32 || !parts[0].all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
            return Pair(false, "MD5 satırı bulunamadı")
        }
        val expected = parts[0].lowercase()
        val lineBytes = (lastLine + "\n").toByteArray(StandardCharsets.US_ASCII)
        var md5End = raw.size - lineBytes.size
        // Sondaki \r\n veya \n farkına karşı düzelt
        val searchFrom = maxOf(0, raw.size - 512)
        val rawTailStr = String(raw, searchFrom, raw.size - searchFrom, StandardCharsets.US_ASCII)
        val relIdx = rawTailStr.lastIndexOf(parts[0])
        if (relIdx >= 0) md5End = searchFrom + relIdx

        val md = MessageDigest.getInstance("MD5")
        md.update(raw, 0, md5End)
        val actual = md.digest().joinToString("") { "%02x".format(it) }
        return if (actual == expected) {
            Pair(true, "MD5 OK ($actual)")
        } else {
            Pair(false, "MD5 UYUMSUZ! Beklenen: $expected, Gerçek: $actual")
        }
    }

    fun savePitToDownloads(context: Context, pitBytes: ByteArray, fileName: String): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri: Uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                context.contentResolver.openOutputStream(uri)?.use { it.write(pitBytes) }
                "Download/$fileName"
            } else {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (!dir.exists()) dir.mkdirs()
                val out = File(dir, fileName)
                FileOutputStream(out).use { it.write(pitBytes) }
                out.absolutePath
            }
        } catch (e: Exception) {
            null
        }
    }
}
