package tw.komugi.alphawifi

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.net.wifi.WifiManager
import android.content.*
import android.hardware.usb.*
import android.mtp.MtpConstants
import android.mtp.MtpDevice
import android.net.*
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.ParcelFileDescriptor
import com.letter.alphapro.core.bluetooth.*
import com.letter.alphapro.core.ptp.PtpIpClient
import com.letter.alphapro.core.ptp.PtpPhotoDownloader
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.net.Inet4Address
import kotlin.coroutines.resume

typealias Gallery = suspend (String, List<Photo>) -> Unit

@Suppress("DEPRECATION")
private fun Context.listen(receiver: BroadcastReceiver, action: String) {
    val filter = IntentFilter(action)
    if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
    else registerReceiver(receiver, filter)
}

suspend fun Activity.withSonyUsb(use: suspend (UsbDevice, UsbDeviceConnection) -> Unit) = coroutineScope {
    val manager = checkNotNull(getSystemService(UsbManager::class.java))
    val device = manager.deviceList.values.firstOrNull { it.vendorId == 0x054c }
        ?: error("找不到 Sony 相機，請確認 USB 資料線及相機連線模式")
    val permission = CompletableDeferred<Unit>()
    val action = "$packageName.USB_PERMISSION"
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == action) permission.complete(Unit)
            if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED &&
                device.deviceName !in manager.deviceList.keys) {
                this@coroutineScope.cancel("USB 已拔除")
            }
        }
    }
    listen(receiver, action)
    try {
        listen(receiver, UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (!manager.hasPermission(device)) {
            val reply = PendingIntent.getBroadcast(this@withSonyUsb, device.deviceId,
                Intent(action).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
            manager.requestPermission(device, reply)
            withTimeout(60000) { permission.await() }
            check(manager.hasPermission(device)) { "未授權 USB，請重新連線" }
        }
        val connection = checkNotNull(manager.openDevice(device)) { "無法開啟 USB" }
        try {
            use(device, connection)
        } finally {
            connection.close()
        }
    } finally {
        unregisterReceiver(receiver)
    }
}

suspend fun Activity.usbSession(gallery: Gallery) = withSonyUsb { device, connection ->
    val mtp = MtpDevice(device)
    try {
        val photos = withContext(Dispatchers.IO) {
            check(mtp.open(connection)) { "請切換至 MTP 模式並關閉其他相機 App" }
            mtp.listPhotos()
        }
        gallery(device.productName ?: "Sony", photos)
    } finally {
        withContext(NonCancellable + Dispatchers.IO) { mtp.close() }
    }
}

private suspend fun MtpDevice.listPhotos(): List<Photo> {
    val photos = mutableListOf<Photo>()
    val seen = mutableSetOf<Int>()
    for (store in checkNotNull(storageIds) { "無法讀取記憶卡" }) {
        val folders = ArrayDeque<Int>()
        folders.add(-1)
        while (folders.isNotEmpty()) {
            val handles = checkNotNull(getObjectHandles(store, 0, folders.removeFirst())) {
                "無法讀取 MTP 目錄"
            }
            for (handle in handles) {
                currentCoroutineContext().ensureActive()
                if (!seen.add(handle)) continue
                val info = getObjectInfo(handle) ?: continue
                if (info.format == MtpConstants.FORMAT_ASSOCIATION) {
                    folders.add(handle)
                    continue
                }
                val name = info.name ?: continue
                val format = Format.of(name) ?: continue
                photos.add(Photo(name, info.compressedSizeLong, format, { getThumbnail(handle) }) { file, _ ->
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY).use { fd ->
                        check(importFile(handle, fd)) { "USB 讀取失敗" }
                    }
                })
            }
        }
    }
    return photos.asReversed()
}

private suspend fun Activity.chooseCamera(cameras: List<DiscoveredCamera>) =
    suspendCancellableCoroutine { result ->
        val dialog = AlertDialog.Builder(this).setTitle("選擇 Sony 相機")
            .setItems(cameras.map { it.name + " · " + it.address.takeLast(5) }.toTypedArray()) { _, i ->
                result.resume(cameras[i])
            }.setOnCancelListener { result.cancel() }.show()
        result.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
    }

suspend fun Activity.withSonyBle(
    status: (String) -> Unit, use: suspend (String, SonyBleGattManager) -> Unit
) = coroutineScope {
    status("搜尋 Sony 相機，請開啟藍牙配對…")
    val cameras = withTimeout(20000) {
        SonyBleScanner(this@withSonyBle).startScan(true).first { it.isNotEmpty() }
    }
    val prefs = getSharedPreferences("camera", Context.MODE_PRIVATE)
    val remembered = prefs.getString("paired", null)
    val camera = cameras.singleOrNull {
        it.address == remembered && it.device.bondState == BluetoothDevice.BOND_BONDED
    } ?: chooseCamera(cameras)
    val bleScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    val ble = SonyBleGattManager(this@withSonyBle, bleScope)
    try {
        status("請在相機和手機確認配對…")
        ble.connect(camera.address)
        val state = withTimeout(60000) {
            ble.connectionState.first { it is SonyBleConnectionState.Ready || it is SonyBleConnectionState.Error }
        }
        if (state is SonyBleConnectionState.Error) error(state.message)
        prefs.edit().putString("paired", camera.address).apply()
        use(camera.name, ble)
    } finally {
        ble.disconnect()
        bleScope.cancel()
    }
}

internal fun Context.requireWifi() {
    check(applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled == true) {
        "手機 Wi-Fi 已關閉，請開啟後重試"
    }
}

internal suspend fun Activity.wifiSession(
    name: String, ble: SonyBleGattManager, status: (String) -> Unit, gallery: Gallery
) {
    requireWifi()
    status("等待相機 Wi-Fi，請接受系統連線要求…")
    val credentials = checkNotNull(withTimeout(35000) { ble.readWifiCredentials() }) {
        "無法啟動相機 Wi-Fi，請確認配對及手機連線設定"
    }
    withCameraWifi(credentials) { net, host ->
        status("讀取記憶卡…")
        val client = PtpIpClient()
        try {
            client.connect(host, network = net)
            val epoch = client.captureSessionEpoch()
            val photos = client.loadMediaList().mapNotNull { item ->
                val format = Format.of(item.filename) ?: return@mapNotNull null
                Photo(item.filename, item.fileSize, format, { client.getThumbnail(item, epoch) }) { file, progress ->
                    file.outputStream().use { out ->
                        PtpPhotoDownloader.downloadStream(client, item, out, epoch) { progress(it) }
                    }
                }
            }
            gallery(name, photos)
        } finally {
            client.disconnect()
        }
    }
}

internal suspend fun Context.withCameraWifi(
    credentials: SonyWifiCredentials, use: suspend (Network, String) -> Unit
) = coroutineScope {
    requireWifi()
    val cm = getSystemService(ConnectivityManager::class.java)!!
    val spec = WifiNetworkSpecifier.Builder().setSsid(credentials.ssid)
        .setWpa2Passphrase(credentials.password).build()
    val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
    val ready = CompletableDeferred<Network>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { ready.complete(network) }
        override fun onUnavailable() {
            val enabled = applicationContext.getSystemService(WifiManager::class.java)?.isWifiEnabled
            ready.completeExceptionally(IllegalStateException(
                if (enabled == false) "手機 Wi-Fi 已關閉" else "未加入相機 Wi-Fi，請確認系統連線要求"
            ))
        }
        override fun onLost(network: Network) { this@coroutineScope.cancel("Wi-Fi 已中斷") }
    }
    cm.requestNetwork(request, callback, 60000)
    try {
        val net = ready.await()
        val gateway = cm.getLinkProperties(net)?.routes?.firstOrNull {
            it.isDefaultRoute && it.gateway is Inet4Address
        }?.gateway?.hostAddress ?: "192.168.122.1"
        use(net, gateway)
    } finally {
        cm.unregisterNetworkCallback(callback)
    }
}
