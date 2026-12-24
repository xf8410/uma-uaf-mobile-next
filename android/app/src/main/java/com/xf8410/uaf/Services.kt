package com.xf8410.uaf
import android.app.*
import android.content.*
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.*
import android.provider.Settings
import android.view.*
import android.graphics.drawable.GradientDrawable
import android.widget.*
/** 前台服务保活 + 双目录轮询（500ms）：hachimi/uaf 优先 +
 *  Download/uma_so/uaf（见 FrameStore 优先/去重口径）；
 *  新帧 -> 真引擎 -> 广播决策+来源。计算在后台线程，UI 永不阻塞；
 *  忙时不取帧（帧不被消费），算完下一轮直接取最新帧不叠旧帧。
 *  OPPO 省电须用户手动放行自启动与电池优化。 */
class FrameWatchService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var busy = false
    @Volatile private var soLoop = false
    private var started = false
    private var lastSoLine = ""
    /** 自动开 UAF 帧：未 active 每 3s 探测（先查 /uaf/status 或 /status，
     *  通且未 active 才调 /uaf-on 防重复），active 后每 15s 只查 status
     *  更新 written；状态行广播主界面+悬浮窗。so 3.32.9 待真机冒烟。 */
    private fun startSoLoop() {
        if (soLoop) return; soLoop = true
        Thread {
            while (soLoop) {
                val probe = SoClient.probeOnce()
                val line = SoClient.statusLine(probe)
                if (line != lastSoLine) { lastSoLine = line; AppLog.log("so", line) }
                sendBroadcast(Intent(ACTION_SO_STATUS)
                    .putExtra("line", line))
                try { Thread.sleep(if (probe is SoClient.Probe.Active) 15000 else 3000) }
                catch (e: InterruptedException) { break }
            }
        }.start()
    }
    private val tick = object : Runnable {
        override fun run() {
            if (!busy) FrameStore.latest()?.let { frame ->
                busy = true
                Thread {
                    try {
                        Engine.ensure(this@FrameWatchService)
                        val t0 = System.currentTimeMillis()
                        val out = NativeBridge.handleFrame(frame.json)
                        Engine.lastElapsedMs = System.currentTimeMillis() - t0
                        AppLog.log("frame", "file=${frame.fileName} 来源=${frame.sourceLabel}" +
                            " 档位=${Engine.searchN} 核=${Engine.actualThreads()}" +
                            " 耗时=${Engine.lastElapsedMs}ms " + DecisionSummary.summarize(out))
                        sendBroadcast(Intent(ACTION_DECISION)
                            .putExtra("json", out)
                            .putExtra("frame", frame.json)
                            .putExtra("elapsed_ms", Engine.lastElapsedMs)
                            .putExtra("source", frame.sourceLabel)
                            .putExtra("file", frame.fileName)
                            .putExtra("path", frame.path))
                    } catch (e: Exception) {
                        AppLog.error("frame", "帧处理异常 file=${frame.fileName}", e)
                    } finally { busy = false }
                }.start()
            }
            handler.postDelayed(this, 500)
        }
    }
    override fun onCreate() { super.onCreate()
        AppLog.init(this)
        AppLog.log("app", AppLog.version() + " 监听服务启动 档位=${Engine.searchN}" +
            " 核=${Engine.actualThreads()} 日志=Download/uma_so/uaf/logs/")
        val ch = NotificationChannel("watch", "帧监听", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        startForeground(1, Notification.Builder(this, "watch")
            .setContentTitle("UAF 监听中")
            .setContentText("hachimi/uaf（优先）+ Download/uma_so/uaf")
            .setSmallIcon(android.R.drawable.ic_dialog_info).build())
        Thread { val s = Engine.ensure(this); AppLog.log("engine", s) }.start()
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!started) { started = true; handler.post(tick) }
        startSoLoop()
        return START_STICKY
    }
    override fun onDestroy() { handler.removeCallbacks(tick); started = false; soLoop = false; super.onDestroy() }
    override fun onBind(i: Intent?) = null
    companion object {
        const val ACTION_DECISION = "com.xf8410.uaf.DECISION"
        const val ACTION_SO_STATUS = "com.xf8410.uaf.SO_STATUS"
    }
}
/** 游戏内悬浮面板（普通小黑板式，非大字）：顶部回合/体力/干劲/
 *  技能点+五维，状态行（档位/核数/耗时+so 状态），五列训练
 *  （颜色+等级+人头）可点看详情，页签 当前/五选/运气/UAF盘面
 *  可点切换，可折叠。只看账不执行游戏动作，用户自己点游戏。
 *  无悬浮窗权限时不 addView。 */
class OverlayService : Service() {
    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var panelW = 0
    private var panelH = 0
    private var headerTv: TextView? = null
    private var statusTv: TextView? = null
    private var columnsRow: LinearLayout? = null
    private var contentTv: TextView? = null
    private var tabRow: LinearLayout? = null
    private var scrollBox: ScrollView? = null
    private var miniTv: TextView? = null
    private var foldBtn: Button? = null
    private var params: WindowManager.LayoutParams? = null
    private var soLine = "等待游戏/so…自动查 /uaf/status 开 /uaf-on（so 3.32.9 待真机冒烟，别用主号）"
    private var decisionJson: String? = null
    private var frameJson: String? = null
        private var sourceLine = FrameSource.waitingLine()
    private var tab = "当前"
    private var collapsed = false
    private val tabs = listOf("当前", "五选", "运气", "UAF盘面")

    private fun bg(color: Int, radius: Float = 24f) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius
    }
    private fun tv(text: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(16, 8, 16, 8)
        }

    private fun refresh() {
        headerTv?.text = PanelData.header(frameJson)
                statusTv?.text = Engine.perfLine() + "\n" + soLine + "\n" + sourceLine
        // 五列训练按钮：颜色+等级+人头，点开详情（只看账）
        columnsRow?.removeAllViews()
        for (col in PanelData.columns(frameJson)) {
            val label = "${PanelData.AXES[col.axis]}${col.color}\nLv${if (col.level >= 0) col.level else "-"}\n人头${if (col.heads >= 0) col.heads else "-"}"
            columnsRow?.addView(Button(this).apply {
                text = label; textSize = 13f
                setTextColor(Color.rgb(27, 94, 32))
                background = bg(Color.rgb(232, 245, 233), 16f)
                layoutParams = LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { tab = "当前"; contentTv?.text = col.detail; markTabs() }
            })
        }
        contentTv?.text = when (tab) {
            "五选" -> decisionJson?.let {
                runCatching { DecisionText.topFive(org.json.JSONObject(it)) }
                    .getOrDefault("五个选择暂无")
            } ?: "等待 UAF 帧…"
            "运气" -> decisionJson?.let {
                runCatching {
                    val o = org.json.JSONObject(it)
                    DecisionText.luckLines(o.optJSONObject("scenario_extra")).trim()
                }.getOrDefault("运气分暂无")
            } ?: "等待 UAF 帧…"
            "UAF盘面" -> PanelData.board(frameJson, decisionJson)
            else -> decisionJson?.let { DecisionText.render(it) }
                ?: "等待 UAF 真帧\n监听 hachimi/uaf（优先）+ Download/uma_so/uaf\nso 3.32.9 待真机冒烟；可回主界面用样本帧试算（单独标注非真机帧）"
        }
        miniTv?.text = decisionJson?.let { runCatching {
            val o = org.json.JSONObject(it)
            val d = o.optJSONArray("candidate_descriptions")
            val i = o.optInt("action_index", -1)
            if (d != null && i >= 0) "首选：" + DecisionText.actionName(d.optString(i))
            else "等待新帧…"
        }.getOrDefault("等待新帧…") } ?: "等待新帧…"
        val vis = if (collapsed) View.GONE else View.VISIBLE
        headerTv?.visibility = vis; statusTv?.visibility = vis
        columnsRow?.visibility = vis; scrollBox?.visibility = vis; tabRow?.visibility = vis
        miniTv?.visibility = if (collapsed) View.VISIBLE else View.GONE
        foldBtn?.text = if (collapsed) "展开" else "折叠"
        applySize()
    }
    private fun markTabs() {
        val row = tabRow ?: return
        for (i in 0 until row.childCount) {
            val b = row.getChildAt(i) as? Button ?: continue
            val on = b.text.toString() == tab
            b.setTextColor(if (on) Color.WHITE else Color.rgb(27, 94, 32))
            b.background = bg(if (on) Color.rgb(46, 125, 50) else Color.rgb(232, 245, 233), 16f)
        }
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()
    private fun defaultW(): Int = (resources.displayMetrics.widthPixels * 0.82).toInt()
    private fun defaultH(): Int = (resources.displayMetrics.heightPixels * 0.52).toInt()
    /** 应用记住的尺寸：折叠只留标题+小条（高度自适应），展开恢复上次宽高。 */
    private fun applySize() {
        val p = params ?: return
        if (panelW <= 0) panelW = defaultW()
        if (panelH <= 0) panelH = defaultH()
        val dm = resources.displayMetrics
        panelW = panelW.coerceIn(dp(220), dm.widthPixels)
        panelH = panelH.coerceIn(dp(180), dm.heightPixels)
        p.width = panelW
        p.height = if (collapsed) WindowManager.LayoutParams.WRAP_CONTENT else panelH
        p.x = p.x.coerceIn(0, (dm.widthPixels - panelW).coerceAtLeast(0))
        p.y = p.y.coerceIn(0, (dm.heightPixels - dp(60)).coerceAtLeast(0))
        root?.let { runCatching { wm?.updateViewLayout(it, p) } }
    }
    private fun saveGeometry() {
        val p = params ?: return
        getSharedPreferences("overlay", MODE_PRIVATE).edit()
            .putInt("x", p.x).putInt("y", p.y)
            .putInt("w", panelW).putInt("h", panelH).apply()
    }
    /** 四角缩放热区：平时全隐藏（透明但可触），手指摸到某个角
     *  该角十字手柄才跳出来，一次只跳一个，拖动缩放（对边不动，
     *  左/上角同时改位置），松手消失。尺寸与位置记住；
     *  折叠时拖角自动展开看尺寸。 */
    private fun cornerHandle(symbol: String, left: Boolean, top: Boolean): TextView {
        val h = TextView(this).apply {
            text = symbol; textSize = 17f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = bg(Color.argb(175, 46, 125, 50), 14f)
            setPadding(0, 0, 0, 0)
            alpha = 0f // 平时隐藏，摸到该角才跳出来
            layoutParams = FrameLayout.LayoutParams(dp(38), dp(38)).apply {
                gravity = (if (top) Gravity.TOP else Gravity.BOTTOM) or
                    (if (left) Gravity.START else Gravity.END)
            }
        }
        var downX = 0f; var downY = 0f
        var sx = 0; var sy = 0; var sw = 0; var sh = 0
        h.setOnTouchListener { _, e ->
            val p = params ?: return@setOnTouchListener false
            val dm = resources.displayMetrics
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    h.alpha = 1f // 只跳被摸到的这一个
                    downX = e.rawX; downY = e.rawY
                    sx = p.x; sy = p.y; sw = panelW; sh = panelH; true }
                MotionEvent.ACTION_MOVE -> {
                    if (collapsed) { collapsed = false
                        getSharedPreferences("overlay", MODE_PRIVATE).edit()
                            .putBoolean("collapsed", false).apply(); refresh() }
                    val dx = (e.rawX - downX).toInt(); val dy = (e.rawY - downY).toInt()
                    var nw = (if (left) sw - dx else sw + dx).coerceIn(dp(220), dm.widthPixels)
                    var nx = if (left) sx + sw - nw else sx
                    if (nx < 0) { nw += nx; nx = 0 }
                    if (nx + nw > dm.widthPixels) nw = dm.widthPixels - nx
                    var nh = (if (top) sh - dy else sh + dy).coerceIn(dp(180), dm.heightPixels)
                    var ny = if (top) sy + sh - nh else sy
                    if (ny < 0) { nh += ny; ny = 0 }
                    if (ny + nh > dm.heightPixels) nh = dm.heightPixels - ny
                    panelW = nw; panelH = nh; p.x = nx; p.y = ny
                    p.width = nw; p.height = nh
                    root?.let { runCatching { wm?.updateViewLayout(it, p) } }; true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    h.alpha = 0f; saveGeometry(); true }
                else -> false
            }
        }
        return h
    }
    /** 标题栏拖动：移动悬浮窗并记住位置（折叠小条同样可拖）。 */
    private fun attachDrag(handle: View) {
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        handle.setOnTouchListener { _, e ->
            val p = params ?: return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = p.x; startY = p.y; true }
                MotionEvent.ACTION_MOVE -> {
                    val dm = resources.displayMetrics
                    p.x = (startX + (e.rawX - downX)).toInt()
                        .coerceIn(0, (dm.widthPixels - p.width).coerceAtLeast(0))
                    p.y = (startY + (e.rawY - downY)).toInt()
                        .coerceIn(0, (dm.heightPixels - dp(60)).coerceAtLeast(0))
                    root?.let { runCatching { wm?.updateViewLayout(it, p) } }; true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    saveGeometry(); true }
                else -> false
            }
        }
    }
    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == FrameWatchService.ACTION_SO_STATUS) {
                soLine = i.getStringExtra("line") ?: soLine; refresh(); return
            }
            decisionJson = i.getStringExtra("json")
            frameJson = i.getStringExtra("frame") ?: frameJson
                        val path = i.getStringExtra("path") ?: ""
            sourceLine = if (path.isNotEmpty()) FrameSource.realLine(path)
                else FrameSource.waitingLine()
            refresh()
        }
    }
    override fun onCreate() { super.onCreate()
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
        wm = getSystemService(WindowManager::class.java)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = bg(Color.argb(218, 255, 255, 255), 28f)
        }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL
            setPadding(dp(30), 0, dp(30), 0) }
        val titleTv = tv("UAF AI v0.3.2", 15f, Color.rgb(27, 94, 32), true).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleRow.addView(titleTv)
        foldBtn = Button(this).apply {
            text = "折叠"; textSize = 13f; minWidth = 0; minimumWidth = 0
            setPadding(dp(6), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(dp(58),
                LinearLayout.LayoutParams.WRAP_CONTENT)
            setOnClickListener { collapsed = !collapsed
                getSharedPreferences("overlay", MODE_PRIVATE).edit()
                    .putBoolean("collapsed", collapsed).apply(); refresh() }
        }
        titleRow.addView(foldBtn)
        titleRow.addView(Button(this).apply {
            text = "✕关闭"; textSize = 13f; minWidth = 0; minimumWidth = 0
            setPadding(dp(6), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(dp(64),
                LinearLayout.LayoutParams.WRAP_CONTENT)
            setTextColor(Color.rgb(183, 28, 28))
            setOnClickListener {
                stopService(Intent(this@OverlayService, FrameWatchService::class.java))
                stopSelf()
            }
        })
        attachDrag(titleTv)
        panel.addView(titleRow)
        miniTv = tv("等待新帧…", 15f, Color.rgb(27, 94, 32), true)
        panel.addView(miniTv)
        headerTv = tv("等待 UAF 帧…", 15f, Color.rgb(33, 33, 33), true)
        panel.addView(headerTv)
        statusTv = tv(soLine, 13f, Color.rgb(97, 97, 97))
        panel.addView(statusTv)
        columnsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        panel.addView(columnsRow)
        tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (name in tabs) tabRow?.addView(Button(this).apply {
            text = name; textSize = 14f
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { tab = name; refresh(); markTabs() }
        })
        panel.addView(tabRow)
        contentTv = tv("等待 UAF 帧…", 15f, Color.rgb(33, 33, 33))
        scrollBox = ScrollView(this).apply {
            addView(contentTv)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        panel.addView(scrollBox)
        val frame = FrameLayout(this)
        frame.addView(panel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT))
        frame.addView(cornerHandle("↖", left = true, top = true))
        frame.addView(cornerHandle("↗", left = false, top = true))
        frame.addView(cornerHandle("↙", left = true, top = false))
        frame.addView(cornerHandle("↘", left = false, top = false))
        root = frame
        val prefs = getSharedPreferences("overlay", MODE_PRIVATE)
        collapsed = prefs.getBoolean("collapsed", false)
        panelW = prefs.getInt("w", 0); panelH = prefs.getInt("h", 0)
        if (panelW <= 0) panelW = defaultW()
        if (panelH <= 0) panelH = defaultH()
        val p = WindowManager.LayoutParams(panelW,
            if (collapsed) WindowManager.LayoutParams.WRAP_CONTENT else panelH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.TOP or Gravity.START
        p.x = prefs.getInt("x", (resources.displayMetrics.widthPixels * 0.11).toInt())
        p.y = prefs.getInt("y", (resources.displayMetrics.heightPixels * 0.08).toInt())
        params = p
        wm?.addView(frame, p)
        registerReceiver(rx, IntentFilter().apply {
            addAction(FrameWatchService.ACTION_DECISION)
            addAction(FrameWatchService.ACTION_SO_STATUS)
        }, RECEIVER_NOT_EXPORTED)
        refresh(); markTabs()
    }
    override fun onDestroy() {
        runCatching { unregisterReceiver(rx) }
        root?.let { runCatching { wm?.removeView(it) } }
        super.onDestroy()
    }
    override fun onBind(i: Intent?) = null
}
