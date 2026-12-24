package com.xf8410.uaf
import android.app.Activity
import android.content.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.*
/** 主界面 v0.3.8：真引擎 + 档位 + 自动拉起游戏 + 双目录监听 +
 *  样本帧试算。点「启动游戏」只拉起日服 App 本体并自动开 UAF 帧
 *  开关+监听，不自动进剧本、不点训练、不执行任何游戏动作，
 *  推荐照着手动点。档位 search_n：8192 上游生产同档（默认，8核）
 *  / 4096 / 2048 / 1024 / 512 / 0 手写，可降档，状态行明示耗时。
 *  so 按 3.32.9 的 /uaf-on 对接（与 matsuri-on 分开），尚未真机
 *  冒烟：真帧落双目录后按完整路径明示来源，样本帧试算单独标注，
 *  未验证前别用主号。 */
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var soStatus: TextView
    private val rx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == FrameWatchService.ACTION_SO_STATUS) {
                soStatus.text = i.getStringExtra("line") ?: soStatus.text; return
            }
                        val path = i.getStringExtra("path") ?: ""
            status.text = Engine.perfLine() + "\n" + DecisionText.render(i.getStringExtra("json") ?: "") +
                "\n" + if (path.isNotEmpty()) FrameSource.realLine(path)
                    else FrameSource.waitingLine()
        }
    }
    /** 启动监听+悬浮窗；UAF 帧开关（/uaf-on）由 FrameWatchService 自动开启并重试。 */
    private fun startListening() {
        startForegroundService(Intent(this, FrameWatchService::class.java))
        if (Settings.canDrawOverlays(this)) {
            startService(Intent(this, OverlayService::class.java))
                        status.text = "监听中（当前档：${Engine.tierLabel(Engine.searchN)}）：hachimi/uaf（优先）+ Download/uma_so/uaf，等待 UAF 真帧\n" + FrameSource.waitingLine()
        } else {
            Toast.makeText(this, "监听已启动；悬浮窗未授权，点上方按钮开权限", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
    }
    /** 样本帧试算：assets/samples 合成样本（非真机帧）喂真引擎，
     *  验证装配/决策/运气链；结果只显示，不执行游戏动作。 */
    private fun runSample(asset: String, label: String) {
        status.text = "样本帧试算中（$label，当前档：${Engine.tierLabel(Engine.searchN)}）…"
        Thread {
            val text = runCatching {
                Engine.ensure(this)
                val frame = assets.open(asset).bufferedReader().readText()
                val t0 = System.currentTimeMillis()
                val out = NativeBridge.handleFrame(frame)
                Engine.lastElapsedMs = System.currentTimeMillis() - t0
                                Engine.perfLine() + "\n" + DecisionText.render(out) +
                    "\n" + FrameSource.sampleLine(asset)
            }.getOrElse { "样本帧试算失败：${it.message}" }
            runOnUiThread { status.text = text }
        }.start()
    }
    override fun onCreate(b: Bundle?) { super.onCreate(b)
        AppLog.init(this)
        AppLog.log("app", AppLog.version() + " 主界面打开 档位=${Engine.searchN}" +
            " 日志目录=Download/uma_so/uaf/logs/（无权限回退内部目录）")
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        status = TextView(this).apply { textSize = 18f; text = "引擎初始化中…（v0.3.8）" }
        root.addView(status)
        soStatus = TextView(this).apply { textSize = 16f
            text = "UAF 帧：点「启动游戏」或「启动监听+悬浮窗」后自动查 /uaf/status 开 /uaf-on（与 matsuri-on 分开），不用手动开浏览器；so 3.32.9 待真机冒烟，未验证别用主号" }
        root.addView(soStatus)
        val tiers = listOf(8192 to "8192·默认", 4096 to "4096", 2048 to "2048", 1024 to "1024", 512 to "512", 0 to "手写(0)")
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((n, label) in tiers) row.addView(Button(this).apply {
            text = label; setOnClickListener {
                status.text = "切换到${Engine.tierLabel(n)}，初始化中…"
                AppLog.log("tier", "切换档位 -> $n")
                Thread { val s = Engine.init(this@MainActivity, n); AppLog.log("engine", s)
                    runOnUiThread { status.text = s } }.start()
            } })
        root.addView(row)
        val sampleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sampleRow.addView(Button(this).apply { text = "样本帧试算(T31)"
            setOnClickListener { runSample("samples/game0_turn31.json", "T31 回合帧") } })
        sampleRow.addView(Button(this).apply { text = "样本终局帧"
            setOnClickListener { runSample("samples/game0_finalScore.json", "终局帧") } })
        root.addView(sampleRow)
        root.addView(Button(this).apply { text = "启动游戏（自动开 UAF 帧开关+监听）"; setOnClickListener {
            val launch = packageManager.getLaunchIntentForPackage(SoClient.GAME_PACKAGE)
            if (launch == null) {
                soStatus.text = "没找到日服游戏 ${SoClient.GAME_PACKAGE}，请确认已安装日服（或被系统隐藏），UAF 帧未开启"
                Toast.makeText(this@MainActivity, "没找到日服游戏，请确认已安装", Toast.LENGTH_LONG).show()
            } else {
                startListening()
                soStatus.text = "已拉起游戏，等待 so 起来后自动查 /uaf/status 开 /uaf-on…（so 3.32.9 待真机冒烟，别用主号）"
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
            } } })
        root.addView(Button(this).apply { text = "开悬浮窗权限"; setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) } })
        root.addView(Button(this).apply { text = "开全部文件访问（读 hachimi + Download 双帧目录）"; setOnClickListener {
            if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager())
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")))
            else Toast.makeText(this@MainActivity, "已授权或系统版本不需要", Toast.LENGTH_SHORT).show() } })
        root.addView(Button(this).apply { text = "启动监听+悬浮窗（自动开 UAF 帧开关）"; setOnClickListener {
            startListening() } })
        root.addView(Button(this).apply {
            text = "停止监听+悬浮窗（不关 so 帧开关，帧继续保存）"
            setOnClickListener {
                AppLog.log("app", "主界面停止监听+悬浮窗：" +
                    SoClient.CLOSE_KEEPS_FRAME_ON)
                stopService(Intent(this@MainActivity, OverlayService::class.java))
                stopService(Intent(this@MainActivity, FrameWatchService::class.java))
                status.text = "已停止监听+悬浮窗；" + SoClient.CLOSE_KEEPS_FRAME_ON +
                    "。游戏重启后帧开关会复位，届时重新点启动监听自动再开"
            } })
        root.addView(Button(this).apply { text = "重置会话（新一局）"; setOnClickListener {
            Thread { NativeBridge.nativeReset(); FrameStore.markLatestSeen()
                runOnUiThread { status.text = "会话已重置（运气清零），等待新帧（旧帧不重喂）" } }.start() } })
        setContentView(ScrollView(this).apply { addView(root) })
        registerReceiver(rx, IntentFilter().apply {
            addAction(FrameWatchService.ACTION_DECISION)
            addAction(FrameWatchService.ACTION_SO_STATUS)
        }, RECEIVER_NOT_EXPORTED)
        Thread { val s = Engine.ensure(this); AppLog.log("engine", s)
            runOnUiThread { status.text = s + "\n日志：Download/uma_so/uaf/logs/" } }.start()
    }
    override fun onDestroy() { unregisterReceiver(rx); super.onDestroy() }
}
