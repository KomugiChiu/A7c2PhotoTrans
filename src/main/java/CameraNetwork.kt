package tw.komugi.alphawifi

import android.app.Activity
import android.net.*
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import com.jcraft.jsch.*
import kotlinx.coroutines.*
import java.io.*
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class Login(val user: String, var password: String, val fingerprint: String)

internal class CameraKey(private val fingerprint: String) : HostKeyRepository {
    override fun check(host: String, key: ByteArray): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        val actual = Base64.getEncoder().withoutPadding().encodeToString(digest)
        return if (actual == fingerprint.removePrefix("SHA256:").trimEnd('=')) HostKeyRepository.OK
            else HostKeyRepository.CHANGED
    }
    override fun getKnownHostsRepositoryID() = "Sony"
    override fun getHostKey() = emptyArray<HostKey>()
    override fun getHostKey(host: String?, type: String?) = emptyArray<HostKey>()
    override fun add(key: HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
}

private class Prompt(private val login: Login) : UserInfo, UIKeyboardInteractive {
    override fun promptKeyboardInteractive(destination: String, name: String, instruction: String,
                                           prompt: Array<out String>, echo: BooleanArray): Array<String>? =
        if (prompt.size == 1 && echo.singleOrNull() == false) arrayOf(login.password) else null
    override fun getPassword(): String? = null
    override fun getPassphrase(): String? = null
    override fun promptPassword(message: String?) = false
    override fun promptPassphrase(message: String?) = false
    override fun promptYesNo(message: String?) = false
    override fun showMessage(message: String?) = Unit
}

// No local listening port. Both PTP channels and Live View use the same selected network.
internal class CameraNetwork(private val network: Network, private val address: String) : Closeable {
    private var ssh: Session? = null
    private val deadline = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }

    private fun socket(port: Int, idle: Int = 12000): Socket {
        val s = network.socketFactory.createSocket()
        try {
            s.connect(InetSocketAddress(address, port), 6000)
            s.soTimeout = idle
            s.tcpNoDelay = true
            return s
        } catch (e: Exception) {
            s.close()
            throw e
        }
    }

    fun authenticate(login: Login) {
        val s = JSch().getSession(login.user, address, 22)
        ssh = s
        s.setSocketFactory(object : SocketFactory {
            override fun createSocket(host: String, port: Int) = socket(port)
            override fun getInputStream(s: Socket) = s.getInputStream()
            override fun getOutputStream(s: Socket) = s.getOutputStream()
        })
        s.setHostKeyRepository(CameraKey(login.fingerprint))
        s.setConfig("StrictHostKeyChecking", "yes")
        s.setConfig("PreferredAuthentications", "keyboard-interactive")
        s.setConfig("MaxAuthTries", "1")
        s.setConfig("max_input_buffer_size", "1048576")
        s.userInfo = Prompt(login)
        s.setServerAliveInterval(12000)
        try {
            s.connect(10000)
        } catch (_: JSchException) {
            error("SSH 連線失敗，請核對機身指紋、使用者與密碼")
        } finally {
            login.password = ""
        }
    }

    fun open(port: Int, event: Boolean = false): Link {
        val session = ssh
        if (session == null) {
            val s = socket(port)
            return Link(s.getInputStream(), s.getOutputStream(), s::close) { if (event) s.soTimeout = 0 }
        }
        val channel = session.getStreamForwarder("localhost", port)
        try {
            val input = channel.inputStream
            val out = channel.outputStream
            channel.connect(6000)
            var waitingForEvent = false
            val bounded = object : FilterInputStream(input) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (waitingForEvent) return super.read(b, off, len)
                    val alarm = deadline.schedule({ channel.disconnect() }, 12, TimeUnit.SECONDS)
                    try { return super.read(b, off, len) } finally { alarm.cancel(false) }
                }
            }
            return Link(bounded, out, channel::disconnect) { waitingForEvent = event }
        } catch (e: Exception) {
            channel.disconnect()
            throw e
        }
    }

    override fun close() {
        ssh?.disconnect()
        deadline.shutdownNow()
    }
}

internal suspend fun Activity.wireless(
    manualIp: String?, login: Login?, status: (String) -> Unit,
    use: suspend (WifiRemote, CameraNetwork) -> Unit
) {
    suspend fun connect(net: Network, ip: String) = coroutineScope {
        status("正在建立 Sony 遙控連線…")
        val prefs = getSharedPreferences("remote", 0)
        val id = prefs.getString("id", null)?.let(UUID::fromString) ?: UUID.randomUUID().also {
            prefs.edit().putString("id", it.toString()).apply()
        }
        val route = CameraNetwork(net, ip)
        var command: Link? = null
        var events: Link? = null
        var reader: Job? = null
        try {
            val ptp = withContext(Dispatchers.IO) {
                if (login != null) route.authenticate(login)
                val cmd = route.open(15740).also { command = it }
                WifiPtp(cmd) { route.open(15740, event = true).also { events = it } }.apply { open(id) }
            }
            reader = launch(Dispatchers.IO) {
                try { ptp.receiveEvents() }
                catch (e: Exception) { if (isActive) error("相機事件連線中斷") }
            }
            use(WifiRemote(ptp), route)
        } finally {
            reader?.cancel()
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { events?.close() }
                runCatching { command?.close() }
                route.close()
            }
        }
    }

    if (manualIp != null) {
        val cm = getSystemService(ConnectivityManager::class.java)!!
        @Suppress("DEPRECATION")
        val net = cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(TRANSPORT_WIFI) == true }
        connect(checkNotNull(net) { "請先加入相機所在的 Wi-Fi" }, manualIp)
    } else withSonyBle(status) { _, manager ->
        status("正在取得相機 Wi-Fi，請確認加入網路…")
        val credentials = checkNotNull(withTimeout(35000) { manager.readWifiCredentials() }) {
            "無法取得 Wi-Fi，請改用手動連線"
        }
        withCameraWifi(credentials, ::connect)
    }
}
