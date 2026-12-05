package com.bikertalk

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var tvStatus: TextView
    private lateinit var spDevices: Spinner
    private lateinit var btnHost: Button
    private lateinit var btnJoin: Button
    private lateinit var btnStop: Button
    private lateinit var swMute: Switch
    private lateinit var swVox: Switch
    private lateinit var sbVolume: SeekBar

    private var service: IntercomService? = null
    private var pending: (() -> Unit)? = null
    private var devices: List<BluetoothDevice> = emptyList()

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as IntercomService.LocalBinder).service
            service = s
            s.listener = IntercomService.Listener { state, text -> showStatus(state, text) }
            showStatus(s.state, s.statusText)
            applyControls()
            pending?.invoke()
            pending = null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        spDevices = findViewById(R.id.spDevices)
        btnHost = findViewById(R.id.btnHost)
        btnJoin = findViewById(R.id.btnJoin)
        btnStop = findViewById(R.id.btnStop)
        swMute = findViewById(R.id.swMute)
        swVox = findViewById(R.id.swVox)
        sbVolume = findViewById(R.id.sbVolume)

        btnHost.setOnClickListener { withPermissions { launch { it.startHost() } } }
        btnJoin.setOnClickListener {
            withPermissions {
                val dev = devices.getOrNull(spDevices.selectedItemPosition)
                if (dev == null) {
                    Toast.makeText(this, "Pair the other phone first (Bluetooth settings)", Toast.LENGTH_LONG).show()
                } else {
                    launch { it.startJoin(dev.address) }
                }
            }
        }
        btnStop.setOnClickListener {
            startService(Intent(this, IntercomService::class.java).setAction(IntercomService.ACTION_STOP))
        }

        swMute.setOnCheckedChangeListener { _, _ -> applyControls() }
        swVox.setOnCheckedChangeListener { _, _ -> applyControls() }
        sbVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) = applyControls()
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, IntercomService::class.java), conn, Context.BIND_AUTO_CREATE)
        if (hasPermissions()) loadPairedDevices()
    }

    override fun onStop() {
        service?.listener = null
        unbindService(conn)
        service = null
        super.onStop()
    }

    // ---------------------------------------------------------------- actions

    private fun launch(action: (IntercomService) -> Unit) {
        // Foreground service must be started from the visible app.
        startForegroundService(Intent(this, IntercomService::class.java).setAction(IntercomService.ACTION_START))
        val s = service
        if (s != null) action(s) else pending = { service?.let(action) }
    }

    private fun applyControls() {
        service?.apply {
            muted = swMute.isChecked
            vox = swVox.isChecked
            speakerGain = 0.5f + sbVolume.progress * 0.1f // 0.5x .. 3.5x
        }
    }

    private fun showStatus(state: IntercomService.State, text: String) {
        tvStatus.text = text
        val color = when (state) {
            IntercomService.State.CONNECTED -> 0xFF2E7D32.toInt()
            IntercomService.State.IDLE -> 0x33888888
            else -> 0xFFEF6C00.toInt()
        }
        tvStatus.setBackgroundColor(color)
    }

    private fun loadPairedDevices() {
        try {
            val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            devices = adapter?.bondedDevices?.toList().orEmpty()
            val labels = devices.map { "${it.name ?: "Unknown"}  (${it.address})" }
            spDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        } catch (_: SecurityException) {
        }
    }

    // ---------------------------------------------------------------- permissions

    /** Must be granted for the intercom to work. */
    private fun requiredPermissions(): Array<String> {
        val p = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) p += Manifest.permission.BLUETOOTH_CONNECT
        return p.toTypedArray()
    }

    /** Asked together with the required ones; denying notifications does not block the app. */
    private fun neededPermissions(): Array<String> {
        val p = requiredPermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) p += Manifest.permission.POST_NOTIFICATIONS
        return p.toTypedArray()
    }

    private fun hasPermissions() = requiredPermissions().all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private var afterPermission: (() -> Unit)? = null

    private fun withPermissions(then: () -> Unit) {
        if (hasPermissions()) {
            loadPairedDevices()
            then()
        } else {
            afterPermission = then
            requestPermissions(neededPermissions(), 42)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code != 42) return
        if (hasPermissions()) {
            loadPairedDevices()
            afterPermission?.invoke()
        } else {
            Toast.makeText(this, "Microphone and Bluetooth permissions are required", Toast.LENGTH_LONG).show()
        }
        afterPermission = null
    }
}
