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
    override fun onDestroy() {
        AppLog.log("app", "帧监听服务停止：" + SoClient.CLOSE_KEEPS_FRAME_ON +
            "（so 已开的帧开关不随 App 关闭而关；游戏重启后需重新启动监听才会自动再开）")
        handler.removeCallbacks(tick); started = false; soLoop = false; super.onDestroy()
    }
    override fun onBind(i: Intent?) = null
    companion object {
        const val ACTION_DECISION = "com.xf8410.uaf.DECISION"
        const val ACTION_SO_STATUS = "com.xf8410.uaf.SO_STATUS"
    }
}

/** 游戏内悬浮窗（旧 uma-juece 深黑半透明紧凑小窗复刻）：
 *  顶部一行回合/剧本标签/▼/×/总属性/体力/干劲，亮绿推荐第一行，
 *  五维彩色小字五列，剧本状态按需小字，底部小字入口点开详情。
 *  无大标题、无版本号、无大按钮、无常驻大页签。
 *  保留拖动、摸角只跳一个十字缩放、折叠、记住位置尺寸、日志。
 *  只看账不执行游戏动作，用户自己点游戏。无悬浮窗权限时不 addView。 */
class OverlayService : Service() {
    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var panelW = 0
    private var panelH = 0
    private var turnTv: TextView? = null
    private var statTv: TextView? = null
    private var recTv: TextView? = null
    private var columnsRow: LinearLayout? = null
    private var sceneTv: TextView? = null
    private var statusTv: TextView? = null
    private var entryRow: LinearLayout? = null
    private var contentTv: TextView? = null
    private var scrollBox: ScrollView? = null
    private var foldBtn: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var soLine = "等待游戏/so…自动查 /uaf/status 开 /uaf-on"
    private var decisionJson: String? = null
    private var frameJson: String? = null
    private var sourceLine = FrameSource.waitingLine()
    private var tab = "当前"
    private var collapsed = false
    private val tabs = listOf("当前", "五选", "运气", "盘面")
    private val axisColors = listOf(
        Color.rgb(68, 136, 255), Color.rgb(255, 68, 68), Color.rgb(255, 136, 0),
        Color.rgb(255, 102, 170), Color.rgb(255, 221, 0))

    private fun bg(color: Int, radius: Float = 6f) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius
    }
    private fun tv(text: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(2), dp(1), dp(2), dp(1))
        }
    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    /** 顶部状态：回合/总属性/体力/干劲/技能点，只读帧 baseGame。 */
    private fun topLine(): Pair<String, String> {
        val b = frameJson?.let {
            runCatching { org.json.JSONObject(it).optJSONObject("baseGame") }.getOrNull()
        } ?: return "等待帧" to ""
        val five = b.optJSONArray("fiveStatus")
        val total = if (five != null && five.length() >= 5)
            (0..4).sumOf { five.optInt(it) } else -1
        val mot = PanelData.MOTIVATION.getOrElse(b.optInt("motivation", 0)) { "暂无" }
        return "T${b.optInt("turn", -1)}" to
            "总${if (total >= 0) total else "-"} 体${b.optInt("vital", -1)}/${b.optInt("maxVital", -1)} $mot Pt${b.optInt("skillPt", -1)}"
    }
    private fun fiveValues(): List<Int> {
        val b = frameJson?.let {
            runCatching { org.json.JSONObject(it).optJSONObject("baseGame") }.getOrNull()
        } ?: return List(5) { -1 }
        val five = b.optJSONArray("fiveStatus") ?: return List(5) { -1 }
        return (0..4).map { five.optInt(it, -1) }
    }
    /** 亮绿推荐行：首选 + 与第二分差；无决策明示等待/失败。 */
    private fun recLine(): String {
        val json = decisionJson ?: return "等待新帧…"
        return runCatching {
            val o = org.json.JSONObject(json)
            when (o.optString("type")) {
                "decision" -> {
                    if (o.optString("decision_kind") == "race")
                        return@runCatching "推荐：比赛回合，手动点比赛"
                    val idx = o.optInt("action_index", -1)
                    val desc = o.optJSONArray("candidate_descriptions")
                    val scores = o.optJSONArray("candidate_scores")
                    val best = desc?.optString(idx) ?: "动作#$idx"
                    var line = "推荐：${DecisionText.actionName(best)}"
                    if (scores != null && idx >= 0 && !scores.isNull(idx)) {
                        var second = Double.NEGATIVE_INFINITY
                        for (i in 0 until scores.length()) {
                            if (i == idx || scores.isNull(i)) continue
                            second = maxOf(second, scores.optDouble(i))
                        }
                        if (second != Double.NEGATIVE_INFINITY)
                            line += "（差第二 ${"%.0f".format(scores.optDouble(idx) - second)}）"
                    }
                    line
                }
                "error" -> "决策失败：${o.optString("message", "")}"
                "info" -> "本帧不决策：${o.optString("reason", o.optString("message", ""))}"
                "final" -> "终局帧已收到，下一局从头算"
                else -> "等待新帧…"
            }
        }.getOrDefault("等待新帧…")
    }

    private fun refresh() {
        val (turn, stat) = topLine()
        turnTv?.text = turn
        statTv?.text = stat
        recTv?.text = recLine()
        recTv?.setTextColor(
            if (recTv?.text?.startsWith("决策失败") == true) Color.rgb(255, 85, 85)
            else Color.rgb(0, 255, 136))
        // 五维彩色小字五列：单字/当前值/增益或等级/人头，可点看详情
        columnsRow?.removeAllViews()
        val values = fiveValues()
        for (col in PanelData.columns(frameJson)) {
            val c = axisColors[col.axis]
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { tab = "详情"; contentTv?.text = col.detail; refresh() }
            }
            cell.addView(tv(PanelData.AXES[col.axis], 9f, c, true)
                .apply { gravity = Gravity.CENTER })
            cell.addView(tv(if (values[col.axis] >= 0) "${values[col.axis]}" else "-",
                9f, c).apply { gravity = Gravity.CENTER })
            cell.addView(tv("${col.color}Lv${if (col.level >= 0) col.level else "-"}", 8f, Color.rgb(200, 200, 200))
                .apply { gravity = Gravity.CENTER })
            cell.addView(tv("人头${if (col.heads >= 0) col.heads else "-"}",
                7f, Color.rgb(150, 150, 150)).apply { gravity = Gravity.CENTER })
            columnsRow?.addView(cell)
        }
        sceneTv?.text = PanelData.board(frameJson, decisionJson).lines().take(2).joinToString("｜")
        val sceneVisible = !sceneTv?.text.isNullOrBlank()
        sceneTv?.visibility = if (sceneVisible) View.VISIBLE else View.GONE
        statusTv?.text = Engine.perfLine() + "｜" + soLine +
            if (sourceLine.isNotEmpty()) "｜$sourceLine" else ""
        // 底部小字入口：点开才展开详情，默认不占屏
        entryRow?.removeAllViews()
        for (name in tabs) {
            val on = name == tab
            entryRow?.addView(tv(name, 8f,
                if (on) Color.rgb(0, 255, 136) else Color.rgb(160, 160, 160), on).apply {
                setPadding(dp(6), dp(2), dp(6), dp(2))
                setOnClickListener { tab = if (tab == name) "当前" else name; refresh() }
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
            "盘面" -> PanelData.board(frameJson, decisionJson)
            "详情" -> contentTv?.text?.toString() ?: ""
            else -> decisionJson?.let { DecisionText.render(it) }
                ?: "等待 UAF 真帧（监听 hachimi/uaf + Download/uma_so/uaf）"
        }
        val showDetail = !collapsed && tab != "当前"
        scrollBox?.visibility = if (showDetail) View.VISIBLE else View.GONE
        val vis = if (collapsed) View.GONE else View.VISIBLE
        columnsRow?.visibility = vis
        if (collapsed) sceneTv?.visibility = View.GONE
        statusTv?.visibility = vis
        entryRow?.visibility = vis
        foldBtn?.text = if (collapsed) "▶" else "▼"
        applySize()
    }

    private fun defaultW(): Int = dp(320)
    private fun defaultH(): Int = dp(300)
    /** 应用记住的尺寸：折叠只留顶部+推荐行，展开恢复上次宽高。 */
    private fun applySize() {
        val p = params ?: return
        if (panelW <= 0) panelW = defaultW()
        if (panelH <= 0) panelH = defaultH()
        val dm = resources.displayMetrics
        panelW = panelW.coerceIn(dp(240), dm.widthPixels)
        panelH = panelH.coerceIn(dp(160), (dm.heightPixels * 0.7).toInt())
        p.width = panelW
        p.height = if (collapsed) WindowManager.LayoutParams.WRAP_CONTENT else panelH
        p.x = p.x.coerceIn(0, (dm.widthPixels - panelW).coerceAtLeast(0))
        p.y = p.y.coerceIn(0, (dm.heightPixels - dp(48)).coerceAtLeast(0))
        root?.let { runCatching { wm?.updateViewLayout(it, p) } }
    }
    private fun saveGeometry() {
        val p = params ?: return
        getSharedPreferences("overlay", MODE_PRIVATE).edit()
            .putInt("x", p.x).putInt("y", p.y)
            .putInt("w", panelW).putInt("h", panelH).apply()
    }
    /** 四角缩放热区：平时全隐藏，摸到某个角该角十字才跳出来，
     *  一次只跳一个，拖动缩放（对边不动），松手消失。 */
    private fun cornerHandle(symbol: String, left: Boolean, top: Boolean): TextView {
        val h = TextView(this).apply {
            text = symbol; textSize = 15f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = bg(Color.argb(175, 46, 125, 50), 10f)
            setPadding(0, 0, 0, 0)
            alpha = 0f
            layoutParams = FrameLayout.LayoutParams(dp(34), dp(34)).apply {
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
                    h.alpha = 1f
                    downX = e.rawX; downY = e.rawY
                    sx = p.x; sy = p.y; sw = panelW; sh = panelH; true }
                MotionEvent.ACTION_MOVE -> {
                    if (collapsed) { collapsed = false
                        getSharedPreferences("overlay", MODE_PRIVATE).edit()
                            .putBoolean("collapsed", false).apply(); refresh() }
                    val dx = (e.rawX - downX).toInt(); val dy = (e.rawY - downY).toInt()
                    var nw = (if (left) sw - dx else sw + dx)
                        .coerceIn(dp(240), dm.widthPixels)
                    var nx = if (left) sx + sw - nw else sx
                    if (nx < 0) { nw += nx; nx = 0 }
                    if (nx + nw > dm.widthPixels) nw = dm.widthPixels - nx
                    var nh = (if (top) sh - dy else sh + dy)
                        .coerceIn(dp(160), (dm.heightPixels * 0.7).toInt())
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
    /** 顶部/推荐行拖动移动并记住位置。 */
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
                        .coerceIn(0, (dm.heightPixels - dp(48)).coerceAtLeast(0))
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
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = bg(Color.argb(230, 0, 0, 0), 8f)
        }
        // 顶部一行：回合 / 剧本标签 / ▼ / × / 总属性·体力·干劲
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
        }
        turnTv = tv("等待帧", 10f, Color.rgb(170, 170, 170))
        topRow.addView(turnTv)
        topRow.addView(tv("UAF", 9f, Color.rgb(255, 140, 0), true))
        foldBtn = tv("▼", 11f, Color.rgb(200, 200, 200)).apply {
            setPadding(dp(6), 0, dp(6), 0)
            setOnClickListener { collapsed = !collapsed
                getSharedPreferences("overlay", MODE_PRIVATE).edit()
                    .putBoolean("collapsed", collapsed).apply(); refresh() }
        }
        topRow.addView(foldBtn)
        topRow.addView(tv("×", 13f, Color.rgb(255, 85, 85)).apply {
            setPadding(dp(6), 0, dp(6), 0)
            setOnClickListener {
                // 只关悬浮窗：帧监听服务继续保活探测帧开关（游戏/so 重启后
                // 自动重开），不关 so 帧开关，帧继续保存。要全停监听去
                // 主界面点「停止监听+悬浮窗」。
                AppLog.log("app", "关闭悬浮窗（监听继续）：" +
                    SoClient.CLOSE_KEEPS_FRAME_ON)
                stopSelf()
            }
        })
        statTv = tv("", 9f, Color.WHITE).apply {
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(statTv)
        panel.addView(topRow)
        recTv = tv("等待新帧…", 12f, Color.rgb(0, 255, 136), true)
        panel.addView(recTv)
        panel.addView(View(this).apply {
            setBackgroundColor(Color.rgb(51, 51, 51))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })
        columnsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        panel.addView(columnsRow)
        sceneTv = tv("", 8f, Color.rgb(210, 180, 90))
        panel.addView(sceneTv)
        statusTv = tv(soLine, 8f, Color.rgb(130, 130, 130))
        panel.addView(statusTv)
        entryRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        panel.addView(entryRow)
        contentTv = tv("", 10f, Color.rgb(220, 220, 220))
        scrollBox = ScrollView(this).apply {
            addView(contentTv)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        panel.addView(scrollBox)
        attachDrag(topRow); attachDrag(recTv!!)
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
        // 旧大白卡尺寸迁移：首次进旧 UI 复刻版重置为紧凑小窗
        if (prefs.getInt("uiVer", 0) < 2) {
            prefs.edit().putInt("uiVer", 2).remove("w").remove("h").apply()
        }
        panelW = prefs.getInt("w", 0); panelH = prefs.getInt("h", 0)
        if (panelW <= 0) panelW = defaultW()
        if (panelH <= 0) panelH = defaultH()
        val p = WindowManager.LayoutParams(panelW,
            if (collapsed) WindowManager.LayoutParams.WRAP_CONTENT else panelH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.TOP or Gravity.START
        p.x = prefs.getInt("x", dp(20))
        p.y = prefs.getInt("y", dp(100))
        params = p
        wm?.addView(frame, p)
        registerReceiver(rx, IntentFilter().apply {
            addAction(FrameWatchService.ACTION_DECISION)
            addAction(FrameWatchService.ACTION_SO_STATUS)
        }, RECEIVER_NOT_EXPORTED)
        refresh()
    }
    override fun onDestroy() {
        AppLog.log("app", "悬浮窗服务销毁：" + SoClient.CLOSE_KEEPS_FRAME_ON)
        runCatching { unregisterReceiver(rx) }
        root?.let { runCatching { wm?.removeView(it) } }
        super.onDestroy()
    }
    override fun onBind(i: Intent?) = null
}
