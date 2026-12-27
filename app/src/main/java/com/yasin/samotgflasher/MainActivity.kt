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
import java.nio.charset.StandardCharsets

class MainActivity : AppCompatActivity() {

    private lateinit var usbManager: UsbManager
    private lateinit var tvDeviceStatus: TextView
    private lateinit var tvFileStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var btnDetect: Button

    private var targetDevice: UsbDevice? = null
    private var selectedFileUri: Uri? = null
    private var receiverRegistered = false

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
                        targetDevice = device
                        tvDeviceStatus.text = "Cihaz: Samsung Bağlı (VID:0x${device.vendorId.toString(16)} PID:0x${device.productId.toString(16)})"
                        btnDetect.isEnabled = true
                        log("USB izni onaylandı: ${device.deviceName}")
                    } else {
                        log("USB izni reddedildi.")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    targetDevice = null
                    btnDetect.isEnabled = false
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
            findViewById<Button>(R.id.btnSelectFile).setOnClickListener {
                filePicker.launch(arrayOf("*/*"))
            }
            btnDetect.setOnClickListener {
                Thread { testOdinHandshake() }.start()
            }

            scanDevices()
        } catch (e: Exception) {
            log("BAŞLATMA HATASI: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun scanDevices() {
        try {
            val list = usbManager.deviceList.values
            if (list.isEmpty()) {
                tvDeviceStatus.text = "Cihaz: Bağlı değil"
                btnDetect.isEnabled = false
                log("Bağlı USB cihazı bulunamadı.")
                return
            }

            val sam = list.firstOrNull { it.vendorId == 0x04E8 }
            if (sam == null) {
                log("Cihaz bulundu ama Samsung (0x04E8) değil: ${list.joinToString { "0x${it.vendorId.toString(16)}" }}")
                return
            }

            log("Samsung cihaz algılandı (PID: 0x${sam.productId.toString(16)}). İzin isteniyor...")
            if (usbManager.hasPermission(sam)) {
                targetDevice = sam
                tvDeviceStatus.text = "Cihaz: Samsung Bağlı (VID:0x04e8 PID:0x${sam.productId.toString(16)})"
                btnDetect.isEnabled = true
                log("USB izni zaten mevcut.")
            } else {
                val permIntent = Intent(ACTION_USB_PERMISSION).apply {
                    setPackage(packageName)
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pi = PendingIntent.getBroadcast(this, 0, permIntent, flags)
                usbManager.requestPermission(sam, pi)
            }
        } catch (e: Exception) {
            log("TARAMA HATASI: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun testOdinHandshake() {
        val device = targetDevice ?: return
        var conn: UsbDeviceConnection? = null
        try {
            conn = usbManager.openDevice(device)
            if (conn == null) {
                log("HATA: USB bağlantısı açılamadı.")
                return
            }

            log("Arayüz sayısı: ${device.interfaceCount}, FD: ${conn.fileDescriptor}")
            var dataIn: UsbEndpoint? = null
            var dataOut: UsbEndpoint? = null
            var chosenIfIdx = -1

            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                log("IF#$i sınıf=${iface.interfaceClass} alt=${iface.alternateSetting} ep=${iface.endpointCount}")
                if (iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA || iface.endpointCount >= 2) {
                    var tmpIn: UsbEndpoint? = null
                    var tmpOut: UsbEndpoint? = null
                    for (e in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(e)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN) tmpIn = ep
                            else tmpOut = ep
                        }
                    }
                    if (tmpIn != null && tmpOut != null) {
                        dataIn = tmpIn
                        dataOut = tmpOut
                        chosenIfIdx = i
                        break
                    }
                }
            }

            if (chosenIfIdx == -1 || dataIn == null || dataOut == null) {
                log("HATA: Bulk IN/OUT endpoint bulunamadı (Download Mode'da olduğundan emin ol).")
                return
            }

            val iface = device.getInterface(chosenIfIdx)
            if (!conn.claimInterface(iface, true)) {
                log("HATA: Arayüz claim edilemedi.")
                return
            }

            val req = "ODIN".toByteArray(StandardCharsets.US_ASCII)
            val sent = conn.bulkTransfer(dataOut, req, req.size, 3000)
            log("ODIN gönderildi -> $sent byte")

            val resp = ByteArray(4)
            val rec = conn.bulkTransfer(dataIn, resp, resp.size, 3000)
            val respStr = if (rec > 0) String(resp, 0, rec, StandardCharsets.US_ASCII) else "YOK"
            log("Cevap alındı ($rec byte): '$respStr'")

            if (respStr == "LOKE") {
                log("BASARILI! Telefon Odin Download Mode protokolüne yanıt verdi.")
            } else {
                log("Not: Cihaz farklı bir PID/el sıkışma döndürdü. Çıktıyı kontrol et.")
            }

            conn.releaseInterface(iface)
        } catch (e: Exception) {
            log("TEST HATASI: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            conn?.close()
        }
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
            try {
                unregisterReceiver(usbReceiver)
            } catch (_: Exception) {}
        }
    }
}
