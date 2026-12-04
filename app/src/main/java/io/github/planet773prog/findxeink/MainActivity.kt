package io.github.planet773prog.findxeink

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@SuppressLint("MissingPermission", "SetTextI18n")
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var device: EinkDevice

    // Panel geometry; replaced by the advertised record once a display is found.
    private var panel = Protocol.Panel(200, 200, 1, 2, 3, "Standard")

    private enum class Mode { PHOTO, TEXT, QR }
    private var mode = Mode.PHOTO
    private var photo: Bitmap? = null
    private var photoSettings = PhotoSettings()
    private var lastRender: RenderResult? = null
    private var renderJob: Job? = null

    // Views
    private lateinit var status: TextView
    private lateinit var panelInfo: TextView
    private lateinit var scanBtn: Button
    private lateinit var disconnectBtn: Button
    private lateinit var showAll: CheckBox
    private lateinit var deviceList: LinearLayout
    private lateinit var photoBox: LinearLayout
    private lateinit var textBox: LinearLayout
    private lateinit var qrBox: LinearLayout
    private lateinit var textInput: EditText
    private lateinit var textBold: CheckBox
    private lateinit var textFg: Spinner
    private lateinit var textBg: Spinner
    private lateinit var qrInput: EditText
    private lateinit var qrCard: CheckBox
    private lateinit var preview: ImageView
    private lateinit var sendBtn: Button
    private lateinit var progress: ProgressBar
    private lateinit var logView: TextView

    // Scanning
    private val found = LinkedHashMap<String, Pair<BluetoothDevice, Protocol.Panel?>>()
    private var scanning = false
    private var stopScanJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        device = EinkDevice(applicationContext, ::log) { c -> runOnUiThread { onConnectionState(c) } }
        setContentView(buildUi())
        onConnectionState(false)
        updatePanelInfo()
        handleShareIntent(intent)
        scheduleRender()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        stopScan()
        device.disconnect()
        scope.cancel()
        super.onDestroy()
    }

    // ───────────────────────────────────────────────────────────── UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun header(text: String) = TextView(this).apply {
        this.text = text
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(16), 0, dp(4))
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setPadding(0, dp(8), 0, 0)
    }

    private fun slider(
        parent: LinearLayout, name: String, min: Int, max: Int, value: Int, onChange: (Int) -> Unit,
    ) {
        val l = label("$name: $value")
        val sb = SeekBar(this).apply {
            this.max = max - min
            progress = value - min
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    l.text = "$name: ${p + min}"
                    if (fromUser) onChange(p + min)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        parent.addView(l)
        parent.addView(sb)
    }

    private fun <T> spinner(items: List<T>, labels: List<String>, selected: Int, onSelect: (T) -> Unit) =
        Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(selected)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = onSelect(items[pos])
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }

    private fun onTextChanged(et: EditText, f: () -> Unit) = et.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) = f()
    })

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }

        // Connection
        root.addView(header("Display"))
        status = TextView(this)
        root.addView(status)
        panelInfo = TextView(this).apply { textSize = 12f }
        root.addView(panelInfo)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        scanBtn = Button(this).apply { text = "Suchen"; setOnClickListener { onScanClicked() } }
        disconnectBtn = Button(this).apply { text = "Trennen"; setOnClickListener { device.disconnect() } }
        row.addView(scanBtn)
        row.addView(disconnectBtn)
        root.addView(row)
        showAll = CheckBox(this).apply { text = "Alle Bluetooth-Geräte anzeigen" }
        root.addView(showAll)
        deviceList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(deviceList)

        // Content type
        root.addView(header("Inhalt"))
        val group = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        Mode.entries.forEach { m ->
            group.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = when (m) { Mode.PHOTO -> "Foto"; Mode.TEXT -> "Text"; Mode.QR -> "QR-Code" }
                isChecked = m == mode
                setOnCheckedChangeListener { _, checked -> if (checked) { mode = m; updateModeVisibility(); scheduleRender() } }
            })
        }
        root.addView(group)

        // Photo
        photoBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        photoBox.addView(Button(this).apply {
            text = "Foto wählen"
            setOnClickListener {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"),
                    REQ_PHOTO,
                )
            }
        })
        val fitRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fitRow.addView(TextView(this).apply { text = "Ausschnitt: " })
        fitRow.addView(spinner(Fit.entries, Fit.entries.map { it.label }, 0) {
            photoSettings = photoSettings.copy(fit = it); scheduleRender()
        })
        fitRow.addView(Button(this).apply {
            text = "↻ 90°"
            setOnClickListener { photoSettings = photoSettings.copy(rotate = (photoSettings.rotate + 90) % 360); scheduleRender() }
        })
        photoBox.addView(fitRow)
        slider(photoBox, "Zoom %", 100, 400, 100) { photoSettings = photoSettings.copy(zoom = it); scheduleRender() }
        slider(photoBox, "Verschieben horizontal", -100, 100, 0) { photoSettings = photoSettings.copy(offsetX = it); scheduleRender() }
        slider(photoBox, "Verschieben vertikal", -100, 100, 0) { photoSettings = photoSettings.copy(offsetY = it); scheduleRender() }
        slider(photoBox, "Helligkeit", -100, 100, 0) { photoSettings = photoSettings.copy(brightness = it); scheduleRender() }
        slider(photoBox, "Kontrast", -100, 100, 0) { photoSettings = photoSettings.copy(contrast = it); scheduleRender() }
        slider(photoBox, "Sättigung", 0, 300, 100) { photoSettings = photoSettings.copy(saturation = it); scheduleRender() }
        val dRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        dRow.addView(TextView(this).apply { text = "Dithering: " })
        dRow.addView(spinner(Dither.entries, Dither.entries.map { it.label }, 0) {
            photoSettings = photoSettings.copy(dither = it); scheduleRender()
        })
        photoBox.addView(dRow)
        root.addView(photoBox)

        // Text
        textBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textInput = EditText(this).apply {
            hint = "Text (mehrzeilig möglich)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText("Hallo!")
        }
        onTextChanged(textInput) { scheduleRender() }
        textBox.addView(textInput)
        textBold = CheckBox(this).apply { text = "Fett"; isChecked = true; setOnCheckedChangeListener { _, _ -> scheduleRender() } }
        textBox.addView(textBold)
        val inks = ImagePipeline.INKS
        textBox.addView(label("Textfarbe"))
        textFg = spinner(inks, inks.map { it.label }, inks.indexOf(ImagePipeline.BLACK)) { scheduleRender() }
        textBox.addView(textFg)
        textBox.addView(label("Hintergrund"))
        textBg = spinner(inks, inks.map { it.label }, inks.indexOf(ImagePipeline.WHITE)) { scheduleRender() }
        textBox.addView(textBg)
        root.addView(textBox)

        // QR
        qrBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        qrInput = EditText(this).apply { hint = "Link, Telefonnummer, Text …"; setText("https://") }
        onTextChanged(qrInput) { scheduleRender() }
        qrBox.addView(qrInput)
        qrCard = CheckBox(this).apply { text = "Als Kontaktbildschirm senden (am Display doppelt drücken)" }
        qrBox.addView(qrCard)
        root.addView(qrBox)

        // Preview + send
        root.addView(header("Vorschau"))
        preview = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(280))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFFDDDDDD.toInt())
        }
        root.addView(preview)
        sendBtn = Button(this).apply { text = "An Display senden"; setOnClickListener { onSend() } }
        root.addView(sendBtn)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        root.addView(progress)

        root.addView(header("Protokoll"))
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextIsSelectable(true)
        }
        root.addView(logView)

        updateModeVisibility()
        return ScrollView(this).apply { addView(root, MATCH_PARENT, WRAP_CONTENT) }
    }

    private fun updateModeVisibility() {
        photoBox.visibility = if (mode == Mode.PHOTO) View.VISIBLE else View.GONE
        textBox.visibility = if (mode == Mode.TEXT) View.VISIBLE else View.GONE
        qrBox.visibility = if (mode == Mode.QR) View.VISIBLE else View.GONE
    }

    private fun updatePanelInfo() {
        panelInfo.text = "Panel: ${panel.width}×${panel.height} px, ${panel.bpp} bpp, Modell ${panel.model} (${panel.source})"
    }

    private fun onConnectionState(connected: Boolean) {
        status.text = if (connected) "● Verbunden" else "○ Nicht verbunden"
        disconnectBtn.isEnabled = connected
        sendBtn.isEnabled = connected && !device.busy
    }

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private fun log(msg: String) {
        runOnUiThread {
            val line = "${timeFmt.format(Date())} $msg\n"
            val text = line + logView.text
            logView.text = if (text.length > 8000) text.substring(0, 8000) else text
        }
    }

    // ───────────────────────────────────────────────────────────── rendering

    private fun currentSource(): Source? = when (mode) {
        Mode.PHOTO -> photo?.let { Source.Photo(it, photoSettings) }
        Mode.TEXT -> Source.Text(
            textInput.text.toString(),
            ImagePipeline.INKS[textFg.selectedItemPosition],
            ImagePipeline.INKS[textBg.selectedItemPosition],
            textBold.isChecked,
        )
        Mode.QR -> Source.Qr(qrInput.text.toString())
    }

    private fun scheduleRender() {
        if (!::preview.isInitialized) return
        renderJob?.cancel()
        val src = currentSource()
        val p = panel
        if (src == null) {
            lastRender = null
            preview.setImageDrawable(null)
            return
        }
        renderJob = scope.launch {
            delay(120) // debounce slider drags
            try {
                val r = withContext(Dispatchers.Default) { Renderer.render(src, p) }
                lastRender = r
                val d = BitmapDrawable(resources, r.previewBitmap()).apply { isFilterBitmap = false }
                preview.setImageDrawable(d)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastRender = null
                preview.setImageDrawable(null)
                toast(e.message ?: e.toString())
            }
        }
    }

    // ───────────────────────────────────────────────────────────── photo input

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PHOTO && resultCode == RESULT_OK) data?.data?.let { loadPhoto(it) }
    }

    private fun handleShareIntent(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val uri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        }
        uri?.let { loadPhoto(it) }
    }

    private fun loadPhoto(uri: Uri) {
        scope.launch {
            try {
                val bmp = withContext(Dispatchers.IO) { decode(uri) }
                photo = bmp
                photoSettings = photoSettings.copy(rotate = 0)
                if (mode != Mode.PHOTO) {
                    mode = Mode.PHOTO
                    updateModeVisibility()
                }
                scheduleRender()
            } catch (e: Exception) {
                toast("Bild konnte nicht geladen werden: ${e.message}")
            }
        }
    }

    /** Decode at most ~1600 px on the long side; ImageDecoder also applies EXIF rotation. */
    private fun decode(uri: Uri): Bitmap {
        val maxSide = 1600
        if (Build.VERSION.SDK_INT >= 28) {
            val src = ImageDecoder.createSource(contentResolver, uri)
            return ImageDecoder.decodeBitmap(src) { dec, info, _ ->
                dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val long = maxOf(info.size.width, info.size.height)
                if (long > maxSide) dec.setTargetSampleSize(long / maxSide)
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, opts) }
            ?: error("unbekanntes Format")
    }

    // ───────────────────────────────────────────────────────────── scanning

    private fun neededPermissions(): Array<String> = if (Build.VERSION.SDK_INT >= 31) arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.ACCESS_FINE_LOCATION,
    ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = neededPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        if (hasPermissions()) {
            onScanClicked()
            return
        }
        // Android 12+ works without location as long as SCAN/CONNECT are granted.
        val btOnly = Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (btOnly) {
            log("Standortberechtigung fehlt — versuche es trotzdem")
            startScan()
        } else {
            toast("Ohne Bluetooth-Berechtigung (und unter Android 11 Standort, genau) findet die App das Display nicht.")
        }
    }

    private fun onScanClicked() {
        if (scanning) { stopScan(); return }
        if (!hasPermissions()) {
            requestPermissions(neededPermissions(), REQ_PERMS)
            return
        }
        startScan()
    }

    private fun startScan() {
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) {
            toast("Bitte Bluetooth einschalten")
            try { startActivity(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) } catch (_: Exception) {}
            return
        }
        val lm = getSystemService(LOCATION_SERVICE) as LocationManager
        val locOn = if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        if (!locOn) {
            // Many phones return zero BLE results with location off — and say nothing.
            log("Standort ist aus — viele Handys liefern dann keine Bluetooth-Treffer")
            toast("Tipp: Standort einschalten, sonst findet Android oft nichts")
            if (Build.VERSION.SDK_INT < 31) {
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                return
            }
        }
        val scanner = adapter.bluetoothLeScanner ?: run { toast("Bluetooth-Scanner nicht verfügbar"); return }
        found.clear()
        deviceList.removeAllViews()
        scanning = true
        scanBtn.text = "Stopp"
        log("Suche … Display per Tastendruck aufwecken")
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, scanCallback)
        stopScanJob = scope.launch { delay(15_000); stopScan() }
    }

    private fun stopScan() {
        stopScanJob?.cancel()
        if (!scanning) return
        scanning = false
        if (::scanBtn.isInitialized) scanBtn.text = "Suchen"
        try {
            (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {}
        if (found.isEmpty()) log("Kein Display gefunden. Offizielle App schliessen, Kopplung in den Einstellungen entfernen, Standort an.")
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val rec = result.scanRecord
            val dev = result.device
            val name = rec?.deviceName ?: try { dev.name } catch (_: SecurityException) { null }
            val mfr = rec?.getManufacturerSpecificData(Protocol.COMPANY_ID)
            val hasSvc = rec?.serviceUuids?.any { it.uuid == Protocol.SCAN_UUID } == true
            val isFx = mfr != null || hasSvc || name?.contains("FindX", ignoreCase = true) == true
            if (!isFx && !(showAll.isChecked && name != null)) return
            val p = Protocol.decodeManufacturer(mfr, name)
            val known = found[dev.address]
            found[dev.address] = dev to (p ?: known?.second)
            if (known == null) runOnUiThread { addDeviceButton(dev, name, isFx, result.rssi) }
        }

        override fun onScanFailed(errorCode: Int) {
            log("Suche fehlgeschlagen (Fehler $errorCode)")
            runOnUiThread { stopScan() }
        }
    }

    private fun addDeviceButton(dev: BluetoothDevice, name: String?, isFx: Boolean, rssi: Int) {
        deviceList.addView(Button(this).apply {
            text = "${if (isFx) "★ " else ""}${name ?: "(ohne Namen)"}  ·  ${dev.address}  ·  $rssi dBm"
            isAllCaps = false
            setOnClickListener { connectTo(dev, name) }
        })
    }

    private fun connectTo(dev: BluetoothDevice, name: String?) {
        stopScan()
        found[dev.address]?.second?.let {
            panel = it
            log("Panel aus Advertising: ${it.width}×${it.height}, Typ ${it.type}")
        } ?: run {
            panel = panel.copy(model = Protocol.modelForName(name), source = "Standard (kein Advertising-Datensatz)")
        }
        updatePanelInfo()
        scheduleRender()
        scope.launch {
            status.text = "… verbinde"
            device.connect(dev)
        }
    }

    // ───────────────────────────────────────────────────────────── sending

    private fun onSend() {
        val r = lastRender ?: run { toast("Nichts zu senden — erst Inhalt wählen"); return }
        if (!device.connected) { toast("Nicht verbunden"); return }
        val family = if (mode == Mode.QR && qrCard.isChecked) Protocol.Family.CARD else Protocol.Family.PICTURE
        sendBtn.isEnabled = false
        progress.progress = 0
        progress.visibility = View.VISIBLE
        scope.launch {
            val res = try {
                device.send(r.packed, family) { done, total ->
                    runOnUiThread { progress.progress = done * 100 / total }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                EinkDevice.Result(false, e.message ?: e.toString())
            }
            progress.visibility = View.GONE
            onConnectionState(device.connected)
            log(res.message)
            toast(
                if (res.ok && family == Protocol.Family.CARD) "${res.message} — am Display doppelt drücken"
                else if (res.ok) "${res.message} — das Display braucht ein paar Sekunden"
                else res.message,
            )
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_PHOTO = 1
        private const val REQ_PERMS = 2
    }
}
