package tw.komugi.alphawifi

import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.view.*
import android.widget.*
import com.letter.alphapro.core.bluetooth.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class RemoteActivity : ConnectionActivity() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val lane = Mutex()
    private var session: Job? = null
    private var operation: Job? = null
    private var owner: CoroutineScope? = null
    private var shutter: SonyRemoteShutterController? = null
    private var pc: RemoteCamera? = null
    private enum class Mode(val title: String) { BLE("藍牙快門"), WIFI("Wi-Fi 遙控"), USB("USB 遙控") }
    private var mode = Mode.BLE
    private val teal = Color.rgb(34, 211, 197)
    private lateinit var status: TextView
    private lateinit var preview: ImageView
    private lateinit var connect: TextView
    private lateinit var shoot: TextView
    private lateinit var focus: TextView
    private lateinit var auto: CheckBox
    private lateinit var live: CheckBox
    private lateinit var settings: LinearLayout
    private lateinit var modes: List<TextView>
    private val initial = intArrayOf(0, 2, 5, 10)
    private val counts = intArrayOf(1, 3, 5, 10, 30, 60)
    private val gaps = intArrayOf(2, 5, 10, 30, 60)
    private lateinit var timer: Spinner
    private lateinit var count: Spinner
    private lateinit var gap: Spinner
    private val readings = mutableMapOf<Exposure, TextView>()
    private val controls = mutableListOf<View>()

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun label(value: String, size: Int = 16) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        minHeight = dp(48)
    }
    private fun button(title: String, click: () -> Unit) = label(title).apply {
        setOnClickListener { click() }
        paintButton(false)
    }
    private fun TextView.paintButton(active: Boolean) {
        background = GradientDrawable().apply {
            setColor(if (active) teal else Color.rgb(35, 38, 40))
            cornerRadius = dp(14).toFloat()
        }
        setTextColor(if (active) Color.BLACK else Color.WHITE)
    }
    private fun row(vararg items: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        items.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply {
            setMargins(dp(3), dp(4), dp(3), dp(4))
        }) }
    }
    private fun picker(values: IntArray, unit: String) = Spinner(this).apply {
        adapter = ArrayAdapter(this@RemoteActivity, android.R.layout.simple_spinner_dropdown_item,
            values.map { "$it $unit" })
        controls.add(this)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(16))
        }
        val page = ScrollView(this).apply {
            setBackgroundColor(Color.rgb(10,11,13))
            addView(body)
            fitsSystemWindows = true
        }
        body.addView(row(button("‹  返回選片") { finish() }, label("遙控拍攝", 21)))
        modes = Mode.entries.map { entry -> button(entry.title) { select(entry) } }
        body.addView(row(*modes.toTypedArray()))
        connect = button("連線") { when {
                session != null -> session?.cancel()
                mode == Mode.WIFI -> connectionDialog(::start)
                else -> start()
            } }
        body.addView(connect)
        status = label("", 15).apply { setTextColor(teal) }
        body.addView(status)
        preview = ImageView(this).apply { setBackgroundColor(Color.BLACK) }
        settings = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(preview, LinearLayout.LayoutParams(-1, dp(200)))
        }
        live = CheckBox(this).apply { text = "即時取景"; isChecked = true }
        auto = CheckBox(this).apply { text = "拍完下載" }
        controls.add(auto)
        settings.addView(row(live, auto))
        for (property in Exposure.entries) {
            fun adjust(step: Int) = button(if (step < 0) "−" else "＋") {
                runAction {
                    withContext(Dispatchers.IO) { checkNotNull(pc).step(property, step) }
                    val wireless = pc as? WifiRemote
                    if (wireless != null) {
                        updateLabels(wireless)
                        status.text = "${property.title}已調整"
                    } else status.text = "${property.title}微調指令已送出，請在相機確認"
                }
            }.also { controls.add(it) }
            val display = label(property.title, 14)
            readings[property] = display
            settings.addView(row(adjust(-1), display, adjust(1)))
        }
        body.addView(settings)
        body.addView(row(label("倒數"), label("拍攝張數"), label("間隔")))
        timer = picker(initial, "秒")
        count = picker(counts, "張")
        gap = picker(gaps, "秒")
        body.addView(row(timer, count, gap))
        focus = button("半按對焦") { runAction { autofocus() } }
        shoot = button("●  拍照") {
            if (operation != null) operation?.cancel()
            else runAction { capture() }
        }
        body.addView(row(focus, shoot))
        body.addView(label("請保持前景操作，離開畫面即停止排程。\n快門回應不代表照片已寫入記憶卡。", 13))
        setContentView(page)
        select(Mode.BLE)
    }

    private fun select(selected: Mode) {
        if (session != null) return
        mode = selected
        settings.visibility = if (mode != Mode.BLE) View.VISIBLE else View.GONE
        status.text = when (mode) {
            Mode.BLE -> "請開啟相機的藍牙遙控與配對功能"
            Mode.USB -> "實驗功能 · 相機選 PC 遙控，儲存位置選 PC＋相機"
            Mode.WIFI -> "開啟無線遙控拍攝，使用藍牙配對或手動輸入相機 IP"
        }
        update()
    }

    private fun update() {
        val ready = owner?.isActive == true
        val busy = operation != null
        modes.forEachIndexed { i, view ->
            view.paintButton(i == mode.ordinal)
            view.isEnabled = session == null
        }
        connect.text = when {
            ready -> "已連線 · 中斷連線"
            session != null -> "取消連線"
            else -> "連線"
        }
        connect.isEnabled = !busy
        controls.forEach { it.isEnabled = !busy && (it is Spinner || it == auto || ready) }
        focus.isEnabled = ready && !busy
        shoot.isEnabled = ready
        shoot.paintButton(ready)
        shoot.text = if (busy) "停止" else "●  拍照"
        shoot.keepScreenOn = busy
    }

    private fun start(ip: String? = null, login: Login? = null) {
        session = scope.launch(start = CoroutineStart.LAZY) {
            status.text = "正在連線…"
            update()
            try {
                val path = when (mode) {
                    Mode.USB -> Pathway.USB
                    Mode.BLE -> Pathway.SHUTTER
                    Mode.WIFI -> if (ip == null) Pathway.SMART else Pathway.MANUAL
                }
                prepareConnection(path) { status.text = it }
                if (mode == Mode.WIFI) wireless(ip, login, { status.text = it }) { camera, route ->
                    pc = camera
                    withContext(Dispatchers.IO) { camera.refresh() }
                    updateLabels(camera)
                    connected { launch { wifiFrames(camera, route) } }
                } else if (mode == Mode.USB) withPcRemote { camera ->
                    pc = camera
                    connected { launch { showFrames(camera) } }
                } else withSonyBle({ status.text = it }) { _, manager ->
                    shutter = SonyRemoteShutterController(manager)
                    val token = checkNotNull(manager.remoteSessionToken())
                    connected {
                        launch {
                            manager.connectionState.first { manager.remoteSessionToken() !== token }
                            error("藍牙連線已中斷")
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                status.text = "連線逾時，請重新配對"
            } catch (e: CancellationException) {
                status.text = if (isActive) e.message ?: "連線已中斷" else "已中斷連線"
            } catch (e: Exception) {
                status.text = e.message ?: "相機連線失敗"
            } finally {
                login?.password = ""
                session = null
                readings.forEach { (setting, view) -> view.text = setting.title }
                pc = null
                shutter = null
                owner = null
                preview.setImageDrawable(null)
                update()
            }
        }
        session?.start()
    }


    private suspend fun connected(setup: CoroutineScope.() -> Unit): Unit = coroutineScope {
        owner = this
        status.text = "已連線 · 請選擇拍攝方式"
        update()
        setup()
        awaitCancellation()
    }

    private fun updateLabels(camera: WifiRemote) {
        readings.forEach { (setting, view) ->
            view.text = setting.title + "\n" + camera.display(setting)
        }
    }

    private suspend fun wifiFrames(camera: WifiRemote, route: CameraNetwork) {
        while (currentCoroutineContext().isActive) {
            if (!live.isChecked) {
                preview.setImageDrawable(null)
                delay(150)
                continue
            }
            try {
                val uri = liveEndpoint(camera.liveUrl())
                withContext(Dispatchers.IO) {
                    route.open(uri.port).use { link ->
                        val stream = LiveStream(link, uri)
                        while (isActive) {
                            val jpeg = stream.frame()
                            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
                            val showing = withContext(Dispatchers.Main) {
                                if (live.isChecked) preview.setImageBitmap(bitmap)
                                live.isChecked
                            }
                            if (!showing) break
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                live.isChecked = false
                status.text = "沒有取景影像，請確認機身設定後重新勾選"
            }
        }
    }

    private suspend fun showFrames(camera: SonyPc) {
        var missed = 0
        while (currentCoroutineContext().isActive) {
            if (live.isChecked && operation == null) {
                val frame = lane.withLock {
                    withContext(Dispatchers.IO) {
                        try {
                            camera.preview()?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                        } catch (_: CameraRefusal) { null }
                    }
                }
                if (frame != null) {
                    missed = 0
                    preview.setImageBitmap(frame)
                } else if (++missed >= 5) {
                    live.isChecked = false
                    missed = 0
                    status.text = "沒有取景影像，請確認機身設定"
                }
            } else if (!live.isChecked) preview.setImageDrawable(null)
            delay(100)
        }
    }

    private fun runAction(action: suspend () -> Unit) {
        val active = owner?.takeIf { it.isActive } ?: return
        if (operation != null) return
        operation = active.launch(start = CoroutineStart.LAZY) {
            update()
            try {
                lane.withLock { action() }
            } catch (_: CancellationException) {
                status.text = "已停止，已送出的快門無法撤回"
            } catch (e: Exception) {
                status.text = e.message ?: "執行失敗，請確認機身狀態"
            } finally {
                operation = null
                update()
            }
        }
        operation?.start()
    }

    private suspend fun autofocus() {
        status.text = "半按快門中…"
        val controller = shutter
        if (controller != null) {
            check(controller.halfPressAfDown()) { "相機未接受對焦指令" }
            try { delay(1200) } finally {
                withContext(NonCancellable) { check(controller.halfPressAfUp()) { "請檢查快門是否已釋放" } }
            }
        } else withContext(Dispatchers.IO) { checkNotNull(pc).gesture(false) }
        status.text = "半按已釋放"
    }

    private suspend fun capture() {
        val total = counts[count.selectedItemPosition]
        val seconds = gaps[gap.selectedItemPosition]
        for (left in initial[timer.selectedItemPosition] downTo 1) {
            status.text = "倒數 $left 秒"
            delay(1000)
        }
        val controller = shutter
        if (controller != null) {
            check(controller.runIntervalometer(seconds, total, { i, n -> status.text = "已送出快門 $i / $n" })) {
                "快門指令未完成，請確認藍牙遙控設定"
            }
        } else {
            val save = auto.isChecked
            for (i in 1..total) {
                val start = SystemClock.elapsedRealtime()
                status.text = "拍攝 $i / $total"
                withContext(Dispatchers.IO) {
                    val photo = checkNotNull(pc).shoot(save)
                    if (photo != null) importPhoto(photo) {}
                }
                status.text = if (save) "已匯入 $i / $total" else "已送出快門 $i / $total"
                if (i < total) delay(maxOf(100L, start + seconds * 1000L - SystemClock.elapsedRealtime()))
            }
        }
    }

    override fun onStop() {
        operation?.cancel()
        if (!waitingForSystem) session?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
