package com.yasin.samotgflasher

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Base64
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher

object AdbRebootHelper {

    private const val A_CNXN = 0x4e584e43
    private const val A_AUTH = 0x48545541
    private const val A_OPEN = 0x4e45504f
    private const val A_VERSION = 0x01000000
    private const val MAX_DATA = 4096

    private const val AUTH_TOKEN = 1
    private const val AUTH_SIGNATURE = 2
    private const val AUTH_RSAPUBLICKEY = 3

    private data class AdbMsg(val cmd: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    fun findAdbInterface(device: UsbDevice): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == 255 && iface.interfaceSubclass == 66 && iface.interfaceProtocol == 1) {
                return iface
            }
        }
        return null
    }

    fun sendReboot(
        context: Context,
        usbManager: UsbManager,
        device: UsbDevice,
        target: String,
        log: (String) -> Unit
    ): Boolean {
        val iface = findAdbInterface(device)
        if (iface == null) {
            log("ADB arayüzü bulunamadı. Hedefte USB Hata Ayıklama açık olmalı.")
            return false
        }
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) epIn = ep
                else epOut = ep
            }
        }
        if (epIn == null || epOut == null) {
            log("ADB endpoint bulunamadı.")
            return false
        }

        val conn = usbManager.openDevice(device)
        if (conn == null) {
            log("ADB USB bağlantısı açılamadı.")
            return false
        }

        return try {
            if (!conn.claimInterface(iface, true)) {
                log("ADB arayüzü alınamadı.")
                return false
            }

            val keyPair = loadOrCreateKeyPair(context)
            var sentPubKey = false

            val banner = "host::\u0000".toByteArray(StandardCharsets.UTF_8)
            if (!writeMsg(conn, epOut, A_CNXN, A_VERSION, MAX_DATA, banner)) {
                log("ADB CNXN gönderilemedi.")
                return false
            }

            log("ADB el sıkışma bekleniyor...")
            val deadline = System.currentTimeMillis() + 30_000L
            while (System.currentTimeMillis() < deadline) {
                val timeout = if (sentPubKey) 15_000 else 5_000
                val msg = readMsg(conn, epIn, timeout) ?: continue
                when (msg.cmd) {
                    A_CNXN -> {
                        val dest = "reboot:$target\u0000".toByteArray(StandardCharsets.UTF_8)
                        val ok = writeMsg(conn, epOut, A_OPEN, 1, 0, dest)
                        if (ok) {
                            log("ADB komutu gönderildi: reboot:$target")
                        } else {
                            log("ADB reboot komutu gönderilemedi.")
                        }
                        return ok
                    }
                    A_AUTH -> {
                        if (msg.arg0 == AUTH_TOKEN) {
                            if (!sentPubKey) {
                                val sig = signAdbToken(keyPair.private, msg.data)
                                writeMsg(conn, epOut, A_AUTH, AUTH_SIGNATURE, 0, sig)
                                sentPubKey = true
                                log("ADB AUTH imza gönderildi. İlk bağlantıysa ekrandaki izni onayla.")
                            } else {
                                val pubBytes = formatAdbPublicKey(keyPair.public as RSAPublicKey)
                                writeMsg(conn, epOut, A_AUTH, AUTH_RSAPUBLICKEY, 0, pubBytes)
                                log("Hedef telefon ekranındaki 'USB hata ayıklamaya izin ver' uyarısını onayla...")
                            }
                        }
                    }
                }
            }
            log("ADB zaman aşımı: Telefon onaylanmadı veya yanıt vermedi.")
            false
        } catch (e: Exception) {
            log("ADB hatası: ${e.message}")
            false
        } finally {
            try { conn.releaseInterface(iface) } catch (_: Exception) {}
            try { conn.close() } catch (_: Exception) {}
        }
    }

    private fun writeMsg(
        conn: UsbDeviceConnection,
        epOut: UsbEndpoint,
        cmd: Int,
        arg0: Int,
        arg1: Int,
        data: ByteArray
    ): Boolean {
        var sum = 0
        for (b in data) sum += (b.toInt() and 0xFF)
        val hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(cmd)
        hdr.putInt(arg0)
        hdr.putInt(arg1)
        hdr.putInt(data.size)
        hdr.putInt(sum)
        hdr.putInt(cmd xor -1)
        val hdrBytes = hdr.array()
        if (conn.bulkTransfer(epOut, hdrBytes, hdrBytes.size, 5000) != 24) return false
        if (data.isNotEmpty() && conn.bulkTransfer(epOut, data, data.size, 5000) != data.size) return false
        return true
    }

    private fun readMsg(conn: UsbDeviceConnection, epIn: UsbEndpoint, timeout: Int): AdbMsg? {
        val hdr = ByteArray(24)
        val r = conn.bulkTransfer(epIn, hdr, hdr.size, timeout)
        if (r != 24) return null
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = bb.int
        val arg0 = bb.int
        val arg1 = bb.int
        val len = bb.int
        bb.int // crc
        bb.int // magic
        if (len < 0 || len > 65536) return null
        val data = if (len > 0) {
            val buf = ByteArray(len)
            var off = 0
            while (off < len) {
                val n = conn.bulkTransfer(epIn, buf, len - off, 5000)
                if (n <= 0) return null
                // Android 9+ bulkTransfer offset almaz; tek seferlik büyük paket varsayımı için:
                if (off == 0) {
                    System.arraycopy(buf, 0, buf, 0, n)
                    off += n
                } else break
            }
            buf
        } else ByteArray(0)
        return AdbMsg(cmd, arg0, arg1, data)
    }

    private fun loadOrCreateKeyPair(context: Context): KeyPair {
        val privFile = File(context.filesDir, "adb_key.der")
        val pubFile = File(context.filesDir, "adb_key.pub")
        if (privFile.exists() && pubFile.exists()) {
            return try {
                val kf = KeyFactory.getInstance("RSA")
                val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privFile.readBytes()))
                val pub = kf.generatePublic(X509EncodedKeySpec(pubFile.readBytes()))
                KeyPair(pub, priv)
            } catch (_: Exception) {
                generateAndSaveKeyPair(privFile, pubFile)
            }
        }
        return generateAndSaveKeyPair(privFile, pubFile)
    }

    private fun generateAndSaveKeyPair(privFile: File, pubFile: File): KeyPair {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        privFile.writeBytes(kp.private.encoded)
        pubFile.writeBytes(kp.public.encoded)
        return kp
    }

    private fun signAdbToken(privateKey: PrivateKey, token: ByteArray): ByteArray {
        val sha1Prefix = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )
        val padded = sha1Prefix + token
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        return cipher.doFinal(padded)
    }

    private fun formatAdbPublicKey(pub: RSAPublicKey): ByteArray {
        val mod = pub.modulus
        val words = 64 // 2048 / 32
        val r32 = BigInteger.ONE.shiftLeft(32)
        val r = BigInteger.ONE.shiftLeft(2048)
        val n0inv = r32.subtract(mod.modInverse(r32)).toInt()
        val rr = r.multiply(r).mod(mod)

        val buf = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(words)
        buf.putInt(n0inv)
        var tmp = mod
        for (i in 0 until words) {
            buf.putInt(tmp.and(r32.subtract(BigInteger.ONE)).toInt())
            tmp = tmp.shiftRight(32)
        }
        tmp = rr
        for (i in 0 until words) {
            buf.putInt(tmp.and(r32.subtract(BigInteger.ONE)).toInt())
            tmp = tmp.shiftRight(32)
        }
        buf.putInt(pub.publicExponent.toInt())

        val b64 = Base64.encodeToString(buf.array(), Base64.NO_WRAP)
        return "$b64 samotg@android\u0000".toByteArray(StandardCharsets.UTF_8)
    }
}
