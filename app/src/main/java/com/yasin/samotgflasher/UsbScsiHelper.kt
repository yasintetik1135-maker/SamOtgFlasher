package com.yasin.samotgflasher

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

object UsbScsiHelper {

    data class ScsiDiskInfo(
        val vendor: String,
        val product: String,
        val blockSize: Int,
        val totalBlocks: Long,
        val totalBytes: Long
    )

    private const val CBW_SIG = 0x43425355
    private const val CSW_SIG = 0x53425355
    private const val TIMEOUT = 5000

    fun findMassStorageInterface(device: UsbDevice): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE && iface.endpointCount >= 2) {
                var epIn: UsbEndpoint? = null
                var epOut: UsbEndpoint? = null
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep else epOut = ep
                    }
                }
                if (epIn != null && epOut != null) {
                    return Triple(iface, epIn, epOut)
                }
            }
        }
        return null
    }

    private fun scsiCommandIn(
        conn: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        tag: Int,
        cdb: ByteArray,
        dataLen: Int
    ): ByteArray? {
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
        cbw.putInt(CBW_SIG)
        cbw.putInt(tag)
        cbw.putInt(dataLen)
        cbw.put(0x80.toByte()) // Direction: IN
        cbw.put(0.toByte())    // LUN 0
        cbw.put(cdb.size.toByte())
        val cdbPad = ByteArray(16)
        System.arraycopy(cdb, 0, cdbPad, 0, minOf(cdb.size, 16))
        cbw.put(cdbPad)

        val sent = conn.bulkTransfer(epOut, cbw.array(), 31, TIMEOUT)
        if (sent != 31) return null

        val data = if (dataLen > 0) ByteArray(dataLen) else ByteArray(0)
        if (dataLen > 0) {
            val rec = conn.bulkTransfer(epIn, data, dataLen, TIMEOUT)
            if (rec < 0) return null
        }

        val csw = ByteArray(13)
        val cswRec = conn.bulkTransfer(epIn, csw, 13, TIMEOUT)
        if (cswRec < 13) return null
        val cswBuf = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        if (cswBuf.int != CSW_SIG) return null
        return data
    }

    fun readDiskInfo(conn: UsbDeviceConnection, epOut: UsbEndpoint, epIn: UsbEndpoint): ScsiDiskInfo? {
        // 1. TEST UNIT READY (0x00)
        scsiCommandIn(conn, epOut, epIn, 1, byteArrayOf(0x00, 0, 0, 0, 0, 0), 0)

        // 2. INQUIRY (0x12) -> 36 byte
        val inqCdb = byteArrayOf(0x12, 0x00, 0x00, 0x00, 0x24, 0x00)
        val inq = scsiCommandIn(conn, epOut, epIn, 2, inqCdb, 36) ?: return null
        val vendor = String(inq, 8, 8, StandardCharsets.US_ASCII).trim()
        val product = String(inq, 16, 16, StandardCharsets.US_ASCII).trim()

        // 3. READ CAPACITY (10) (0x25) -> 8 byte
        val capCdb = byteArrayOf(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        val cap = scsiCommandIn(conn, epOut, epIn, 3, capCdb, 8) ?: return null
        val capBuf = ByteBuffer.wrap(cap).order(ByteOrder.BIG_ENDIAN)
        val lastLba = capBuf.int.toLong() and 0xFFFFFFFFL
        val blockSize = capBuf.int
        val totalBlocks = lastLba + 1L
        val totalBytes = totalBlocks * blockSize.toLong()

        return ScsiDiskInfo(vendor, product, blockSize, totalBlocks, totalBytes)
    }

    fun readSector(
        conn: UsbDeviceConnection,
        epOut: UsbEndpoint,
        epIn: UsbEndpoint,
        tag: Int,
        lba: Long
    ): ByteArray? {
        val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
        cdb.put(0x28.toByte()) // READ (10)
        cdb.put(0.toByte())
        cdb.putInt(lba.toInt())
        cdb.put(0.toByte())
        cdb.putShort(1.toShort()) // 1 sektor (512 byte)
        cdb.put(0.toByte())
        return scsiCommandIn(conn, epOut, epIn, tag, cdb.array(), 512)
    }

    fun detectFilesystem(conn: UsbDeviceConnection, epOut: UsbEndpoint, epIn: UsbEndpoint): String {
        val mbr = readSector(conn, epOut, epIn, 10, 0L) ?: return "Okunamadı"
        val sig = ((mbr[511].toInt() and 0xFF) shl 8) or (mbr[510].toInt() and 0xFF)
        if (sig != 0xAA55) return "RAW / Tablosuz"

        // MBR 1. bölüm tipi ve başlangıç LBA'sı
        val partType = mbr[450].toInt() and 0xFF
        val startLba = ByteBuffer.wrap(mbr, 454, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL

        if (partType == 0xEE) return "GPT Bölümlü (exFAT/NTFS/ext4 olabilir)"
        val targetLba = if (startLba > 0) startLba else 0L

        val vbr = readSector(conn, epOut, epIn, 11, targetLba) ?: return "Bölüm okunamadı (Tip: 0x${partType.toString(16)})"
        val oem = String(vbr, 3, 8, StandardCharsets.US_ASCII)
        val fat32Tag = String(vbr, 82, 8, StandardCharsets.US_ASCII)
        val fat16Tag = String(vbr, 54, 8, StandardCharsets.US_ASCII)

        return when {
            oem.startsWith("EXFAT") -> "exFAT"
            oem.startsWith("NTFS") -> "NTFS"
            fat32Tag.startsWith("FAT32") -> "FAT32"
            fat16Tag.startsWith("FAT") -> "FAT16 / FAT"
            partType == 0x83 -> "Linux (ext2/ext3/ext4)"
            partType == 0x07 -> "exFAT / NTFS (MBR 0x07)"
            partType == 0x0C || partType == 0x0B -> "FAT32 (MBR 0x${partType.toString(16)})"
            partType == 0x00 -> "Boş / RAW"
            else -> "Bilinmeyen (MBR Tip: 0x${partType.toString(16)})"
        }
    }
}
