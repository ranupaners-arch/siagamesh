package dev.kukerjain.siagamesh.mesh.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import android.util.Log
import dev.kukerjain.siagamesh.mesh.protocol.Packet
import dev.kukerjain.siagamesh.mesh.protocol.PacketCodec
import dev.kukerjain.siagamesh.mesh.protocol.Reassembler
import dev.kukerjain.siagamesh.mesh.protocol.fragment
import java.util.ArrayDeque
import java.util.UUID

/** Kejadian dari transport. Semua dipanggil di thread [handler] milik pemakai. */
interface TransportListener {
    /** Peer dengan ID [peerId] terlihat di scan. */
    fun onPeerSighted(peerId: String)

    /** Koneksi siap dipakai kirim/terima. [peerId] sudah diketahui hanya untuk link yang kita mulai. */
    fun onLinkUp(linkId: String, peerId: String?)

    fun onLinkDown(linkId: String)

    fun onPacket(linkId: String, packet: Packet)

    /** Iklan BLE berhasil ([ok] = true) atau tidak didukung / gagal terus. */
    fun onAdvertisingChanged(ok: Boolean)
}

/**
 * Transport BLE: tiap HP sekaligus peripheral (advertise + GATT server) dan central (scan + GATT client).
 *
 * Aturan agar tidak terjadi dua koneksi per pasangan: HP dengan ID lebih besar yang memulai koneksi.
 * Pengecualian: HP yang tidak bisa memancarkan iklan tidak akan pernah ditemukan, jadi ia yang
 * memulai koneksi ke semua HP yang ia lihat.
 * Satu koneksi membawa dua arah: client menulis ke [RX_UUID], server mengirim notifikasi lewat [TX_UUID].
 *
 * Izin runtime dan status Bluetooth diperiksa pemanggil sebelum [start].
 */
@SuppressLint("MissingPermission")
class BleTransport(
    private val context: Context,
    private val localId: String,
    private val handler: Handler,
    private val listener: TransportListener,
) {
    private class Link(val id: String, val peerId: String?) {
        val reassembler = Reassembler()
        val queue = ArrayDeque<ByteArray>()
        var busy = false
        var ready = false
        /** Berapa kali berturut-turut kirim ditolak (API lama tidak membedakan sibuk dan gagal). */
        var busyStrikes = 0
        var payload = DEFAULT_PAYLOAD
        var gatt: BluetoothGatt? = null
        var device: BluetoothDevice? = null
        var tx: BluetoothGattCharacteristic? = null
        var rx: BluetoothGattCharacteristic? = null
    }

    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val adapter get() = manager?.adapter

    private var server: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var txChar: BluetoothGattCharacteristic? = null

    private val clientLinks = HashMap<String, Link>()
    private val serverLinks = HashMap<String, Link>()
    private val retryAt = HashMap<String, Long>()
    private var started = false
    /** false bila HP ini tidak bisa memancarkan iklan; lihat aturan koneksi di atas. */
    private var advertising = false
    private var advertiseFailures = 0
    private var lastScanResultAt = 0L
    private var lastScanStartAt = 0L

    // ---- siklus hidup ----

    /** @return false bila perangkat tidak bisa menjadi peripheral/central. */
    fun start(): Boolean {
        if (started) return true
        val ad = adapter ?: return false
        if (!ad.isEnabled) return false
        advertiser = ad.bluetoothLeAdvertiser
        scanner = ad.bluetoothLeScanner
        if (scanner == null) return false
        started = true
        lastScanResultAt = System.currentTimeMillis()
        openServer()
        // Dianggap bisa beriklan sampai terbukti gagal, supaya aturan koneksi tidak goyah di awal.
        advertising = advertiser != null && server != null
        listener.onAdvertisingChanged(advertising)
        if (advertising) startAdvertising()
        startScan()
        handler.postDelayed(watchdog, WATCHDOG_MS)
        return true
    }

    /**
     * Scan atau iklan BLE kadang berhenti diam-diam (OEM, stack Bluetooth macet). Bila lama
     * tidak ada hasil scan dan tidak ada koneksi, nyalakan ulang keduanya.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            if (!started) return
            val now = System.currentTimeMillis()
            val idle = clientLinks.isEmpty() && serverLinks.isEmpty()
            if (idle && now - lastScanResultAt > SCAN_STALE_MS && now - lastScanStartAt > SCAN_STALE_MS) {
                Log.w(TAG, "Watchdog: tidak ada hasil scan, nyalakan ulang scan dan iklan")
                try { scanner?.stopScan(scanCallback) } catch (e: RuntimeException) { Log.w(TAG, "stopScan", e) }
                startScan()
                if (advertiser != null && server != null) restartAdvertising()
            }
            handler.postDelayed(this, WATCHDOG_MS)
        }
    }

    private fun setAdvertising(ok: Boolean) {
        if (advertising == ok) return
        advertising = ok
        listener.onAdvertisingChanged(ok)
    }

    fun stop() {
        if (!started) return
        started = false
        try { scanner?.stopScan(scanCallback) } catch (e: RuntimeException) { Log.w(TAG, "stopScan", e) }
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (e: RuntimeException) { Log.w(TAG, "stopAdv", e) }
        (clientLinks.values + serverLinks.values).forEach { if (it.ready) listener.onLinkDown(it.id) }
        clientLinks.values.forEach { closeGatt(it.gatt) }
        clientLinks.clear()
        serverLinks.clear()
        try { server?.close() } catch (e: RuntimeException) { Log.w(TAG, "server.close", e) }
        server = null
        scanner = null
        advertiser = null
        txChar = null
        retryAt.clear()
        handler.removeCallbacks(watchdog)
    }

    // ---- kirim ----

    fun linkIds(): List<String> = (clientLinks.values + serverLinks.values).filter { it.ready }.map { it.id }

    fun send(linkId: String, packet: Packet) {
        val link = findLink(linkId)?.takeIf { it.ready } ?: return
        val bytes = try { PacketCodec.encode(packet) } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Paket tidak bisa di-encode", e); return
        }
        fragment(bytes, link.payload).forEach(link.queue::add)
        pump(link)
    }

    private fun findLink(id: String): Link? = when {
        id.startsWith(CLIENT) -> clientLinks[id.removePrefix(CLIENT)]
        id.startsWith(SERVER) -> serverLinks[id.removePrefix(SERVER)]
        else -> null
    }

    private fun pump(link: Link) {
        if (link.busy || link.queue.isEmpty() || !link.ready) return
        val chunk = link.queue.peek() ?: return
        when (if (link.gatt != null) writeClient(link, chunk) else notifyServer(link, chunk)) {
            Send.OK -> {
                link.queue.poll()
                link.busy = true
                link.busyStrikes = 0
            }
            // Android 13+: operasi GATT sebelumnya belum selesai. Coba lagi sebentar lagi, jangan putuskan.
            Send.BUSY -> {
                link.busy = true
                handler.postDelayed({
                    link.busy = false
                    if (link.ready) pump(link)
                }, BUSY_RETRY_MS)
            }
            Send.FAIL -> {
                Log.w(TAG, "Kirim gagal, tutup ${link.id}")
                dropLink(link)
            }
        }
    }

    private enum class Send { OK, BUSY, FAIL }

    private fun status(code: Int): Send = when (code) {
        BluetoothStatusCodes.SUCCESS -> Send.OK
        BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> Send.BUSY
        else -> Send.FAIL
    }

    @Suppress("DEPRECATION")
    private fun writeClient(link: Link, chunk: ByteArray): Send {
        val gatt = link.gatt ?: return Send.FAIL
        val rx = link.rx ?: return Send.FAIL
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                status(gatt.writeCharacteristic(rx, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT))
            } else {
                rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                rx.value = chunk
                // Android 12 ke bawah: false bisa berarti sibuk maupun gagal; anggap sibuk sekali dulu.
                if (gatt.writeCharacteristic(rx)) Send.OK else busyOrFail(link)
            }
        } catch (e: RuntimeException) {
            Send.FAIL
        }
    }

    /** Untuk API lama yang hanya memberi true/false: izinkan beberapa kali "sibuk" sebelum dianggap gagal. */
    private fun busyOrFail(link: Link): Send {
        link.busyStrikes++
        return if (link.busyStrikes <= MAX_BUSY_STRIKES) Send.BUSY else Send.FAIL
    }

    @Suppress("DEPRECATION")
    private fun notifyServer(link: Link, chunk: ByteArray): Send {
        val srv = server ?: return Send.FAIL
        val tx = txChar ?: return Send.FAIL
        val dev = link.device ?: return Send.FAIL
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                status(srv.notifyCharacteristicChanged(dev, tx, false, chunk))
            } else {
                tx.value = chunk
                if (srv.notifyCharacteristicChanged(dev, tx, false)) Send.OK else busyOrFail(link)
            }
        } catch (e: RuntimeException) {
            Send.FAIL
        }
    }

    private fun dropLink(link: Link) {
        val wasReady = link.ready
        link.ready = false
        link.queue.clear()
        if (link.gatt != null) {
            clientLinks.remove(link.id.removePrefix(CLIENT))
            closeGatt(link.gatt)
            link.peerId?.let { retryAt[it] = System.currentTimeMillis() + RETRY_DELAY_MS }
        } else {
            serverLinks.remove(link.id.removePrefix(SERVER))
            link.device?.let { try { server?.cancelConnection(it) } catch (e: RuntimeException) { Log.w(TAG, "cancel", e) } }
        }
        if (wasReady) listener.onLinkDown(link.id)
        restartAdvertising()
    }

    private fun closeGatt(gatt: BluetoothGatt?) {
        try { gatt?.disconnect() } catch (e: RuntimeException) { Log.w(TAG, "disconnect", e) }
        try { gatt?.close() } catch (e: RuntimeException) { Log.w(TAG, "close", e) }
    }

    private fun receive(link: Link, chunk: ByteArray) {
        link.reassembler.feed(chunk).forEach { listener.onPacket(link.id, it) }
    }

    // ---- advertise ----

    private fun startAdvertising() {
        val adv = advertiser ?: return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SERVICE_UUID))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(ParcelUuid(SERVICE_UUID), PacketCodec.hexToBytes(localId))
            .build()
        try {
            adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
        } catch (e: RuntimeException) {
            Log.w(TAG, "startAdvertising", e)
        }
    }

    private fun restartAdvertising() {
        if (!started) return
        try { advertiser?.stopAdvertising(advertiseCallback) } catch (e: RuntimeException) { Log.w(TAG, "stopAdv", e) }
        handler.postDelayed({ if (started) startAdvertising() }, 300)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            handler.post {
                advertiseFailures = 0
                setAdvertising(true)
            }
        }

        override fun onStartFailure(errorCode: Int) {
            // ALREADY_STARTED (3) wajar saat restart cepat.
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) return
            Log.w(TAG, "Advertise gagal: $errorCode")
            handler.post {
                if (!started) return@post
                if (errorCode == ADVERTISE_FAILED_FEATURE_UNSUPPORTED) {
                    setAdvertising(false)
                    return@post
                }
                // Gagal sementara (terlalu banyak pengiklan, galat internal): coba lagi dengan jeda.
                advertiseFailures++
                if (advertiseFailures >= 3) setAdvertising(false)
                handler.postDelayed({ if (started) startAdvertising() }, minOf(30_000L, 3_000L * advertiseFailures))
            }
        }
    }

    // ---- scan + client ----

    private fun startScan() {
        val sc = scanner ?: return
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build()
        lastScanStartAt = System.currentTimeMillis()
        try {
            sc.startScan(listOf(filter), settings, scanCallback)
        } catch (e: RuntimeException) {
            Log.w(TAG, "startScan", e)
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val idBytes = result.scanRecord?.getServiceData(ParcelUuid(SERVICE_UUID)) ?: return
            if (idBytes.size != Packet.ID_BYTES) return
            val peerId = PacketCodec.bytesToHex(idBytes)
            val device = result.device
            handler.post {
                lastScanResultAt = System.currentTimeMillis()
                onScanned(peerId, device)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w(TAG, "Scan gagal: $errorCode")
        }
    }

    private fun onScanned(peerId: String, device: BluetoothDevice) {
        if (!started || peerId == localId) return
        listener.onPeerSighted(peerId)
        // Peer yang memulai, kecuali kita tidak bisa beriklan sehingga peer tak bisa menemukan kita.
        if (localId < peerId && advertising) return
        if (clientLinks.values.any { it.peerId == peerId }) return
        // Sudah tersambung lewat arah sebaliknya (peer menyambung ke server kita).
        if (serverLinks.values.any { it.ready && it.device?.address == device.address }) return
        // Sisakan slot untuk koneksi masuk; Android membatasi total sekitar 7 koneksi.
        if (clientLinks.size >= MAX_CLIENT_LINKS) return
        if (System.currentTimeMillis() < (retryAt[peerId] ?: 0)) return
        connect(peerId, device)
    }

    private fun connect(peerId: String, device: BluetoothDevice) {
        val link = Link(CLIENT + device.address, peerId)
        link.device = device
        val gatt = try {
            device.connectGatt(context, false, clientCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: RuntimeException) {
            Log.w(TAG, "connectGatt", e); null
        } ?: run { retryAt[peerId] = System.currentTimeMillis() + RETRY_DELAY_MS; return }
        link.gatt = gatt
        clientLinks[device.address] = link
        // Batas waktu sampai siap: koneksi menggantung ditutup.
        handler.postDelayed({
            if (clientLinks[device.address] === link && !link.ready) {
                Log.w(TAG, "Koneksi ke $peerId kelamaan, ditutup")
                dropLink(link)
            }
        }, SETUP_TIMEOUT_MS)
    }

    private fun clientLink(gatt: BluetoothGatt): Link? = clientLinks[gatt.device.address]?.takeIf { it.gatt === gatt }

    private val clientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            handler.post {
                val link = clientLink(gatt)
                if (link == null) { closeGatt(gatt); return@post }
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!gatt.requestMtu(REQUEST_MTU)) gatt.discoverServices()
                } else {
                    dropLink(link)
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            handler.post {
                val link = clientLink(gatt) ?: return@post
                if (status == BluetoothGatt.GATT_SUCCESS) link.payload = (mtu - 3).coerceAtLeast(DEFAULT_PAYLOAD)
                if (!gatt.discoverServices()) dropLink(link)
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            handler.post {
                val link = clientLink(gatt) ?: return@post
                val service = gatt.getService(SERVICE_UUID)
                val rx = service?.getCharacteristic(RX_UUID)
                val tx = service?.getCharacteristic(TX_UUID)
                val cccd = tx?.getDescriptor(CCCD_UUID)
                if (status != BluetoothGatt.GATT_SUCCESS || rx == null || tx == null || cccd == null) {
                    dropLink(link); return@post
                }
                link.rx = rx
                link.tx = tx
                if (!gatt.setCharacteristicNotification(tx, true) || !writeCccd(gatt, cccd)) dropLink(link)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            handler.post {
                val link = clientLink(gatt) ?: return@post
                if (status != BluetoothGatt.GATT_SUCCESS) { dropLink(link); return@post }
                link.ready = true
                listener.onLinkUp(link.id, link.peerId)
            }
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            handler.post {
                val link = clientLink(gatt) ?: return@post
                if (status != BluetoothGatt.GATT_SUCCESS) { dropLink(link); return@post }
                link.busy = false
                pump(link)
            }
        }

        // Dua overload: Android 13+ memanggil yang ber-value; yang lama untuk Android 12 ke bawah.
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            handler.post { clientLink(gatt)?.let { receive(it, value) } }
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        @Deprecated("Dipakai Android 12 ke bawah")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= 33) return
            val value = characteristic.value ?: return
            handler.post { clientLink(gatt)?.let { receive(it, value) } }
        }
    }

    @Suppress("DEPRECATION")
    private fun writeCccd(gatt: BluetoothGatt, cccd: BluetoothGattDescriptor): Boolean = try {
        if (Build.VERSION.SDK_INT >= 33) {
            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
        } else {
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            gatt.writeDescriptor(cccd)
        }
    } catch (e: RuntimeException) {
        false
    }

    // ---- GATT server ----

    private fun openServer() {
        val srv = manager?.openGattServer(context, serverCallback) ?: return
        val rx = BluetoothGattCharacteristic(
            RX_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val tx = BluetoothGattCharacteristic(
            TX_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        tx.addDescriptor(
            BluetoothGattDescriptor(
                CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            ),
        )
        val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(rx)
        service.addCharacteristic(tx)
        srv.addService(service)
        txChar = tx
        server = srv
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    serverLinks.getOrPut(device.address) { Link(SERVER + device.address, null).also { it.device = device } }
                } else {
                    serverLinks[device.address]?.let { dropLink(it) }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            handler.post {
                serverLinks[device.address]?.payload = (mtu - 3).coerceAtLeast(DEFAULT_PAYLOAD)
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            handler.post {
                val isCccd = descriptor.uuid == CCCD_UUID
                if (responseNeeded) {
                    server?.sendResponse(
                        device, requestId,
                        if (isCccd) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,
                        offset, value,
                    )
                }
                val link = serverLinks[device.address] ?: return@post
                if (isCccd && value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) && !link.ready) {
                    link.ready = true
                    listener.onLinkUp(link.id, null)
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            handler.post {
                val ok = characteristic.uuid == RX_UUID && !preparedWrite
                if (responseNeeded) {
                    server?.sendResponse(
                        device, requestId,
                        if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,
                        offset, null,
                    )
                }
                if (ok) serverLinks[device.address]?.let { receive(it, value) }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            handler.post {
                val link = serverLinks[device.address] ?: return@post
                if (status != BluetoothGatt.GATT_SUCCESS) { dropLink(link); return@post }
                link.busy = false
                pump(link)
            }
        }
    }

    companion object {
        private const val TAG = "BleTransport"
        private const val CLIENT = "c:"
        private const val SERVER = "s:"
        private const val DEFAULT_PAYLOAD = 20
        private const val REQUEST_MTU = 247
        private const val SETUP_TIMEOUT_MS = 15_000L
        private const val RETRY_DELAY_MS = 5_000L
        private const val MAX_CLIENT_LINKS = 4
        private const val BUSY_RETRY_MS = 50L
        private const val MAX_BUSY_STRIKES = 5
        private const val WATCHDOG_MS = 60_000L
        private const val SCAN_STALE_MS = 120_000L

        val SERVICE_UUID: UUID = UUID.fromString("7d1f0a10-5a1a-4c3e-9b8e-3a6e51a9e001")
        val RX_UUID: UUID = UUID.fromString("7d1f0a10-5a1a-4c3e-9b8e-3a6e51a9e002")
        val TX_UUID: UUID = UUID.fromString("7d1f0a10-5a1a-4c3e-9b8e-3a6e51a9e003")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
