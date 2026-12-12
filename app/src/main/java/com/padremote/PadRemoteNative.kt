package com.padremote

import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.*
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject
import java.net.NetworkInterface
import java.util.concurrent.Executors

/*
 Manifest needs:
   <uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30"/>
   <uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30"/>
   <uses-permission android:name="android.permission.BLUETOOTH_CONNECT"/>
   <uses-permission android:name="android.permission.BLUETOOTH_ADVERTISE"/>
   <uses-permission android:name="android.permission.ACCESS_WIFI_STATE"/>
   <uses-permission android:name="android.permission.INTERNET"/>
 minSdk 28 (BluetoothHidDevice needs Android 9+).
*/

/** Makes the phone show up as a Bluetooth gamepad + mouse (report 1 = gamepad, report 2 = mouse). */
@SuppressLint("MissingPermission")
class PadHid(private val ctx: Context, private val onState: (String) -> Unit) {
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private val ex = Executors.newSingleThreadExecutor()
    private var btns = 0
    private var dp = 0                       // bit0 up, bit1 right, bit2 down, bit3 left
    private val ax = ByteArray(4)            // LX LY RX RY
    private val tr = ByteArray(2)            // L2 R2 analog
    private var mb = 0                       // mouse buttons

    private val cb = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(p: BluetoothDevice?, registered: Boolean) {
            onState(if (registered) "ready - pair PadRemote Gamepad from the box Bluetooth menu" else "not registered")
        }
        override fun onConnectionStateChanged(d: BluetoothDevice, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) { host = d; onState("connected") }
            else if (state == BluetoothProfile.STATE_DISCONNECTED) { host = null; onState("disconnected") }
        }
    }

    fun start() {
        val ad = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        ad.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                hid = proxy as BluetoothHidDevice
                hid!!.registerApp(
                    BluetoothHidDeviceAppSdpSettings("PadRemote Gamepad", "Phone gamepad", "PadRemote",
                        BluetoothHidDevice.SUBCLASS1_COMBO, DESC),
                    null, null, ex, cb)
            }
            override fun onServiceDisconnected(p: Int) { hid = null }
        }, BluetoothProfile.HID_DEVICE)
    }

    @Synchronized
    fun handle(json: String) {
        val o = JSONObject(json)
        when (o.getString("t")) {
            "btn" -> { setBtn(o.getString("k"), o.getInt("d") == 1); sendPad() }
            "axis" -> {
                val x = (o.getDouble("x") * 127).toInt().coerceIn(-127, 127).toByte()
                val y = (o.getDouble("y") * 127).toInt().coerceIn(-127, 127).toByte()
                if (o.getString("s") == "L") { ax[0] = x; ax[1] = y } else { ax[2] = x; ax[3] = y }
                sendPad()
            }
            "mouse" -> sendMouse(o.getInt("dx"), o.getInt("dy"), 0)
            "scroll" -> sendMouse(0, 0, o.getInt("dy").coerceIn(-127, 127) / 8)
            "mbtn" -> { val bit = if (o.getString("b") == "L") 1 else 2
                mb = if (o.getInt("d") == 1) mb or bit else mb and bit.inv(); sendMouse(0, 0, 0) }
            "click" -> { val bit = if (o.getString("b") == "L") 1 else 2
                mb = mb or bit; sendMouse(0, 0, 0)
                ex.execute { Thread.sleep(40); synchronized(this) { mb = mb and bit.inv(); sendMouse(0, 0, 0) } } }
        }
    }

    private fun setBtn(k: String, down: Boolean) {
        val bit = when (k) {
            "CROSS" -> 0; "CIRCLE" -> 1; "SQUARE" -> 2; "TRIANGLE" -> 3
            "L1" -> 4; "R1" -> 5; "L2" -> 6; "R2" -> 7
            "CREATE" -> 8; "OPTIONS" -> 9; "L3" -> 10; "R3" -> 11; "PS" -> 12
            else -> -1
        }
        if (bit >= 0) btns = if (down) btns or (1 shl bit) else btns and (1 shl bit).inv()
        val d = when (k) { "UP" -> 1; "RIGHT" -> 2; "DOWN" -> 4; "LEFT" -> 8; else -> 0 }
        if (d != 0) dp = if (down) dp or d else dp and d.inv()
        if (k == "L2") tr[0] = if (down) 0xFF.toByte() else 0
        if (k == "R2") tr[1] = if (down) 0xFF.toByte() else 0
    }

    private fun hat(): Int = when (dp) {
        1 -> 1; 3 -> 2; 2 -> 3; 6 -> 4; 4 -> 5; 12 -> 6; 8 -> 7; 9 -> 8; else -> 0
    }

    private fun sendPad() {
        val h = host ?: return
        val r = byteArrayOf((btns and 0xFF).toByte(), ((btns shr 8) and 0xFF).toByte(), hat().toByte(),
            ax[0], ax[1], ax[2], ax[3], tr[0], tr[1])
        hid?.sendReport(h, 1, r)
    }

    private fun sendMouse(dx: Int, dy: Int, w: Int) {
        val h = host ?: return
        hid?.sendReport(h, 2, byteArrayOf(mb.toByte(), dx.coerceIn(-127, 127).toByte(),
            dy.coerceIn(-127, 127).toByte(), w.coerceIn(-127, 127).toByte()))
    }

    companion object {
        private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        val DESC = b(
            // ---- Gamepad, report id 1 ----
            0x05, 0x01, 0x09, 0x05, 0xA1, 0x01, 0x85, 0x01,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x10, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x10, 0x81, 0x02,
            0x05, 0x01, 0x09, 0x39, 0x15, 0x01, 0x25, 0x08, 0x35, 0x00, 0x46, 0x3B, 0x01, 0x65, 0x14,
            0x75, 0x04, 0x95, 0x01, 0x81, 0x42,
            0x65, 0x00, 0x75, 0x04, 0x95, 0x01, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x32, 0x09, 0x35,
            0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x04, 0x81, 0x02,
            0x09, 0x33, 0x09, 0x34, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x02, 0x81, 0x02,
            0xC0,
            // ---- Mouse, report id 2 ----
            0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, 0x02, 0x09, 0x01, 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x03, 0x81, 0x02,
            0x75, 0x05, 0x95, 0x01, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03, 0x81, 0x06,
            0xC0, 0xC0
        )
    }
}

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var hid: PadHid? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        web = WebView(this).also { setContentView(it) }
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "PadNative")
        web.loadUrl("file:///android_asset/padremote.html")
        if (Build.VERSION.SDK_INT >= 31)
            requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT,
                android.Manifest.permission.BLUETOOTH_ADVERTISE), 1)
    }

    inner class Bridge {
        @JavascriptInterface fun hidStart() = runOnUiThread {
            hid = PadHid(this@MainActivity) { st ->
                web.post { web.evaluateJavascript("window.onHidState&&onHidState('$st')", null) }
            }.also { it.start() }
            startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300))
        }
        @JavascriptInterface fun hidSend(j: String) { try { hid?.handle(j) } catch (_: Exception) {} }
        @JavascriptInterface fun getIp(): String = try {
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }?.hostAddress ?: "—"
        } catch (_: Exception) { "—" }
    }
}
