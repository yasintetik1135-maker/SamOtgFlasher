package com.yasin.samotgflasher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class MainActivity : AppCompatActivity() {

    private lateinit var usbManager: UsbManager
    private lateinit var tvDeviceStatus: TextView
    private lateinit var tvFileStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var btnDetect: Button
    private lateinit var btnReadPit: Button

    private var targetDevice: UsbDevice? = null
    private var selectedFileUri: Uri? = null
    private var receiverRegistered = false
    private var handshakeDone = false

    private val ACTION_USB_PERMISSION = "com.yasin.samotgflasher.USB_PERMISSION"

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedFileUri = uri
            val name = getFileName(uri)
            tvFileStatus.text = "Dosya: $name"
            log("Seçilen dosya: $name")
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null) {
                        onDeviceReady(device)
                    } else {
                        log("USB izni reddedildi.")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    targetDevice = null
                    handshakeDone = false
                    btnDetect.isEnabled = false
                    btnReadPit.isEnabled = false
                    tvDeviceStatus.text = "Cihaz: Bağlantı kesildi"
                    log("USB cihazı çıkarıldı.")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvDeviceStatus = findViewById(R.id.tvDeviceStatus)
        tvFileStatus = findViewById(R.id.tvFileStatus)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)
        btnDetect = findViewById(R.id.btnDetect)
        btnReadPit = findViewById(R.id.btnReadPit)

        try {
            usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
            val filter = IntentFilter().apply {
                addAction(ACTION_USB_PERMISSION)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(usbReceiver, filter, RECEIVER_EXPORTED)
            } else {
                registerReceiver(usbReceiver, filter)
            }
            receiverRegistered = true

            findViewById<Button>(R.id.btnScan).setOnClickListener { scanDevices() }
            findViewById<Button>(R.id.btnSelectFile).setOnClickListener { filePicker.launch(arrayOf("*/*")) }
            btnDetect.setOnClickListener { Thread { runHandshake() }.start() }
            btnReadPit.setOnClickListener { Thread { readPit() }.start() }

            scanDevices()
        } catch (e: Exception) {
            log("BAŞLATMA HATASI: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun onDeviceReady(device: UsbDevice) {
        if (targetDevice?.deviceName != device.deviceName) {
            handshakeDone = false
        }
        targetDevice = device
        tvDeviceStatus.text = "Cihaz: Samsung Bağlı (VID:0x${device.vendorId.toString(16)} PID:0x${device.productId.toString(16)})"
        btnDetect.isEnabled = true
        btnReadPit.isEnabled = true
        log("USB izni hazır: PID 0x${device.productId.toString(16)}")
    }

    private fun scanDevices() {
        try {
            val list = usbManager.deviceList.values
            if (list.isEmpty()) {
                handshakeDone = false
                tvDeviceStatus.text = "Cihaz: Bağlı değil"
                btnDetect.isEnabled = false
                btnReadPit.isEnabled = false
                log("Bağlı USB cihazı bulunamadı.")
                return
            }
            val sam = list.firstOrNull { it.vendorId == 0x04E8 }
            if (sam == null) {
                log("Samsung (0x04E8) cihaz bulunamadı.")
                return
            }
            if (usbManager.hasPermission(sam)) {
                onDeviceReady(sam)
            } else {
                val permIntent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                usbManager.requestPermission(sam, PendingIntent.getBroadcast(this, 0, permIntent, flags))
            }
        } catch (e: Exception) {
            log("TARAMA HATASI: ${e.message}")
        }
    }

    private data class OdinChannel(
        val conn: UsbDeviceConnection,
        val iface: UsbInterface,
        val epIn: UsbEndpoint,
        val epOut: UsbEndpoint
    ) : AutoCloseable {
        override fun close() {
            try { conn.releaseInterface(iface) } catch (_: Exception) {}
            try { conn.close() } catch (_: Exception) {}
        }
    }

    private fun openOdinChannel(): OdinChannel? {
        val device = targetDevice ?: return null
        val conn = usbManager.openDevice(device) ?: return null
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA || iface.endpointCount >= 2) {
                var tmpIn: UsbEndpoint? = null
                var tmpOut: UsbEndpoint? = null
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if (ep.direction == UsbConstants.USB_DIR_IN) tmpIn = ep else tmpOut = ep
                    }
                }
                if (tmpIn != null && tmpOut != null && conn.claimInterface(iface, true)) {
                    return OdinChannel(conn, iface, tmpIn, tmpOut)
                }
            }
        }
        conn.close()
        return null
    }

    private fun sendCmd(ch: OdinChannel, cmd: Int, arg1: Int = 0, arg2: Int = 0): ByteArray? {
        val pkt = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
        pkt.putInt(cmd)
        pkt.putInt(arg1)
        pkt.putInt(arg2)
        val out = pkt.array()
        val sent = ch.conn.bulkTransfer(ch.epOut, out, out.size, 5000)
        if (sent <= 0) return null
        val resp = ByteArray(8)
        val rec = ch.conn.bulkTransfer(ch.epIn, resp, resp.size, 5000)
        return if (rec > 0) resp.copyOf(rec) else null
    }

    private fun runHandshake() {
        openOdinChannel()?.use { ch ->
            if (handshakeDone) {
                log("Handshake zaten yapılmış (LOKE). Doğrudan PIT Oku'ya basabilirsin.")
                return
            }
            val req = "ODIN".toByteArray(StandardCharsets.US_ASCII)
            ch.conn.bulkTransfer(ch.epOut, req, req.size, 3000)
            val resp = ByteArray(4)
            val rec = ch.conn.bulkTransfer(ch.epIn, resp, resp.size, 3000)
            val txt = if (rec > 0) String(resp, 0, rec, StandardCharsets.US_ASCII) else "YOK"
            if (txt == "LOKE") handshakeDone = true
            log("Handshake: '$txt' ($rec byte)")
        } ?: log("HATA: USB kanalı açılamadı.")
    }

    private fun readPit() {
        log("--- PIT OKUMA BAŞLADI ---")
        openOdinChannel()?.use { ch ->
            // 1. ODIN -> LOKE (yalnızca daha önce yapılmadıysa)
            if (!handshakeDone) {
                val req = "ODIN".toByteArray(StandardCharsets.US_ASCII)
                ch.conn.bulkTransfer(ch.epOut, req, req.size, 3000)
                val loke = ByteArray(4)
                val lRec = ch.conn.bulkTransfer(ch.epIn, loke, loke.size, 3000)
                val lStr = if (lRec > 0) String(loke, 0, lRec, StandardCharsets.US_ASCII) else ""
                if (lStr != "LOKE") {
                    log("El sıkışma başarısız: '$lStr' (telefonu yeniden Download Mode'a al)")
                    return
                }
                handshakeDone = true
                log("El sıkışma OK (LOKE)")
            } else {
                log("Mevcut oturum kullanılıyor (ODIN atlandı)")
            }

            // 2. Begin Session (0x64) -> arg1=0
            val sessResp = sendCmd(ch, 0x64, 0)
            if (sessResp == null || sessResp.size < 8) {
                log("Begin Session yanıt vermedi.")
                handshakeDone = false
                return
            }
            val sBuf = ByteBuffer.wrap(sessResp).order(ByteOrder.LITTLE_ENDIAN)
            val sType = sBuf.int
            val protoVer = sBuf.int
            log("Oturum açıldı (tip=0x${sType.toString(16)}, proto=$protoVer)")

            // 3. Get PIT size (0x65, arg1=1 -> dump start)
            val pitHdr = sendCmd(ch, 0x65, 1)
            if (pitHdr == null || pitHdr.size < 8) {
                log("PIT boyut cevabı alınamadı.")
                return
            }
            val pitSize = ByteBuffer.wrap(pitHdr).order(ByteOrder.LITTLE_ENDIAN).getInt(4)
            log("PIT toplam boyut: $pitSize byte")

            // 4. PIT parçalarını oku (500 byte'lık bloklar halinde)
            val pitData = ByteArray(pitSize)
            var offset = 0
            var chunkIdx = 0
            while (offset < pitSize) {
                val cmdBuf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
                cmdBuf.putInt(0x65)
                cmdBuf.putInt(2)
                cmdBuf.putInt(chunkIdx)
                ch.conn.bulkTransfer(ch.epOut, cmdBuf.array(), 1024, 5000)

                val tmp = ByteArray(500)
                val r = ch.conn.bulkTransfer(ch.epIn, tmp, tmp.size, 5000)
                if (r <= 0) {
                    log("PIT parça #$chunkIdx okunamadı.")
                    break
                }
                val copyLen = minOf(r, pitSize - offset)
                System.arraycopy(tmp, 0, pitData, offset, copyLen)
                offset += copyLen
                chunkIdx++
            }

            // 5. PIT end (0x65, arg1=3) & parse
            sendCmd(ch, 0x65, 3)

            if (pitData.size >= 28) {
                val pb = ByteBuffer.wrap(pitData).order(ByteOrder.LITTLE_ENDIAN)
                val magic = pb.int
                val count = pb.int
                log("PIT magic=0x${magic.toString(16)}, bölüm sayısı=$count")
                if (magic == 0x12349876 && count in 1..128) {
                    for (i in 0 until count) {
                        val base = 28 + i * 132
                        if (base + 132 > pitData.size) break
                        val id = ByteBuffer.wrap(pitData, base + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        val partName = readCString(pitData, base + 36, 32)
                        val fileName = readCString(pitData, base + 68, 32)
                        if (partName.contains("REC", true) || partName.contains("BOOT", true) || partName.contains("SYS", true) || i < 10) {
                            log("  [$id] $partName -> $fileName")
                        }
                    }
                }
            }
            log("--- PIT OKUMA BİTTİ ---")
        } ?: log("HATA: USB kanalı açılamadı.")
    }

    private fun readCString(data: ByteArray, start: Int, maxLen: Int): String {
        var end = start
        while (end < start + maxLen && end < data.size && data[end] != 0.toByte()) end++
        return String(data, start, end - start, StandardCharsets.US_ASCII)
    }

    private fun getFileName(uri: Uri): String {
        var name = "bilinmeyen"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) name = cursor.getString(idx)
            }
        }
        return name
    }

    private fun log(msg: String) {
        runOnUiThread {
            tvLog.append("$msg\n")
            scrollLog.post { scrollLog.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (receiverRegistered) {
            try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        }
    }
}
