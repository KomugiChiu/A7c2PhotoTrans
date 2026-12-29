package tw.komugi.alphawifi

import android.Manifest.permission.*
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay

internal enum class Pathway(val wifi: Boolean, val ble: Boolean) {
    SMART(true, true), MANUAL(true, false), SHUTTER(false, true), USB(false, false);

    fun location(api: Int) = ble && (api < 31 || wifi && api < 33)

    fun permissions(api: Int) = buildList {
        if (ble && api >= 31) {
            add(BLUETOOTH_SCAN)
            add(BLUETOOTH_CONNECT)
        }
        if (this@Pathway == SMART && api >= 33) add(NEARBY_WIFI_DEVICES)
        if (location(api)) {
            add(ACCESS_COARSE_LOCATION)
            add(ACCESS_FINE_LOCATION)
        }
    }

    fun requirements(api: Int) = buildList {
        if (wifi) add(Requirement.WIFI)
        if (permissions(api).isNotEmpty()) add(Requirement.PERMISSION)
        if (ble) add(Requirement.BLUETOOTH)
        if (location(api)) add(Requirement.LOCATION)
    }
}

internal enum class Requirement(val prompt: String, val failure: String) {
    WIFI("請開啟手機 Wi-Fi", "手機 Wi-Fi 尚未開啟，請開啟後重試"),
    PERMISSION("請允許連線所需權限", "需要附近裝置或精確位置權限，請確認 App 權限"),
    BLUETOOTH("請開啟手機藍牙", "手機藍牙尚未開啟，請開啟後重試"),
    LOCATION("請開啟手機定位服務以搜尋裝置", "定位服務尚未開啟，無法搜尋裝置")
}

// Only ask once per step. Returning from a settings panel does not imply success.
internal suspend fun Pathway.prepare(
    api: Int, ready: (Requirement) -> Boolean, request: suspend (Requirement) -> Unit
) {
    val steps = requirements(api)
    for (step in steps) {
        if (!ready(step)) {
            request(step)
            check(ready(step)) { step.failure }
        }
    }
    steps.forEach { check(ready(it)) { it.failure } }
}

abstract class ConnectionActivity : Activity() {
    private var pending: CompletableDeferred<Unit>? = null
    protected val waitingForSystem get() = pending != null
    private val requestCode = 347

    internal suspend fun prepareConnection(path: Pathway, status: (String) -> Unit) {
        val api = Build.VERSION.SDK_INT
        val permissions = path.permissions(api)
        fun ready(step: Requirement): Boolean = when (step) {
            Requirement.WIFI -> checkNotNull(applicationContext.getSystemService(WifiManager::class.java)) {
                "手機不支援 Wi-Fi"
            }.isWifiEnabled
            Requirement.PERMISSION -> permissions.all { checkSelfPermission(it) == PERMISSION_GRANTED }
            Requirement.BLUETOOTH -> checkNotNull(getSystemService(BluetoothManager::class.java)?.adapter) {
                "手機不支援藍牙"
            }.isEnabled
            Requirement.LOCATION -> getSystemService(LocationManager::class.java)?.isLocationEnabled == true
        }
        path.prepare(api, ::ready) { step ->
            status(step.prompt)
            val result = CompletableDeferred<Unit>()
            check(pending == null)
            pending = result
            try {
                fun open(action: String, fallback: String) {
                    try {
                        startActivityForResult(Intent(action), requestCode)
                    } catch (_: ActivityNotFoundException) {
                        startActivityForResult(Intent(fallback), requestCode)
                    }
                }
                when (step) {
                    Requirement.WIFI -> open(Settings.Panel.ACTION_WIFI, Settings.ACTION_WIFI_SETTINGS)
                    Requirement.PERMISSION -> requestPermissions(permissions.toTypedArray(), requestCode)
                    Requirement.BLUETOOTH -> open(BluetoothAdapter.ACTION_REQUEST_ENABLE, Settings.ACTION_BLUETOOTH_SETTINGS)
                    Requirement.LOCATION -> open(Settings.ACTION_LOCATION_SOURCE_SETTINGS, Settings.ACTION_SETTINGS)
                }
                result.await()
                // A radio may still be turning on when Android closes the panel.
                if (step == Requirement.WIFI || step == Requirement.BLUETOOTH) {
                    for (i in 1..15) {
                        if (ready(step)) break
                        delay(150)
                    }
                }
            } finally {
                pending = null
            }
        }
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == requestCode) pending?.complete(Unit)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == requestCode) pending?.complete(Unit)
    }
}
