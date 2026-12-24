package com.xf8410.uaf
import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject
/** 持久化排查日志：Download/uma_so/uaf/logs/uaf-yyyyMMdd.log
 *  （与帧同目录，用户发日志文件即可排查，不用连电脑抓 logcat）。
 *  记录：App 版本/档位/so 状态变化/每帧耗时/推荐摘要/异常。
 *  不记帧 JSON 全文与账号信息，只记摘要。按日分文件，单文件超
 *  2MB 轮转改名保留，目录最多留 7 个日志文件，旧的自动删。
 *  无全部文件访问权限写不进 Download 时回退 App 内部 filesDir/logs，
 *  状态行明示实际路径，绝不静默丢日志。 */
object AppLog {
    const val MAX_BYTES = 2_000_000L
    const val KEEP_FILES = 7
    private val primaryDir = File("/sdcard/Download/uma_so/uaf/logs")
    @Volatile private var fallbackDir: File? = null
    @Volatile var currentPath: String = "日志未初始化"
        private set
    @Volatile private var versionLine: String = ""

    fun init(ctx: Context) {
        fallbackDir = File(ctx.applicationContext.filesDir, "logs")
        versionLine = runCatching {
            val p = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            "UAF手机版 v${p.versionName} (vc${p.versionCode})"
        }.getOrDefault("UAF手机版 版本未知")
    }
    fun version(): String = versionLine.ifBlank { "UAF手机版 版本未知" }

    @Synchronized fun log(tag: String, msg: String) {
        val line = stamp() + " [" + tag + "] " + clean(msg) + "\n"
        val f = targetFile()
        if (f == null) { Log.w("AppLog", line); return }
        runCatching {
            rotateIfNeeded(f)
            f.appendText(line)
            currentPath = f.absolutePath
        }.onFailure {
            // Download 写失败（权限未给）回退内部目录再试一次
            val fb = fallbackDir?.let { d -> runCatching { d.mkdirs(); File(d, f.name) }.getOrNull() }
            if (fb != null && fb.absolutePath != f.absolutePath) runCatching {
                rotateIfNeeded(fb); fb.appendText(line); currentPath = fb.absolutePath
            }
        }
    }
    fun error(tag: String, msg: String, e: Throwable? = null) =
        log(tag, msg + (e?.let { " 异常=${it.javaClass.simpleName}: ${it.message}" } ?: ""))

    private fun stamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
    private fun clean(s: String): String =
        s.replace(Regex("[\\r\\n]+"), " / ").take(600)
    private fun todayName(): String =
        "uaf-" + SimpleDateFormat("yyyyMMdd", Locale.US).format(Date()) + ".log"
    private fun targetFile(): File? {
        val name = todayName()
        runCatching { primaryDir.mkdirs() }
        if (primaryDir.isDirectory) return File(primaryDir, name)
        val fb = fallbackDir ?: return null
        runCatching { fb.mkdirs() }
        return if (fb.isDirectory) File(fb, name) else null
    }
    /** 轮转：当前文件超上限改名为带时间戳的归档，再删超额旧文件。 */
    private fun rotateIfNeeded(f: File) {
        if (f.exists() && LogRotate.shouldRotate(f.length(), MAX_BYTES)) {
            val ts = SimpleDateFormat("HHmmss", Locale.US).format(Date())
            f.renameTo(File(f.parentFile, f.nameWithoutExtension + "-" + ts + ".log"))
        }
        prune(f.parentFile)
    }
    private fun prune(dir: File?) {
        val files = dir?.listFiles { x -> x.isFile && x.name.endsWith(".log") }
            ?.sortedByDescending { it.lastModified() } ?: return
        LogRotate.pruneNames(files.map { it.name }, KEEP_FILES)
            .forEach { runCatching { File(dir, it).delete() } }
    }
}
/** 轮转纯逻辑（CI 单测覆盖）：超上限才轮转；保留最新 KEEP 个。 */
object LogRotate {
    fun shouldRotate(size: Long, max: Long): Boolean = size >= max
    fun pruneNames(namesNewestFirst: List<String>, keep: Int): List<String> =
        if (namesNewestFirst.size <= keep) emptyList()
        else namesNewestFirst.drop(keep)
}
/** 推荐摘要（日志用）：回合/首选/第二分差/运气，不记全文。 */
object DecisionSummary {
    fun summarize(json: String): String = runCatching {
        val o = JSONObject(json)
        when (o.optString("type")) {
            "decision" -> {
                val idx = o.optInt("action_index", -1)
                val desc = o.optJSONArray("candidate_descriptions")
                val scores = o.optJSONArray("candidate_scores")
                val best = if (desc != null && idx >= 0)
                    DecisionText.actionName(desc.optString(idx)) else "比赛回合/无候选"
                var second = ""
                if (scores != null && idx >= 0 && !scores.isNull(idx)) {
                    var s2 = Double.NEGATIVE_INFINITY; var d2 = ""
                    for (i in 0 until scores.length()) {
                        if (i == idx || scores.isNull(i)) continue
                        val s = scores.optDouble(i)
                        if (s > s2) { s2 = s; d2 = desc?.optString(i) ?: "" }
                    }
                    if (s2 != Double.NEGATIVE_INFINITY)
                        second = " 第二=${DecisionText.actionName(d2)}" +
                            " 差=${"%.0f".format(scores.optDouble(idx) - s2)}"
                }
                val luck = o.optJSONObject("scenario_extra")?.optJSONObject("luck")
                val luckText = if (luck != null && luck.has("p90_prob") && !luck.isNull("p90_prob"))
                    " 冲高分=${"%.1f".format(luck.optDouble("p90_prob") * 100)}%" else ""
                "T${o.optInt("turn", -1)} 首选=$best$second$luckText"
            }
            "error" -> "决策失败: " + o.optString("message", "").take(200)
            "info" -> "T${o.optInt("turn", -1)} 不决策: " +
                o.optString("reason", o.optString("message", "")).take(200)
            "final" -> "终局帧 accepted=${o.optBoolean("accepted")}"
            else -> "type=" + o.optString("type", "?")
        }
    }.getOrDefault("推荐摘要解析失败")
}
