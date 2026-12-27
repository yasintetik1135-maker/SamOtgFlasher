package com.yasin.samotgflasher

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import java.nio.ByteBuffer
import java.nio.ByteOrder

object UsbFormatter {

    private const val CBW_SIG = 0x43425355
    private const val CSW_SIG = 0x53425355
    private const val TIMEOUT = 10000

    private fun scsiWrite10(
        conn: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        tag: Int,
        lba: Long,
        blockCount: Int,
        data: ByteArray
    ): Boolean {
        val byteLen = blockCount * 512
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
        cbw.putInt(CBW_SIG)
        cbw.putInt(tag)
        cbw.putInt(byteLen)
        cbw.put(0x00.toByte()) // Direction: OUT
        cbw.put(0.toByte())    // LUN 0
        cbw.put(10.toByte())   // CDB len
        cbw.put(0x2A.toByte()) // WRITE (10)
        cbw.put(0.toByte())
        cbw.order(ByteOrder.BIG_ENDIAN)
        cbw.putInt(lba.toInt())
        cbw.put(0.toByte())
        cbw.putShort(blockCount.toShort())
        cbw.put(0.toByte())
        cbw.put(ByteArray(6))

        if (conn.bulkTransfer(epOut, cbw.array(), 31, TIMEOUT) != 31) return false

        var offset = 0
        while (offset < byteLen) {
            val chunk = minOf(16384, byteLen - offset)
            val slice = if (offset == 0 && chunk == data.size) data else data.copyOfRange(offset, offset + chunk)
            val sent = conn.bulkTransfer(epOut, slice, chunk, TIMEOUT)
            if (sent <= 0) return false
            offset += sent
        }

        val csw = ByteArray(13)
        val rec = conn.bulkTransfer(epIn, csw, 13, TIMEOUT)
        if (rec < 13) return false
        val cswBuf = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        return cswBuf.int == CSW_SIG && csw[12].toInt() == 0
    }

    fun formatFat32(
        conn: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        totalBlocks: Long,
        onProgress: (String) -> Unit
    ): Boolean {
        val partStart = 2048L
        val partSectors = totalBlocks - partStart
        if (partSectors < 131072L) {
            onProgress("HATA: Disk FAT32 için çok küçük.")
            return false
        }

        val spc = when {
            partSectors >= 33554432L -> 64 // >= 16 GB -> 32 KB cluster
            partSectors >= 16777216L -> 32 // >= 8 GB  -> 16 KB cluster
            else -> 8                      // < 8 GB   -> 4 KB cluster
        }
        val reserved = 32
        val numFats = 2
        val tmp1 = partSectors - reserved
        val tmp2 = (256 * spc + numFats) / 2
        val fatSize = ((tmp1 + tmp2 - 1) / tmp2).toInt()
        val totalClusters = (partSectors - reserved - numFats.toLong() * fatSize) / spc

        var tag = 100
        onProgress("1/4 MBR yazılıyor (LBA 0)...")
        val mbr = ByteArray(512)
        val mb = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        mb.position(446)
        mb.put(0x00.toByte())
        mb.put(0x20.toByte()); mb.put(0x21.toByte()); mb.put(0x00.toByte())
        mb.put(0x0C.toByte()) // FAT32 LBA
        mb.put(0xFE.toByte()); mb.put(0xFF.toByte()); mb.put(0xFF.toByte())
        mb.putInt(partStart.toInt())
        mb.putInt(partSectors.toInt())
        mb.position(510)
        mb.put(0x55.toByte()); mb.put(0xAA.toByte())
        if (!scsiWrite10(conn, epOut, epIn, tag++, 0L, 1, mbr)) {
            onProgress("HATA: MBR yazılamadı.")
            return false
        }

        onProgress("2/4 FAT32 VBR ve FSInfo yazılıyor...")
        val vbr = ByteArray(512)
        val vb = ByteBuffer.wrap(vbr).order(ByteOrder.LITTLE_ENDIAN)
        vb.put(0xEB.toByte()); vb.put(0x58.toByte()); vb.put(0x90.toByte())
        vb.put("MSDOS5.0".toByteArray())
        vb.putShort(512)                 // Bytes/sector
        vb.put(spc.toByte())             // Sectors/cluster
        vb.putShort(reserved.toShort())  // Reserved sectors
        vb.put(numFats.toByte())         // Number of FATs
        vb.putShort(0)                   // Root entries
        vb.putShort(0)                   // Total sectors 16
        vb.put(0xF8.toByte())            // Media
        vb.putShort(0)                   // FAT size 16
        vb.putShort(63)                  // Sectors/track
        vb.putShort(255)                 // Heads
        vb.putInt(partStart.toInt())     // Hidden sectors
        vb.putInt(partSectors.toInt())   // Total sectors 32
        vb.putInt(fatSize)               // FAT size 32
        vb.putShort(0)                   // Ext flags
        vb.putShort(0)                   // FS version
        vb.putInt(2)                     // Root cluster
        vb.putShort(1)                   // FSInfo sector
        vb.putShort(6)                   // Backup boot sector
        vb.position(64)
        vb.put(0x80.toByte())            // Drive number
        vb.put(0x00.toByte())
        vb.put(0x29.toByte())            // Boot signature
        vb.putInt(0x20261227)            // Volume ID
        vb.put("SAMOTG USB ".toByteArray())
        vb.put("FAT32   ".toByteArray())
        vb.position(510)
        vb.put(0x55.toByte()); vb.put(0xAA.toByte())

        val fsInfo = ByteArray(512)
        val fb = ByteBuffer.wrap(fsInfo).order(ByteOrder.LITTLE_ENDIAN)
        fb.putInt(0x41615252)
        fb.position(484)
        fb.putInt(0x61417272)
        fb.putInt((totalClusters - 1).toInt())
        fb.putInt(3)
        fb.position(508)
        fb.putInt(0xAA550000.toInt())

        if (!scsiWrite10(conn, epOut, epIn, tag++, partStart, 1, vbr) ||
            !scsiWrite10(conn, epOut, epIn, tag++, partStart + 1, 1, fsInfo) ||
            !scsiWrite10(conn, epOut, epIn, tag++, partStart + 6, 1, vbr)) {
            onProgress("HATA: VBR/FSInfo yazılamadı.")
            return false
        }

        onProgress("3/4 FAT tabloları sıfırlanıyor (FAT=$fatSize sektör x2)...")
        val fatStart1 = partStart + reserved
        val fatStart2 = fatStart1 + fatSize
        val zeroBatch = 64 // 32 KB
        val zeros = ByteArray(zeroBatch * 512)

        for (fatBase in listOf(fatStart1, fatStart2)) {
            var written = 0
            while (written < fatSize) {
                val cnt = minOf(zeroBatch, fatSize - written)
                val buf = if (cnt == zeroBatch) zeros else ByteArray(cnt * 512)
                if (!scsiWrite10(conn, epOut, epIn, tag++, fatBase + written, cnt, buf)) {
                    onProgress("HATA: FAT temizleme durdu (LBA ${fatBase + written}).")
                    return false
                }
                written += cnt
                if (written % (zeroBatch * 32) == 0 || written >= fatSize) {
                    val fNo = if (fatBase == fatStart1) "FAT1" else "FAT2"
                    onProgress("  $fNo: %${written * 100 / fatSize}")
                }
            }
            val firstFat = ByteArray(512)
            val ff = ByteBuffer.wrap(firstFat).order(ByteOrder.LITTLE_ENDIAN)
            ff.putInt(0x0FFFFFF8)
            ff.putInt(0x0FFFFFFF)
            ff.putInt(0x0FFFFFFF)
            if (!scsiWrite10(conn, epOut, epIn, tag++, fatBase, 1, firstFat)) return false
        }

        onProgress("4/4 Kök dizin (Root) temizleniyor...")
        val dataStart = fatStart2 + fatSize
        val rootBuf = ByteArray(spc * 512)
        if (!scsiWrite10(conn, epOut, epIn, tag++, dataStart, spc, rootBuf)) {
            onProgress("HATA: Kök dizin yazılamadı.")
            return false
        }

        onProgress("BAŞARILI! USB bellek FAT32 olarak biçimlendirildi. Çıkarıp tekrar takabilirsin.")
        return true
    }
}
