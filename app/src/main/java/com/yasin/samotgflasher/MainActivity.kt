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
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var usbManager: UsbManager
    private lateinit var storageManager: StorageManager

    private lateinit var layoutTwrp: LinearLayout
    private lateinit var layoutUsb: LinearLayout
    private lateinit var layoutSd: LinearLayout

    private lateinit var tvDeviceStatus: TextView
    private lateinit var tvFileStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var btnReadPit: Button
    private lateinit var btnFlash: Button
    private lateinit var btnReboot: Button
    private lateinit var btnSavePit: Button
    private lateinit var spinnerPartition: Spinner
    private lateinit var cbAutoReboot: CheckBox
    private lateinit var progressBar: ProgressBar

    private lateinit var tvUsbInfo: TextView
    private lateinit var pbUsbUsage: ProgressBar
    private lateinit var spinnerUsbFs: Spinner

    private lateinit var tvSdInfo: TextView
    private lateinit var pbSdUsage: ProgressBar
    private lateinit var spinnerSdFs: Spinner

    private var targetDevice: UsbDevice? = null
    private var activeChannel: OdinChannel? = null
    private var selectedFileUri: Uri? = null
    private var selectedFileName: String = ""
    private var receiverRegistered = false
    private var handshakeDone = false
    private var sessionOpen = false
    private var deviceProto = 0
    private var isBusy = false

    private data class PitEntry(
        val deviceType: Int,
        val identifier: Int,
        val partitionName: String,
        val flashFileName: String,
        val sizeBytes: Long = 0L
    )

    private var recoveryEntry: PitEntry? = null
    private var pitEntries = mutableListOf<PitEntry>()
    private var rawPitBytes: ByteArray? = null
    private var cachedTarEntry: OdinUtils.TarEntryInfo? = null
    private var md5Failed = false
    private var lastRawUsbName: String? = null
    private var lastRawUsbText: String? = null
    private val ACTION_USB_PERMISSION = "com.yasin.samotgflasher.USB_PERMISSION"

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedFileUri = uri
            selectedFileName = getFileName(uri)
            cachedTarEntry = null
            md5Failed = false
            tvFileStatus.text = "Dosya: $selectedFileName"
            log("Seçilen dosya: $selectedFileName")
            updateButtons()
            val lower = selectedFileName.lowercase()
            if (lower.endsWith(".tar") || lower.endsWith(".tar.md5")) {
                Thread { inspectTarFile(uri, lower.endsWith(".tar.md5")) }.start()
            }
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
                        if (device.vendorId == 0x04E8) {
                            onDeviceReady(device)
                        } else {
                            readRawUsbInfo(device)
                        }
                    } else {
                        log("USB izni reddedildi.")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    closeActiveChannel()
                    targetDevice = null
                    handshakeDone = false
                    sessionOpen = false
                    deviceProto = 0
                    recoveryEntry = null
                    lastRawUsbName = null
                    lastRawUsbText = null
                    tvDeviceStatus.text = "Cihaz: Bağlantı kesildi"
                    log("USB cihazı çıkarıldı.")
                    updateButtons()
                    refreshStorageInfo()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        layoutTwrp = findViewById(R.id.layoutTwrp)
        layoutUsb = findViewById(R.id.layoutUsb)
        layoutSd = findViewById(R.id.layoutSd)

        tvDeviceStatus = findViewById(R.id.tvDeviceStatus)
        tvFileStatus = findViewById(R.id.tvFileStatus)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)
        btnReadPit = findViewById(R.id.btnReadPit)
        btnFlash = findViewById(R.id.btnFlash)
        btnReboot = findViewById(R.id.btnReboot)
        btnSavePit = findViewById(R.id.btnSavePit)
        spinnerPartition = findViewById(R.id.spinnerPartition)
        cbAutoReboot = findViewById(R.id.cbAutoReboot)
        progressBar = findViewById(R.id.progressBar)

        tvUsbInfo = findViewById(R.id.tvUsbInfo)
        pbUsbUsage = findViewById(R.id.pbUsbUsage)
        spinnerUsbFs = findViewById(R.id.spinnerUsbFs)

        tvSdInfo = findViewById(R.id.tvSdInfo)
        pbSdUsage = findViewById(R.id.pbSdUsage)
        spinnerSdFs = findViewById(R.id.spinnerSdFs)

        val fsOptions = arrayOf("FAT32", "exFAT", "NTFS", "ext4")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, fsOptions)
        spinnerUsbFs.adapter = adapter
        spinnerSdFs.adapter = adapter

        findViewById<Button>(R.id.tabTwrp).setOnClickListener { switchTab(0) }
        findViewById<Button>(R.id.tabUsb).setOnClickListener {
            switchTab(1)
            refreshStorageInfo()
        }
        findViewById<Button>(R.id.tabSd).setOnClickListener {
            switchTab(2)
            refreshStorageInfo()
        }

        findViewById<Button>(R.id.btnUsbRefresh).setOnClickListener {
            val massDev = usbManager.deviceList.values.firstOrNull { UsbScsiHelper.findMassStorageInterface(it) != null }
            if (massDev != null) {
                requestOrReadRawUsb(massDev)
            } else {
                refreshStorageInfo()
            }
        }
        findViewById<Button>(R.id.btnSdRefresh).setOnClickListener { refreshStorageInfo() }
        findViewById<Button>(R.id.btnUsbFormat).setOnClickListener {
            showFormatDialog("USB Bellek", spinnerUsbFs.selectedItem.toString(), isUsb = true)
        }
        findViewById<Button>(R.id.btnSdFormat).setOnClickListener {
            showFormatDialog("SD Kart", spinnerSdFs.selectedItem.toString(), isUsb = false)
        }

        try {
            usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
            storageManager = getSystemService(Context.STORAGE_SERVICE) as StorageManager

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
            btnReadPit.setOnClickListener { Thread { readPit() }.start() }
            btnSavePit.setOnClickListener { saveCurrentPit() }
            findViewById<Button>(R.id.btnAdbDownload).setOnClickListener { adbRebootTarget("download") }
            findViewById<Button>(R.id.btnAdbRecovery).setOnClickListener { adbRebootTarget("recovery") }
            btnReboot.setOnClickListener { Thread { rebootDevice() }.start() }
            btnFlash.setOnClickListener { confirmAndFlash() }

            scanDevices()
            refreshStorageInfo()
        } catch (e: Exception) {
            log("BAŞLATMA HATASI: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun switchTab(idx: Int) {
        layoutTwrp.visibility = if (idx == 0) View.VISIBLE else View.GONE
        layoutUsb.visibility = if (idx == 1) View.VISIBLE else View.GONE
        layoutSd.visibility = if (idx == 2) View.VISIBLE else View.GONE
    }

    private fun formatBytes(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) {
            String.format(Locale.US, "%.2f GB", gb)
        } else {
            val mb = bytes / (1024.0 * 1024.0)
            String.format(Locale.US, "%.1f MB", mb)
        }
    }

    private fun refreshStorageInfo() {
        var foundUsb = false
        var foundSd = false

        try {
            val volumes = storageManager.storageVolumes
            for (vol in volumes) {
                if (vol.isPrimary) continue
                val desc = vol.getDescription(this) ?: "Harici Depolama"
                val dir: File? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    vol.directory
                } else {
                    null
                }
                val isUsb = desc.contains("USB", true) || desc.contains("OTG", true) ||
                        (dir?.path?.contains("usb", true) == true)

                if (dir != null && dir.exists()) {
                    val stat = StatFs(dir.path)
                    val total = stat.totalBytes
                    val avail = stat.availableBytes
                    val used = total - avail
                    val pct = if (total > 0) ((used * 100L) / total).toInt() else 0
                    val text = "$desc\nYol: ${dir.path}\nToplam: ${formatBytes(total)}\nKullanılan: ${formatBytes(used)} (%$pct)\nBoş: ${formatBytes(avail)}"

                    if (isUsb) {
                        foundUsb = true
                        runOnUiThread {
                            tvUsbInfo.text = text
                            pbUsbUsage.progress = pct
                        }
                    } else {
                        foundSd = true
                        runOnUiThread {
                            tvSdInfo.text = text
                            pbSdUsage.progress = pct
                        }
                    }
                }
            }
        } catch (e: Exception) {
            log("Depolama okuma hatası: ${e.message}")
        }

        runOnUiThread {
            if (!foundUsb) {
                val rawMass = usbManager.deviceList.values.any { d ->
                    (0 until d.interfaceCount).any {
                        d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE
                    }
                }
                val massDev = usbManager.deviceList.values.firstOrNull { d ->
                    UsbScsiHelper.findMassStorageInterface(d) != null
                }
                if (massDev != null) {
                    if (lastRawUsbName == massDev.deviceName && lastRawUsbText != null) {
                        tvUsbInfo.text = lastRawUsbText
                    } else {
                        tvUsbInfo.text = "USB Bellek: Algılandı (VID:0x${massDev.vendorId.toString(16)} PID:0x${massDev.productId.toString(16)})\nBiçimlendirme için hazır."
                    }
                } else {
                    tvUsbInfo.text = "USB Bellek: Algılanmadı"
                }
                pbUsbUsage.progress = 0
            }
            if (!foundSd) {
                tvSdInfo.text = "SD Kart: Algılanmadı"
                pbSdUsage.progress = 0
            }
        }
    }

    private fun showFormatDialog(label: String, fs: String, isUsb: Boolean) {
        if (isUsb && fs == "FAT32") {
            val massDev = usbManager.deviceList.values.firstOrNull { UsbScsiHelper.findMassStorageInterface(it) != null }
            if (massDev != null) {
                AlertDialog.Builder(this)
                    .setTitle("USB FAT32 Biçimlendirme")
                    .setMessage("UYARI: Bağlı USB bellekteki TÜM veriler kalıcı olarak silinecek!\n\nDevam edilsin mi?")
                    .setPositiveButton("SİL VE BİÇİMLENDİR") { _, _ ->
                        startRawUsbFormat(massDev)
                    }
                    .setNegativeButton("İptal", null)
                    .show()
                return
            }
        }
        val msg = if (isUsb) {
            "$label için $fs seçildi.\n\nFAT32 doğrudan rootsuz desteklenir; exFAT/NTFS/ext4 için sistem ayarları veya root/Shizuku gerekir."
        } else {
            "$label için $fs seçildi.\n\nTelefonun dahili SD yuvasına Android doğrudan yazmaya izin vermez. Sistem depolama ekranını açıp biçimlendirme yapabilirsin."
        }

        AlertDialog.Builder(this)
            .setTitle("$label Biçimlendir ($fs)")
            .setMessage(msg)
            .setPositiveButton("Depolama Ayarları") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS))
                } catch (_: Exception) {
                    log("Ayarlar ekranı açılamadı.")
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun updateButtons() {
        runOnUiThread {
            val connected = targetDevice != null
            btnReadPit.isEnabled = connected && !isBusy
            btnSavePit.isEnabled = (rawPitBytes != null) && !isBusy
            btnReboot.isEnabled = connected && sessionOpen && !isBusy
            btnFlash.isEnabled = connected && selectedFileUri != null && !isBusy
        }
    }

    private fun onDeviceReady(device: UsbDevice) {
        if (targetDevice?.deviceName != device.deviceName) {
            closeActiveChannel()
            deviceProto = 0
            recoveryEntry = null
        }
        targetDevice = device
        val pid = device.productId
        val downloadPids = setOf(0x685D, 0x685E, 0x68C3, 0x6601)
        val modeLabel = when {
            pid in downloadPids -> "Download Mode"
            pid == 0x6860 -> "MTP/ADB (Download Mode DEĞİL!)"
            else -> "Bilinmeyen Mod"
        }
        tvDeviceStatus.text = "Cihaz: Samsung Bağlı (VID:0x${device.vendorId.toString(16)} PID:0x${pid.toString(16)} - $modeLabel)"
        log("USB izni hazır: VID 0x${device.vendorId.toString(16)} PID 0x${pid.toString(16)} ($modeLabel, ${device.interfaceCount} arayüz)")
        if (pid == 0x6860) {
            log("UYARI: PID 0x6860 normal Android (MTP/ADB) modudur. Telefonu Ses Açma ile geçilen 'Downloading...' ekranına alın!")
        } else if (pid !in downloadPids) {
            log("UYARI: PID 0x${pid.toString(16)} bilinen Samsung Download Mode PID'leri (0x685d/0x685e/0x68c3/0x6601) arasında değil.")
        }
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            log("  Arayüz[$i]: id=${iface.id} class=0x${iface.interfaceClass.toString(16)} sub=${iface.interfaceSubclass} proto=${iface.interfaceProtocol} eps=${iface.endpointCount}")
        }
        updateButtons()
    }

    private fun scanDevices() {
        try {
            val list = usbManager.deviceList.values
            if (list.isEmpty()) {
                closeActiveChannel()
                deviceProto = 0
                recoveryEntry = null
                targetDevice = null
                tvDeviceStatus.text = "Cihaz: Bağlı değil"
                log("Bağlı USB cihazı bulunamadı.")
                updateButtons()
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

    private fun confirmAndFlash() {
        val uri = selectedFileUri ?: return
        val name = selectedFileName.ifBlank { uri.lastPathSegment ?: "recovery.img" }
        if (md5Failed) {
            AlertDialog.Builder(this)
                .setTitle("MD5 Hatası - Engellendi")
                .setMessage("Seçilen .tar.md5 dosyasının doğrulaması başarısız oldu. Bozuk dosya telefona zarar verebileceği için flaşlama engellendi.")
                .setPositiveButton("Tamam", null)
                .show()
            return
        }

        val selEntry = getSelectedPartition()
        val tarPart = cachedTarEntry?.name ?: selectedFileName
        val targetInfo = selEntry?.let { "[${it.identifier}] ${it.partitionName}" } ?: "RECOVERY (PIT'ten okunacak)"

        val mismatchWarning = if (selEntry != null && selEntry.flashFileName.isNotBlank() &&
            !tarPart.lowercase().contains(selEntry.flashFileName.lowercase()) &&
            !tarPart.lowercase().contains(selEntry.partitionName.lowercase())
        ) {
            "\n\nDİKKAT: Dosya adı ($tarPart) ile hedef bölüm (${selEntry.partitionName} -> ${selEntry.flashFileName}) uyuşmuyor gibi görünüyor!"
        } else ""

        AlertDialog.Builder(this)
            .setTitle("Flaşlamayı Onayla")
            .setMessage("Dosya: $tarPart\nHedef: $targetInfo$mismatchWarning\n\nKabloyu işlem bitene kadar çıkarma.")
            .setPositiveButton("Flaşla") { _, _ ->
                Thread { flashRecovery(uri) }.start()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private data class OdinChannel(
        val conn: UsbDeviceConnection,
        val iface: UsbInterface,
        val commIface: UsbInterface?,
        val epIn: UsbEndpoint,
        val epOut: UsbEndpoint
    ) : AutoCloseable {
        override fun close() {
            try { conn.releaseInterface(iface) } catch (_: Exception) {}
            if (commIface != null) {
                try { conn.releaseInterface(commIface) } catch (_: Exception) {}
            }
            try { conn.close() } catch (_: Exception) {}
        }
    }

    private fun getOrOpenChannel(): OdinChannel? {
        activeChannel?.let {
            if (it.conn.fileDescriptor >= 0) return it
            closeActiveChannel()
        }
        val ch = openOdinChannel() ?: return null
        activeChannel = ch
        return ch
    }

    private fun closeActiveChannel() {
        try { activeChannel?.close() } catch (_: Exception) {}
        activeChannel = null
        handshakeDone = false
        sessionOpen = false
        deviceProto = 0
    }

    private fun openOdinChannel(): OdinChannel? {
        val device = targetDevice ?: return null
        val conn = usbManager.openDevice(device) ?: run {
            log("HATA: UsbManager.openDevice() null döndü.")
            return null
        }

        var commIface: UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM) {
                commIface = iface
                break
            }
        }

        var dataIface: UsbInterface? = null
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null

        // Pass 1: strictly prefer USB_CLASS_CDC_DATA with bulk IN & OUT
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass != UsbConstants.USB_CLASS_CDC_DATA) continue
            var tmpIn: UsbEndpoint? = null
            var tmpOut: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) tmpIn = ep else tmpOut = ep
                }
            }
            if (tmpIn != null && tmpOut != null) {
                dataIface = iface
                epIn = tmpIn
                epOut = tmpOut
                break
            }
        }

        // Pass 2: fallback only if no CDC_DATA interface exists
        if (dataIface == null) {
            for (passVendor in listOf(true, false)) {
                for (i in 0 until device.interfaceCount) {
                    val iface = device.getInterface(i)
                    if (passVendor && iface.interfaceClass != UsbConstants.USB_CLASS_VENDOR_SPEC) continue
                    var tmpIn: UsbEndpoint? = null
                    var tmpOut: UsbEndpoint? = null
                    for (e in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(e)
                        if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                            if (ep.direction == UsbConstants.USB_DIR_IN) tmpIn = ep else tmpOut = ep
                        }
                    }
                    if (tmpIn != null && tmpOut != null) {
                        dataIface = iface
                        epIn = tmpIn
                        epOut = tmpOut
                        log("UYARI: CDC_DATA arayüzü bulunamadı; fallback arayüz id=${iface.id} class=0x${iface.interfaceClass.toString(16)} seçildi.")
                        break
                    }
                }
                if (dataIface != null) break
            }
        }

        if (dataIface == null || epIn == null || epOut == null) {
            log("HATA: Uygun USB bulk IN/OUT arayüzü bulunamadı.")
            conn.close()
            return null
        }

        var claimedComm: UsbInterface? = null
        if (commIface != null) {
            if (conn.claimInterface(commIface, true)) {
                claimedComm = commIface
            } else {
                log("UYARI: COMM arayüzü (id=${commIface.id}) claim edilemedi; devam ediliyor.")
            }
        }

        if (!conn.claimInterface(dataIface, true)) {
            log("HATA: DATA arayüzü (id=${dataIface.id}) claim edilemedi.")
            if (claimedComm != null) {
                try { conn.releaseInterface(claimedComm) } catch (_: Exception) {}
            }
            conn.close()
            return null
        }

        val setIfRes = conn.setInterface(dataIface)
        val clrIn = conn.controlTransfer(0x02, 0x01, 0, epIn.address, null, 0, 1000)
        val clrOut = conn.controlTransfer(0x02, 0x01, 0, epOut.address, null, 0, 1000)

        val commIdx = commIface?.id ?: 0
        val lineCoding = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0x00, 0x00, 0x08) // 115200 8N1
        val lcRes = conn.controlTransfer(0x21, 0x20, 0, commIdx, lineCoding, lineCoding.size, 1000)
        val clsRes = conn.controlTransfer(0x21, 0x22, 0x0003, commIdx, null, 0, 1000) // DTR=1, RTS=1

        log("Kanal açıldı: dataIf=${dataIface.id} (class=0x${dataIface.interfaceClass.toString(16)}), commIf=${commIface?.id ?: -1}, setIf=$setIfRes")
        log("  epIn=0x${epIn.address.toString(16)} (maxPkt=${epIn.maxPacketSize}), epOut=0x${epOut.address.toString(16)} (maxPkt=${epOut.maxPacketSize})")
        log("  CDC/halt: clrIn=$clrIn clrOut=$clrOut SET_LINE_CODING=$lcRes SET_CTRL_LINE_STATE=$clsRes")

        val drainBuf = ByteArray(maxOf(512, epIn.maxPacketSize))
        var drained = 0
        repeat(4) {
            val r = conn.bulkTransfer(epIn, drainBuf, drainBuf.size, 100)
            if (r > 0) drained += r
        }
        if (drained > 0) log("Açılışta epIn temizlendi: $drained byte")

        return OdinChannel(conn, dataIface, claimedComm, epIn, epOut)
    }

    private fun sendCmd(
        ch: OdinChannel,
        cmd: Int,
        arg1: Int = 0,
        arg2: Int = 0,
        arg3: Int = 0,
        arg4: Int = 0,
        arg5: Int = 0,
        arg6: Int = 0,
        arg7: Int = 0,
        timeoutMs: Int = 8000
    ): ByteArray? {
        val pkt = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
        pkt.putInt(cmd)
        pkt.putInt(arg1)
        pkt.putInt(arg2)
        pkt.putInt(arg3)
        pkt.putInt(arg4)
        pkt.putInt(arg5)
        pkt.putInt(arg6)
        pkt.putInt(arg7)
        val out = pkt.array()
        val t0 = System.currentTimeMillis()
        val sent = ch.conn.bulkTransfer(ch.epOut, out, out.size, timeoutMs)
        val dt = System.currentTimeMillis() - t0
        if (sent <= 0) {
            log("USB OUT hatası cmd=0x${cmd.toString(16)} arg1=$arg1 sent=$sent fd=${ch.conn.fileDescriptor} ep=0x${ch.epOut.address.toString(16)} ${dt}ms")
            return null
        }
        val resp = ByteArray(maxOf(512, ch.epIn.maxPacketSize))
        val ti = System.currentTimeMillis()
        val rec = ch.conn.bulkTransfer(ch.epIn, resp, resp.size, timeoutMs)
        val dti = System.currentTimeMillis() - ti
        if (rec <= 0) {
            log("USB IN hatası cmd=0x${cmd.toString(16)} arg1=$arg1 rec=$rec ${dti}ms")
            return null
        }
        return resp.copyOf(rec)
    }

    private fun ensureSession(ch: OdinChannel): Boolean {
        if (!handshakeDone) {
            val req = "ODIN".toByteArray(StandardCharsets.US_ASCII)
            val lokeBuf = ByteArray(maxOf(512, ch.epIn.maxPacketSize))
            var lastSent = 0
            var lastRec = 0

            for (attempt in 1..3) {
                val sent = ch.conn.bulkTransfer(ch.epOut, req, req.size, 3000)
                lastSent = sent
                if (sent <= 0) {
                    log("ODIN deneme #$attempt: sent=$sent (epOut halt temizleniyor)")
                    ch.conn.controlTransfer(0x02, 0x01, 0, ch.epOut.address, null, 0, 1000)
                    Thread.sleep(250)
                    continue
                }
                val lRec = ch.conn.bulkTransfer(ch.epIn, lokeBuf, lokeBuf.size, 3000)
                lastRec = lRec
                if (lRec >= 4 && String(lokeBuf, 0, 4, StandardCharsets.US_ASCII) == "LOKE") {
                    handshakeDone = true
                    log("El sıkışma OK (LOKE, deneme #$attempt)")
                    break
                }
                val hex = if (lRec > 0) lokeBuf.copyOf(minOf(lRec, 16)).joinToString("") { "%02x".format(it) } else ""
                log("ODIN deneme #$attempt: sent=$sent, rec=$lRec, hex=$hex")
                Thread.sleep(250)
            }

            if (!handshakeDone) {
                log("ODIN yanıtı alınamadı; mevcut oturum (0x64/0) yoklanıyor...")
                val probe = sendCmd(ch, 0x64, 0, timeoutMs = 4000)
                if (probe != null && probe.size >= 8) {
                    val pb = ByteBuffer.wrap(probe).order(ByteOrder.LITTLE_ENDIAN)
                    val code = pb.int
                    val proto = pb.int
                    if (code == 0x64) {
                        handshakeDone = true
                        sessionOpen = true
                        deviceProto = proto
                        log("Mevcut el sıkışma algılandı; oturum açıldı (proto=$deviceProto)")
                        return true
                    }
                }
                closeActiveChannel()
                log("El sıkışma başarısız (sent=$lastSent, rec=$lastRec). Telefonu Ses Kısma+Güç 7 sn ile kapatıp temiz Download Mode ('Downloading...') ekranına al ve OTG kabloyu yeniden tak.")
                return false
            }
        }

        if (!sessionOpen) {
            val sessResp = sendCmd(ch, 0x64, 0)
            if (sessResp == null || sessResp.size < 8) {
                log("Begin Session yanıt vermedi.")
                handshakeDone = false
                return false
            }
            deviceProto = ByteBuffer.wrap(sessResp).order(ByteOrder.LITTLE_ENDIAN).getInt(4)
            sessionOpen = true
            log("Oturum açıldı (proto=$deviceProto)")
        }
        return true
    }

    private fun readPitInternal(ch: OdinChannel): Boolean {
        val pitHdr = sendCmd(ch, 0x65, 1)
        if (pitHdr == null || pitHdr.size < 8) {
            log("PIT boyut cevabı alınamadı.")
            return false
        }
        val pitSize = ByteBuffer.wrap(pitHdr).order(ByteOrder.LITTLE_ENDIAN).getInt(4)
        val pitData = ByteArray(pitSize)
        var offset = 0
        var chunkIdx = 0
        while (offset < pitSize) {
            val cmdBuf = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
            cmdBuf.putInt(0x65)
            cmdBuf.putInt(2)
            cmdBuf.putInt(chunkIdx)
            ch.conn.bulkTransfer(ch.epOut, cmdBuf.array(), 1024, 5000)

            val tmp = ByteArray(maxOf(1024, ch.epIn.maxPacketSize))
            val r = ch.conn.bulkTransfer(ch.epIn, tmp, tmp.size, 5000)
            if (r <= 0) {
                log("PIT parça #$chunkIdx okunamadı.")
                return false
            }
            val copyLen = minOf(r, pitSize - offset)
            System.arraycopy(tmp, 0, pitData, offset, copyLen)
            offset += copyLen
            chunkIdx++
        }
        sendCmd(ch, 0x65, 3)

        rawPitBytes = pitData
        if (pitData.size >= 28) {
            val pb = ByteBuffer.wrap(pitData).order(ByteOrder.LITTLE_ENDIAN)
            val magic = pb.int
            val count = pb.int
            if (magic == 0x12349876 && count in 1..128) {
                pitEntries.clear()
                recoveryEntry = null
                for (i in 0 until count) {
                    val base = 28 + i * 132
                    if (base + 132 > pitData.size) break
                    val devType = ByteBuffer.wrap(pitData, base + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    val id = ByteBuffer.wrap(pitData, base + 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    val blockCount = ByteBuffer.wrap(pitData, base + 24, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    val sizeBytes = blockCount * 512L
                    val partName = readCString(pitData, base + 36, 32)
                    val fileName = readCString(pitData, base + 68, 32)
                    if (partName.isNotBlank()) {
                        val entry = PitEntry(devType, id, partName, fileName, sizeBytes)
                        pitEntries.add(entry)
                        if (partName.equals("RECOVERY", true)) {
                            recoveryEntry = entry
                            log("RECOVERY bulundu: [$id] devType=$devType boyut=${formatBytes(sizeBytes)} ($sizeBytes byte) -> $fileName")
                        }
                    }
                }
                runOnUiThread {
                    val labels = pitEntries.map {
                        if (it.sizeBytes > 0L) "[${it.identifier}] ${it.partitionName} (${formatBytes(it.sizeBytes)})"
                        else "[${it.identifier}] ${it.partitionName}"
                    }
                    val adp = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
                    spinnerPartition.adapter = adp
                    val recIdx = pitEntries.indexOfFirst { it.partitionName.equals("RECOVERY", true) }
                    if (recIdx >= 0) spinnerPartition.setSelection(recIdx)
                    btnSavePit.isEnabled = true
                }
                log("Toplam ${pitEntries.size} bölüm listelendi.")
                return pitEntries.isNotEmpty()
            }
        }
        return false
    }

    private fun readPit() {
        isBusy = true
        updateButtons()
        try {
            log("--- PIT OKUMA ---")
            val ch = getOrOpenChannel()
            if (ch == null) {
                log("HATA: USB kanalı açılamadı.")
                return
            }
            run {
                if (!ensureSession(ch)) return
                if (readPitInternal(ch)) {
                    log("PIT hazır. Artık TWRP seçip flaşlayabilirsin.")
                } else {
                    log("RECOVERY bölümü bulunamadı veya PIT okunamadı.")
                }
            }
        } finally {
            isBusy = false
            updateButtons()
        }
    }

    private fun extractImageBytes(uri: Uri): ByteArray? {
        val raw = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val lower = selectedFileName.lowercase()
        if (!lower.endsWith(".tar") && !lower.endsWith(".tar.md5")) {
            return raw
        }
        val entries = OdinUtils.listTarEntries(raw)
        val target = cachedTarEntry?.let { sel -> entries.firstOrNull { it.name == sel.name } }
            ?: entries.firstOrNull { it.name.lowercase().endsWith("recovery.img") }
            ?: entries.firstOrNull()
        if (target == null) {
            log("HATA: TAR içinde flashlanabilir dosya bulunamadı.")
            return null
        }
        log("TAR içinden ayıklandı: ${target.name} (${target.size} byte)")
        return raw.copyOfRange(target.offset, target.offset + target.size)
    }

    private fun flashRecovery(uri: Uri) {
        isBusy = true
        updateButtons()
        runOnUiThread {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            progressBar.progress = 0
        }

        try {
            log("--- TWRP FLAŞLAMA BAŞLADI ---")
            val imgBytes = extractImageBytes(uri) ?: return
            val totalSize = imgBytes.size
            log("Gönderilecek imaj boyutu: $totalSize byte (${totalSize / 1024} KB)")

            val ch = getOrOpenChannel()
            if (ch == null) { log("HATA: USB kanalı açılamadı."); return }
            run {
                if (!ensureSession(ch)) return
                val entry = getSelectedPartition() ?: run {
                    if (!readPitInternal(ch)) {
                        log("HATA: RECOVERY bölüm bilgisi alınamadı.")
                        return
                    }
                    recoveryEntry!!
                }

                if (entry.sizeBytes > 0L) {
                    log("Hedef bölüm kapasitesi (${entry.partitionName}): ${formatBytes(entry.sizeBytes)} (${entry.sizeBytes} byte)")
                    if (totalSize.toLong() > entry.sizeBytes) {
                        log("HATA: İmaj boyutu ($totalSize byte) hedef bölüm kapasitesinden (${entry.sizeBytes} byte) BÜYÜK! Flaşlama iptal edildi.")
                        return
                    }
                }

                // Artik veriyi bosalt (mid-session claimInterface kaldirildi)
                val drain = ByteArray(maxOf(512, ch.epIn.maxPacketSize))
                var drained = 0
                while (ch.conn.bulkTransfer(ch.epIn, drain, drain.size, 150) > 0 && drained < 4096) {
                    drained += drain.size
                }
                if (drained > 0) log("epIn temizlendi: ~$drained byte")

                val packetSize = 131072
                val rPart = if (deviceProto != 0) {
                    val res = sendCmd(ch, 0x64, 5, packetSize)
                    log("CMD 0x64/5 (partSize=$packetSize) -> ${res?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
                    res
                } else {
                    log("CMD 0x64/5 atlandı (proto=0)")
                    null
                }
                val rTotal = sendCmd(ch, 0x64, 2, totalSize)
                log("CMD 0x64/2 (totalSize=$totalSize) -> ${rTotal?.joinToString("") { "%02x".format(it) } ?: "NULL"}")

                if ((deviceProto == 0 || rPart == null) && rTotal == null) {
                    log("Oturum yenileniyor (0x64/0)...")
                    sessionOpen = false
                    if (!ensureSession(ch)) return
                    if (deviceProto != 0) {
                        val rPart2 = sendCmd(ch, 0x64, 5, packetSize)
                        log("CMD 0x64/5 (2.) -> ${rPart2?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
                    }
                    val rTotal2 = sendCmd(ch, 0x64, 2, totalSize)
                    log("CMD 0x64/2 (2.) -> ${rTotal2?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
                }

                val partCount = (totalSize + packetSize - 1) / packetSize
                val startResp = sendCmd(ch, 0x66, 0)
                log("CMD 0x66/0 (start) -> ${startResp?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
                if (startResp == null) {
                    log("HATA: File Transfer başlatılamadı (0x66/0).")
                    return
                }

                val maxSeqParts = 240 // 240 * 131072 = 30 MiB per sequence
                val padBuf = ByteArray(packetSize)
                val ackBuf = ByteArray(maxOf(512, ch.epIn.maxPacketSize))
                var seqOffset = 0
                var seqIdx = 0
                var globalPartIdx = 0

                while (seqOffset < totalSize) {
                    val seqEffectiveBytes = minOf(maxSeqParts * packetSize, totalSize - seqOffset)
                    val seqParts = (seqEffectiveBytes + packetSize - 1) / packetSize
                    val seqPaddedBytes = seqParts * packetSize
                    val isLastSeq = (seqOffset + seqEffectiveBytes >= totalSize)

                    val seqHdr = sendCmd(ch, 0x66, 2, seqPaddedBytes)
                    log("SEQ #$seqIdx HDR (0x66/2 padded=$seqPaddedBytes eff=$seqEffectiveBytes) -> ${seqHdr?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
                    if (seqHdr == null) {
                        log("HATA: Sekans başlığı reddedildi (0x66/2).")
                        return
                    }

                    for (partInSeq in 0 until seqParts) {
                        val fileOffset = seqOffset + partInSeq * packetSize
                        val remaining = totalSize - fileOffset
                        val sendLen = minOf(packetSize, remaining)
                        val isLastPart = (fileOffset + sendLen >= totalSize)

                        System.arraycopy(imgBytes, fileOffset, padBuf, 0, sendLen)
                        if (sendLen < packetSize) {
                            java.util.Arrays.fill(padBuf, sendLen, packetSize, 0.toByte())
                        }

                        val usbChunk = 16384
                        var off = 0
                        while (off < packetSize) {
                            val len = minOf(usbChunk, packetSize - off)
                            val slice = padBuf.copyOfRange(off, off + len)
                            val t0 = System.currentTimeMillis()
                            val sent = ch.conn.bulkTransfer(ch.epOut, slice, len, 15000)
                            val dt = System.currentTimeMillis() - t0
                            if (sent != len) {
                                log("HATA: Veri gönderimi koptu (#$globalPartIdx off=$off sent=$sent/$len ${dt}ms).")
                                return
                            }
                            off += sent
                        }

                        val tAck = System.currentTimeMillis()
                        val rec = ch.conn.bulkTransfer(ch.epIn, ackBuf, ackBuf.size, 15000)
                        val dtAck = System.currentTimeMillis() - tAck
                        if (globalPartIdx < 3) {
                            val ackHex = if (rec > 0) ackBuf.copyOf(rec).joinToString("") { "%02x".format(it) } else "NULL"
                            log("ACK #$globalPartIdx (${dtAck}ms) -> $ackHex")
                        }
                        if (rec <= 0) {
                            log("HATA: Parça onayı alınamadı (#$globalPartIdx, rec=$rec ${dtAck}ms).")
                            return
                        }

                        globalPartIdx++
                        val doneBytes = minOf(fileOffset + sendLen, totalSize)
                        val pct = (doneBytes * 100L / totalSize).toInt()
                        runOnUiThread { progressBar.progress = pct }
                        if (globalPartIdx % 16 == 0 || isLastPart) {
                            log("Yazılıyor: %$pct ($globalPartIdx / $partCount)")
                        }
                    }

                    // ZLP (non-fatal) before sequence end command
                    ch.conn.bulkTransfer(ch.epOut, ByteArray(0), 0, 150)

                    val eofFlag = if (isLastSeq) 1 else 0
                    val seqEnd = sendCmd(
                        ch,
                        0x66,
                        3,
                        0,
                        seqEffectiveBytes,
                        0,
                        entry.deviceType,
                        entry.identifier,
                        eofFlag,
                        timeoutMs = 120000
                    )
                    log("SEQ #$seqIdx END (0x66/3 eff=$seqEffectiveBytes eof=$eofFlag) -> ${seqEnd?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
                    if (seqEnd == null || seqEnd.size < 4) {
                        log("HATA: Flash bitiş onayı alınamadı (0x66/3).")
                        return
                    }
                    val endCode = ByteBuffer.wrap(seqEnd).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                    if (endCode != 0x66) {
                        log("HATA: Beklenmeyen 0x66/3 cevabı: 0x${endCode.toString(16)}")
                        return
                    }

                    seqOffset += seqEffectiveBytes
                    seqIdx++
                }

                log("BAŞARILI! ${entry.partitionName} bölümüne yazıldı.")
                val rEnd = sendCmd(ch, 0x67, 0)
                log("CMD 0x67/0 (EndSession) -> ${rEnd?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
                if (cbAutoReboot.isChecked) {
                    val rReb = sendCmd(ch, 0x67, 1)
                    log("CMD 0x67/1 (Reboot) -> ${rReb?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
                    closeActiveChannel()
                    log("Auto-Reboot gönderildi.")
                } else {
                    closeActiveChannel()
                    log("Oturum temizce kapatıldı (0x67/0). Artık kabloyu çıkarıp Ses Kısma + Güç (7 sn), ekran kararınca hemen Ses Açma + Güç ile doğrudan TWRP'ye girebilirsin.")
                }
            }
        } catch (e: Exception) {
            log("FLAŞLAMA HATASI: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            runOnUiThread { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            isBusy = false
            updateButtons()
        }
    }

    private fun rebootDevice() {
        isBusy = true
        updateButtons()
        try {
            val ch = getOrOpenChannel()
            if (ch == null) {
                log("HATA: USB kanalı açılamadı.")
                return
            }
            if (!sessionOpen) {
                if (!ensureSession(ch)) {
                    log("HATA: Yeniden başlatma için Odin oturumu açılamadı.")
                    return
                }
            }
            val rEnd = sendCmd(ch, 0x67, 0)
            log("CMD 0x67/0 (end) -> ${rEnd?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
            val rReboot = sendCmd(ch, 0x67, 1)
            log("CMD 0x67/1 (reboot) -> ${rReboot?.joinToString("") { "%02x".format(it) } ?: "NULL"}")
            closeActiveChannel()
            if (rReboot != null || rEnd != null) {
                log("Yeniden başlatma komutu gönderildi.")
            } else {
                log("HATA: Cihaz yeniden başlatma komutuna yanıt vermedi. (Ses Kısma + Güç 7 sn ile çıkabilirsin.)")
            }
        } finally {
            isBusy = false
            updateButtons()
        }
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
        closeActiveChannel()
        if (receiverRegistered) {
            try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        }
    }

    private fun requestOrReadRawUsb(device: UsbDevice) {
        if (usbManager.hasPermission(device)) {
            readRawUsbInfo(device)
        } else {
            val permIntent = Intent(ACTION_USB_PERMISSION).apply { setPackage(packageName) }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            usbManager.requestPermission(device, PendingIntent.getBroadcast(this, 1, permIntent, flags))
        }
    }

    private fun readRawUsbInfo(device: UsbDevice) {
        Thread {
            val triple = UsbScsiHelper.findMassStorageInterface(device)
            if (triple == null) {
                runOnUiThread { tvUsbInfo.text = "USB Bellek: Mass Storage arayüzü bulunamadı." }
                return@Thread
            }
            val (iface, epIn, epOut) = triple
            val conn = usbManager.openDevice(device)
            if (conn == null) {
                runOnUiThread { tvUsbInfo.text = "USB Bellek: Cihaz açılamadı." }
                return@Thread
            }
            try {
                if (!conn.claimInterface(iface, true)) {
                    runOnUiThread { tvUsbInfo.text = "USB Bellek: Arayüz claim edilemedi (Android sistemce kilitli olabilir)." }
                    return@Thread
                }
                val info = UsbScsiHelper.readDiskInfo(conn, epOut, epIn)
                val fsName = if (info != null) UsbScsiHelper.detectFilesystem(conn, epOut, epIn) else "Bilinmiyor"
                conn.releaseInterface(iface)
                if (info != null) {
                    val text = "USB Bellek (RAW SCSI)\nModel: ${info.vendor} ${info.product}\nFormat: $fsName\nToplam: ${formatBytes(info.totalBytes)}\nSektör: ${info.blockSize} byte (${info.totalBlocks} blok)"
                    lastRawUsbName = device.deviceName
                    lastRawUsbText = text
                    runOnUiThread {
                        tvUsbInfo.text = text
                        pbUsbUsage.progress = 0
                    }
                    log("SCSI OK: ${info.vendor} ${info.product} - ${formatBytes(info.totalBytes)}")
                } else {
                    runOnUiThread { tvUsbInfo.text = "USB Bellek: SCSI yanıt vermedi (INQUIRY/READ CAPACITY)." }
                }
            } catch (e: Exception) {
                log("SCSI HATASI: ${e.message}")
            } finally {
                conn.close()
            }
        }.start()
    }

    private fun startRawUsbFormat(device: UsbDevice) {
        if (!usbManager.hasPermission(device)) {
            requestOrReadRawUsb(device)
            log("Önce USB iznini onaylayıp tekrar Biçimlendir'e bas.")
            return
        }
        Thread {
            log("--- USB FAT32 BİÇİMLENDİRME BAŞLADI ---")
            val triple = UsbScsiHelper.findMassStorageInterface(device) ?: return@Thread
            val (iface, epIn, epOut) = triple
            val conn = usbManager.openDevice(device) ?: return@Thread
            try {
                if (!conn.claimInterface(iface, true)) {
                    log("HATA: USB arayüzü alınamadı.")
                    return@Thread
                }
                val info = UsbScsiHelper.readDiskInfo(conn, epOut, epIn)
                if (info == null) {
                    log("HATA: Disk bilgisi okunamadı.")
                    return@Thread
                }
                UsbFormatter.formatFat32(conn, epOut, epIn, info.totalBlocks) { msg ->
                    log(msg)
                }
                conn.releaseInterface(iface)
            } catch (e: Exception) {
                log("FORMAT HATASI: ${e.message}")
            } finally {
                conn.close()
            }
        }.start()
    }

    private fun getSelectedPartition(): PitEntry? {
        val pos = if (::spinnerPartition.isInitialized) spinnerPartition.selectedItemPosition else -1
        return if (pos in pitEntries.indices) pitEntries[pos] else recoveryEntry
    }

    private fun saveCurrentPit() {
        val bytes = rawPitBytes
        if (bytes == null) {
            log("Önce 'PIT Oku' yapmalısın.")
            return
        }
        val name = "samotg_backup_${System.currentTimeMillis()}.pit"
        val saved = OdinUtils.savePitToDownloads(this, bytes, name)
        if (saved != null) {
            log("PIT yedeği kaydedildi: $saved (${bytes.size} byte)")
        } else {
            log("HATA: PIT yedeği kaydedilemedi.")
        }
    }

    private fun inspectTarFile(uri: Uri, checkMd5: Boolean) {
        try {
            val raw = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            if (checkMd5) {
                val (ok, msg) = OdinUtils.verifyTarMd5(raw)
                md5Failed = !ok
                log(msg)
            }
            val entries = OdinUtils.listTarEntries(raw)
            if (entries.isEmpty()) {
                log("TAR içinde dosya bulunamadı.")
                return
            }
            if (entries.size == 1) {
                cachedTarEntry = entries[0]
                log("TAR içeriği: ${entries[0].name} (${entries[0].size / 1024} KB)")
                return
            }
            val names = entries.map { "${it.name} (${it.size / 1024} KB)" }.toTypedArray()
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("TAR İçinden Dosya Seç")
                    .setItems(names) { _, which ->
                        cachedTarEntry = entries[which]
                        tvFileStatus.text = "TAR: ${entries[which].name}"
                        log("Seçilen TAR dosyası: ${entries[which].name}")
                    }
                    .setNegativeButton("İptal", null)
                    .show()
            }
        } catch (e: Exception) {
            log("TAR analiz hatası: ${e.message}")
        }
    }

    private fun adbRebootTarget(target: String) {
        val dev = usbManager.deviceList.values.firstOrNull { AdbRebootHelper.findAdbInterface(it) != null }
        if (dev == null) {
            log("ADB cihazı bulunamadı. Hedefte Geliştirici Seçenekleri -> USB Hata Ayıklama açık olsun.")
            return
        }
        if (!usbManager.hasPermission(dev)) {
            val intent = PendingIntent.getBroadcast(
                this, 0, Intent(ACTION_USB_PERMISSION),
                PendingIntent.FLAG_IMMUTABLE
            )
            usbManager.requestPermission(dev, intent)
            log("USB izni istendi. İzin verdikten sonra tekrar bas.")
            return
        }
        Thread {
            log("--- ADB REBOOT ($target) ---")
            AdbRebootHelper.sendReboot(this, usbManager, dev, target) { msg -> log(msg) }
        }.start()
    }
}
