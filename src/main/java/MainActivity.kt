package tw.komugi.alphawifi

import android.graphics.*
import com.letter.alphapro.core.bluetooth.SonyBleConnectionState
import kotlinx.coroutines.flow.first
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.view.*
import android.widget.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale

class MainActivity : ConnectionActivity() {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var session: Job? = null
    private var galleryScope: CoroutineScope? = null
    private var thumbnails: CoroutineScope? = null
    private var transfer: Job? = null
    private var activeCycle: GalleryCycle? = null
    private var standby: GalleryCycle? = null
    private val cameraLock = Mutex()
    private var wifi = true
    private var photos = emptyList<Photo>()
    private var visible = emptyList<Photo>()
    private var filter: Format? = null
    private val selected = linkedSetOf<Photo>()
    private val saved = mutableSetOf<Photo>()
    private val adapter = GalleryAdapter()
    private val teal = Color.rgb(34, 211, 197)
    private val panel = Color.rgb(31, 33, 36)
    private lateinit var status: TextView
    private lateinit var details: TextView
    private lateinit var summary: TextView
    private lateinit var connect: TextView
    private lateinit var send: TextView
    private lateinit var selectAll: TextView
    private lateinit var progress: ProgressBar
    private lateinit var grid: GridView
    private lateinit var modes: List<TextView>
    private lateinit var filters: List<TextView>
    private val options = listOf(null, Format.JPG, Format.RAW, Format.HEIF)
    private val thumbs = object : android.util.LruCache<Photo, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: Photo, value: Bitmap) = value.byteCount
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun box(color: Int, radius: Int = 12) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun label(value: String, size: Int = 15) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun button(value: String, action: () -> Unit) = label(value).apply {
        gravity = Gravity.CENTER
        minHeight = dp(46)
        setOnClickListener { action() }
    }
    private fun TextView.highlight(on: Boolean) {
        background = box(if (on) teal else panel)
        setTextColor(if (on) Color.BLACK else Color.WHITE)
    }
    private fun row(vararg views: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        views.forEach {
            addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2),dp(3),dp(2),dp(3)) })
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(10,11,13))
            @Suppress("DEPRECATION")
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = if (Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                } else insets.systemWindowInsets
                view.setPadding(dp(12) + bars.left, bars.top + dp(6), dp(12) + bars.right, bars.bottom + dp(6))
                insets
            }
        }
        root.addView(row(label("AlphaWifi", 21).apply {
            minHeight = dp(46)
            compoundDrawablePadding = dp(9)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.aperture, 0, 0, 0)
        }, button("遙控拍攝  ›") {
            if (session != null) status.text = "請先中斷選片連線，再進入遙控拍攝"
            else startActivity(android.content.Intent(this, RemoteActivity::class.java))
        }.apply { setTextColor(teal) }))
        modes = listOf(button("Wi-Fi 選片") { switch(true) }, button("USB 選片") { switch(false) })
        root.addView(row(*modes.toTypedArray()))
        details = label("", 15).apply {
            setOnClickListener {
                if (wifi && session == null) {
                    getSharedPreferences("camera", MODE_PRIVATE).edit().remove("paired").apply()
                    status.text = "下次連線時請重新選擇相機"
                }
            }
        }
        connect = button("連線") { if (session == null) start() else session?.cancel() }
        root.addView(row(details, connect))
        selectAll = button("全選") {
            if (selected.containsAll(visible)) selected.removeAll(visible.toSet()) else selected.addAll(visible)
            refresh()
        }.apply { setTextColor(teal); gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        root.addView(row(label("相機照片", 20), selectAll))
        filters = options.map { option ->
            button(option?.name ?: "全部") { filter = option; refresh(); grid.setSelection(0) }
        }
        root.addView(row(*filters.toTypedArray()))
        grid = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(4)
            verticalSpacing = dp(4)
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, index, _ ->
                if (transfer == null) {
                    val photo = visible[index]
                    if (!selected.add(photo)) selected.remove(photo)
                    refresh()
                }
            }
        }
        root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
        status = label("", 14).apply { minHeight = dp(44); maxLines = 3 }
        root.addView(status)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            progressTintList = android.content.res.ColorStateList.valueOf(teal)
            visibility = View.GONE
        }
        root.addView(progress)
        summary = label("")
        send = button("傳輸原檔") {
            when {
                standby != null -> standby?.browseAgain()
                transfer != null -> transfer?.cancel()
                else -> download()
            }
        }
        root.addView(row(summary, send))
        setContentView(root)
        reset()
    }

    private fun switch(toWifi: Boolean) {
        if (wifi == toWifi) return
        if (transfer != null) {
            status.text = "請先取消或等候傳輸完成"
            return
        }
        wifi = toWifi
        session?.cancel()
        if (session == null) reset()
    }

    private fun reset() {
        standby = null
        photos = emptyList()
        selected.clear()
        saved.clear()
        thumbs.evictAll()
        filter = null
        details.text = if (wifi) "Wi-Fi · 點此換相機" else "USB · 未連線"
        status.text = if (wifi) "首次連線請開啟相機配對，手機會引導開啟 Wi-Fi 與藍牙" else "接上 USB 資料線，相機請選 MTP 模式"
        connect.text = if (wifi) "連接相機" else "連線"
        refresh()
    }

    private fun refresh() {
        modes[0].highlight(wifi)
        modes[1].highlight(!wifi)
        filters.forEachIndexed { i, v -> v.highlight(filter == options[i]) }
        visible = photos.filter { filter == null || filter == it.format }
        selectAll.isEnabled = visible.isNotEmpty() && transfer == null
        selectAll.text = if (visible.isNotEmpty() && selected.containsAll(visible)) "取消全選" else "全選"
        summary.text = String.format(Locale.TAIWAN, "已選 %d 張\n%.1f MB", selected.size, selected.sumOf { it.bytes } / 1e6)
        send.text = when {
            standby != null -> "瀏覽照片"
            transfer != null -> "取消傳輸"
            else -> "傳輸原檔"
        }
        send.isEnabled = standby != null || selected.isNotEmpty() || transfer != null
        send.highlight(send.isEnabled)
        connect.highlight(session == null)
        connect.isEnabled = transfer == null
        adapter.notifyDataSetChanged()
    }

    private fun start() {
        session = scope.launch(start = CoroutineStart.LAZY) {
            var failure: String? = null
            try {
                connect.text = "取消連線"
                status.text = "正在連線並讀取記憶卡…"
                refresh()
                if (wifi) smartSession()
                else usbSession(::showGallery)
            } catch (_: TimeoutCancellationException) {
                failure = "連線逾時，請確認相機模式與手機權限"
            } catch (e: CancellationException) {
                if (isActive) failure = e.message
            } catch (e: Exception) {
                failure = "連線失敗 · " + (e.message ?: e.javaClass.simpleName)
            } finally {
                session = null
                reset()
                failure?.let { status.text = it }
            }
        }
        session?.start()
    }


    private suspend fun smartSession() {
        val report: (String) -> Unit = { status.text = it }
        prepareConnection(Pathway.SMART, report)
        withSonyBle(report) { name, ble ->
            smartGallery(open = { cycle ->
                standby = null
                connect.text = "取消連線"
                details.text = name
                refresh()
                prepareConnection(Pathway.SMART, report)
                if (ble.connectionState.value !is SonyBleConnectionState.Ready) {
                    report("等待藍牙重新連線…")
                    withTimeout(15000) { ble.connectionState.first { it is SonyBleConnectionState.Ready } }
                }
                activeCycle = cycle
                try {
                    wifiSession(name, ble, report, ::showGallery)
                } finally {
                    activeCycle = null
                }
            }, standby = { cycle, count ->
                reset()
                standby = cycle
                connect.text = "中斷連線"
                refresh()
                coroutineScope {
                    val monitor = launch {
                        ble.connectionState.collect { state ->
                            val label = if (state is SonyBleConnectionState.Ready) "藍牙待機" else "藍牙未連線"
                            details.text = "$name\n$label"
                        }
                    }
                    report("已存入 Pictures/AlphaWifi · $count 張，已釋放相機 Wi-Fi")
                    try { cycle.awaitBrowse() } finally { monitor.cancel() }
                }
            })
        }
    }

    private suspend fun showGallery(name: String, items: List<Photo>): Unit = coroutineScope {
        galleryScope = this
        thumbnails = CoroutineScope(coroutineContext + Job(coroutineContext.job))
        try {
            photos = items
            connect.text = "中斷連線"
            details.text = "$name\nSD 卡 · ${items.size} 張"
            status.text = if (items.isEmpty()) "沒有可讀取的照片" else "已連線 · 請勾選要傳輸的照片"
            refresh()
            val cycle = activeCycle
            if (cycle == null) awaitCancellation()
            cycle.awaitPublished()
            status.text = "正在釋放相機 Wi-Fi…"
        } finally {
            thumbnails?.cancel()
            thumbnails = null
            galleryScope = null
        }
    }

    private fun download() {
        val batch = selected.toList()
        if (batch.isEmpty()) return
        val cycle = activeCycle
        transfer = galleryScope?.launch(start = CoroutineStart.LAZY) {
            try {
                refresh()
                progress.visibility = View.VISIBLE
                cameraLock.withLock {
                    for ((index, photo) in batch.withIndex()) {
                        val title = "${index + 1}/${batch.size}  ${photo.name}"
                        status.text = title
                        progress.progress = 100 * index / batch.size
                        withContext(Dispatchers.IO) {
                            importPhoto(photo) { bytes ->
                                val percent = (100.0 * bytes / photo.bytes).toInt()
                                runOnUiThread {
                                    if (transfer?.isActive == true) {
                                        progress.progress = (100 * index + percent) / batch.size
                                        status.text = "$title  $percent%"
                                    }
                                }
                            }
                        }
                        selected.remove(photo)
                        saved.add(photo)
                        progress.progress = 100 * (index + 1) / batch.size
                        refresh()
                    }
                }
                status.text = "已存入 Pictures/AlphaWifi · ${batch.size} 張"
                cycle?.published(batch.size)
            } catch (_: CancellationException) {
                status.text = "已取消，未完成的照片可再傳輸"
            } catch (e: Exception) {
                status.text = "傳輸失敗 · ${e.message}，請重試"
            } finally {
                transfer = null
                progress.visibility = View.GONE
                refresh()
            }
        }
        transfer?.start()
    }

    private inner class Tile : FrameLayout(this@MainActivity) {
        val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val badge = label("", 12).apply { setBackgroundColor(0x99000000.toInt()) }
        val mark = label("", 18).apply { gravity = Gravity.CENTER }
        var job: Job? = null
        init {
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(image, LayoutParams(-1, -1))
            addView(badge, LayoutParams(-2, -2, Gravity.BOTTOM))
            addView(mark, LayoutParams(dp(26), dp(26), Gravity.TOP or Gravity.END))
        }
        override fun onMeasure(widthSpec: Int, heightSpec: Int) = super.onMeasure(widthSpec, widthSpec)
        override fun onDetachedFromWindow() {
            job?.cancel()
            super.onDetachedFromWindow()
        }
    }

    private inner class GalleryAdapter : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val tile = recycled as? Tile ?: Tile()
            val photo = getItem(position)
            val checked = photo in selected
            tile.job?.cancel()
            tile.contentDescription = photo.name + if (checked) " 已選取" else ""
            tile.background = box(if (checked) teal else panel, 6)
            tile.mark.text = if (checked) "✓" else "○"
            tile.mark.highlight(checked)
            val tag = " ${photo.format} " + if (photo in saved) "已存入" else ""
            tile.badge.text = tag
            val fallback = "$tag\n${photo.name}\n${photo.bytes / 1024} KB"
            val cached = thumbs.get(photo)
            tile.image.setImageBitmap(cached)
            if (cached == null) tile.job = thumbnails?.launch {
                try {
                    val bitmap = withContext(Dispatchers.IO) {
                        val bytes = cameraLock.withLock { photo.thumbnail() }
                        bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    }
                    ensureActive()
                    if (bitmap != null) {
                        thumbs.put(photo, bitmap)
                        tile.image.setImageBitmap(bitmap)
                    } else tile.badge.text = fallback
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    ensureActive()
                    tile.badge.text = fallback
                }
            }
            return tile
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
