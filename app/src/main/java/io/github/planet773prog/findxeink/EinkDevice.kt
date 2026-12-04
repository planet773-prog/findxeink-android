package io.github.planet773prog.findxeink

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * BLE transport for FindXeink displays — a port of device.js.
 *
 * Differences to the Web Bluetooth version: Android lets us negotiate and read
 * the MTU, so the chunk size is derived from it instead of guessed, and every GATT
 * operation is strictly serialised (Android drops overlapping operations).
 */
@SuppressLint("MissingPermission") // permissions are checked by MainActivity before any call
class EinkDevice(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onState: (Boolean) -> Unit,
) {
    private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var rx: BluetoothGattCharacteristic? = null

    var mtu = 23
        private set
    var chunkSize = DEFAULT_CHUNK
        private set
    var connected = false
        private set
    @Volatile var busy = false
        private set

    // One pending deferred per GATT operation type; ops are serialised by the caller.
    private var connectWait: CompletableDeferred<Boolean>? = null
    private var servicesWait: CompletableDeferred<Boolean>? = null
    private var mtuWait: CompletableDeferred<Int>? = null
    private var descWait: CompletableDeferred<Boolean>? = null
    private var writeWait: CompletableDeferred<Boolean>? = null

    private class Waiter(val match: (Protocol.Frame) -> Boolean, val d: CompletableDeferred<Protocol.Frame>)
    private val waiters = mutableListOf<Waiter>()

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                connectWait?.complete(true)
            } else {
                if (newState != BluetoothProfile.STATE_CONNECTED) {
                    val was = connected
                    cleanup()
                    if (was) log("Verbindung getrennt (Status $status)")
                }
                connectWait?.complete(false)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            servicesWait?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            mtuWait?.complete(if (status == BluetoothGatt.GATT_SUCCESS) newMtu else 23)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            descWait?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            writeWait?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        // API 33+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handleNotify(c, value)
        }

        // API < 33
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleNotify(c, c.value ?: return)
        }
    }

    private fun handleNotify(c: BluetoothGattCharacteristic, value: ByteArray) {
        // Only trust the designated RX characteristic (0xFFF5 "Verify" can notify too).
        if (c.uuid != rx?.uuid || value.isEmpty()) return
        val f = Protocol.parseFrame(value)
        if (f == null) {
            log("RX ${value.size} Bytes (kein Gerätepaket): ${Protocol.hex(value)}")
            return
        }
        log("RX ${f.describe()}")
        synchronized(waiters) {
            val it = waiters.iterator()
            while (it.hasNext()) {
                val w = it.next()
                if (w.match(f)) { it.remove(); w.d.complete(f) }
            }
        }
    }

    private fun cleanup() {
        connected = false
        busy = false
        tx = null
        rx = null
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        synchronized(waiters) {
            waiters.forEach { it.d.cancel() }
            waiters.clear()
        }
        onState(false)
    }

    suspend fun connect(device: BluetoothDevice): Boolean {
        disconnect()
        for (attempt in 1..2) {
            log("Verbinde mit ${device.name ?: device.address} (Versuch $attempt) …")
            val cw = CompletableDeferred<Boolean>().also { connectWait = it }
            val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            gatt = g
            val ok = withTimeoutOrNull(12_000) { cw.await() } ?: false
            if (ok && setup(g)) {
                connected = true
                onState(true)
                log("Verbunden — MTU $mtu, Paketgrösse $chunkSize Bytes")
                return true
            }
            cleanup()
            // Status 133 is common on the first try; the peripheral needs a moment.
            delay(1200L * attempt)
        }
        log("Verbindung fehlgeschlagen. Display per Tastendruck aufwecken und offizielle App schliessen.")
        return false
    }

    private suspend fun setup(g: BluetoothGatt): Boolean {
        // Request a large MTU first; the vendor app asks for 247.
        val mw = CompletableDeferred<Int>().also { mtuWait = it }
        mtu = if (g.requestMtu(247)) withTimeoutOrNull(3000) { mw.await() } ?: 23 else 23
        // Frame overhead is 10 bytes, ATT header 3. Cap at 200 like the vendor app;
        // with the default MTU of 23 this lands on the vendor's 10-byte fallback.
        chunkSize = (mtu - 3 - 10).coerceIn(FALLBACK_CHUNK, DEFAULT_CHUNK)

        val sw = CompletableDeferred<Boolean>().also { servicesWait = it }
        if (!g.discoverServices()) return false
        if (withTimeoutOrNull(10_000) { sw.await() } != true) {
            log("Dienste nicht gefunden")
            return false
        }
        val svc = g.getService(Protocol.SVC_FFF0)
        if (svc == null) {
            log("Dienst 0xFFF0 fehlt — ist das ein FindXeink-Display?")
            return false
        }
        val t = svc.getCharacteristic(Protocol.CHR_FFF3) ?: run { log("0xFFF3 fehlt"); return false }
        val r = svc.getCharacteristic(Protocol.CHR_FFF4) ?: t.also { log("Kein 0xFFF4 — höre auf 0xFFF3") }
        tx = t
        rx = r

        g.setCharacteristicNotification(r, true)
        val cccd = r.getDescriptor(Protocol.CCCD)
        if (cccd != null) {
            val value = if (r.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            val dw = CompletableDeferred<Boolean>().also { descWait = it }
            val started = if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, value) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
            if (!started || withTimeoutOrNull(5000) { dw.await() } != true) {
                log("Benachrichtigungen konnten nicht aktiviert werden")
                return false
            }
        }
        return true
    }

    fun disconnect() {
        val g = gatt ?: return
        try { g.disconnect() } catch (_: Exception) {}
        cleanup()
    }

    private suspend fun writeFrame(bytes: ByteArray) {
        val g = gatt ?: error("Nicht verbunden")
        val c = tx ?: error("Nicht verbunden")
        val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        repeat(50) {
            val ww = CompletableDeferred<Boolean>().also { writeWait = it }
            val started = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, bytes, type) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.writeType = type
                @Suppress("DEPRECATION")
                c.value = bytes
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
            if (started) {
                // Android confirms even no-response writes once they are queued; the
                // next write must wait for that or it is rejected as busy.
                withTimeoutOrNull(2000) { ww.await() }
                return
            }
            delay(15) // stack busy — retry
        }
        error("Schreiben fehlgeschlagen (Bluetooth-Stack beschäftigt)")
    }

    private fun waitFor(match: (Protocol.Frame) -> Boolean): CompletableDeferred<Protocol.Frame> {
        val d = CompletableDeferred<Protocol.Frame>()
        synchronized(waiters) { waiters.add(Waiter(match, d)) }
        return d
    }

    private fun dropWaiter(d: CompletableDeferred<Protocol.Frame>) {
        synchronized(waiters) { waiters.removeAll { it.d === d } }
    }

    data class Result(val ok: Boolean, val message: String)

    /** Send a packed image and wait for the device's status frame. */
    suspend fun send(packed: ByteArray, family: Protocol.Family, onProgress: (Int, Int) -> Unit): Result {
        check(connected) { "Nicht verbunden" }
        check(!busy) { "Übertragung läuft bereits" }
        busy = true
        try {
            val t0 = System.currentTimeMillis()
            var r = sendOnce(packed, family, chunkSize, onProgress)
            if (r == null && chunkSize > FALLBACK_CHUNK && connected) {
                log("Keine Bestätigung bei $chunkSize Bytes — neuer Versuch mit $FALLBACK_CHUNK")
                r = sendOnce(packed, family, FALLBACK_CHUNK, onProgress)
                if (r != null) chunkSize = FALLBACK_CHUNK
            }
            val ms = System.currentTimeMillis() - t0
            return when {
                r == null -> Result(false, "Keine Antwort vom Display")
                r.ok -> Result(true, "Gesendet in ${ms / 1000.0} s")
                else -> Result(false, "Display meldet: ${Protocol.statusName(r.status ?: -1)}")
            }
        } finally {
            busy = false
        }
    }

    private suspend fun sendOnce(
        packed: ByteArray, family: Protocol.Family, size: Int, onProgress: (Int, Int) -> Unit,
    ): Protocol.Frame? {
        val tr = Protocol.buildTransfer(packed, family, size)
        log("TX Start: ${packed.size} Bytes in ${tr.data.size} Paketen à $size")
        // Arm the latch before writing: a fast reply can beat us.
        val ready = waitFor { it.isReady }
        writeFrame(tr.start)
        if (withTimeoutOrNull(READY_TIMEOUT_MS) { ready.await() } == null) {
            dropWaiter(ready)
            log("Display hat den Startbefehl nicht beantwortet")
            return null
        }
        val status = waitFor { it.isStatus }
        tr.data.forEachIndexed { i, frame ->
            writeFrame(frame)
            onProgress(i + 1, tr.data.size)
        }
        val f = withTimeoutOrNull(STATUS_TIMEOUT_MS) { status.await() }
        if (f == null) {
            dropWaiter(status)
            log("Kein Statuspaket erhalten")
        }
        return f
    }

    companion object {
        const val DEFAULT_CHUNK = 200
        const val FALLBACK_CHUNK = 10
        const val READY_TIMEOUT_MS = 6000L
        const val STATUS_TIMEOUT_MS = 20000L
    }
}
