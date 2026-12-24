package com.xf8410.uaf
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
/** 自动拉起：App 自己调用 so 的 UAF 帧开关，用户不再手动开浏览器。
 *  与骏大祭 matsuri-on 分开：本 App 只调 /uaf-on，绝不调 matsuri-on。
 *  安全顺序：先查 /uaf/status（该端点 404/405 时回退查 /status 里的
 *  UAF 状态字段），已 active 就不再调 /uaf-on（防重复安装 hook）；
 *  status 通但未 active 才调一次 /uaf-on 再复查；status 不通
 *  （游戏/so 没起）只重试 status，间隔由调用方控制，状态行明示。
 *  status 响应里认不出 UAF active 字段时不盲调 /uaf-on（防重复），
 *  明示疑旧 so 并重试。只放行 127.0.0.1 明文 HTTP
 *  （network_security_config），不连外网。只开 UAF 帧生产者，
 *  不开赛道 capture、不开 matsuri，不执行任何游戏动作。
 *  缺口如实：so 侧 UAF 帧生产者按 3.32.9 对接，尚未真机冒烟——
 *  /uaf-on 是否真产帧、帧落双目录与否都要小号首测证实，
 *  未验证前别用主号（状态行明示，不假装已通）。 */
object SoClient {
    const val GAME_PACKAGE = "jp.co.cygames.umamusume"
    const val BASE = "http://127.0.0.1:18765"
    const val URL_ON = "$BASE/uaf-on"
    /** 关闭口径：关悬浮窗/停监听都不关 so 帧开关，本 App 没有关帧
     *  开关的端点调用；帧开关保持开启，so 继续写帧保存。 */
    const val CLOSE_KEEPS_FRAME_ON =
        "关闭不关 so 帧开关：帧开关保持开启，帧继续保存"
    const val URL_STATUS = "$BASE/uaf/status"
    const val URL_STATUS_FALLBACK = "$BASE/status"

    data class Status(val active: Boolean, val written: Long, val lastError: String)

    sealed class Probe {
        data class Active(val written: Long) : Probe()
        data class Waiting(val reason: String) : Probe()
    }

    private class HttpException(val code: Int, body: String) :
        IOException("so 返回 HTTP $code" + if (body.isNotEmpty()) "：${body.take(120)}" else "")

    /** 解析 so status JSON。兼容三种形态：/uaf/status 顶层
     *  {active,written,last_error}；/status 顶层 uaf_active/uaf_written；
     *  /status 嵌套 {"uaf":{active,written,last_error}}。
     *  written 缺失时 written_primary+written_download。
     *  认不出 UAF active 字段返回 null（调用方不盲调 /uaf-on 防重复）。 */
    fun parseStatus(json: String): Status? = try {
        val top = JSONObject(json)
        val o = top.optJSONObject("uaf") ?: top
        val active: Boolean? = when {
            o.has("active") && !o.isNull("active") -> o.optBoolean("active")
            top.has("uaf_active") && !top.isNull("uaf_active") -> top.optBoolean("uaf_active")
            top.has("uafActive") && !top.isNull("uafActive") -> top.optBoolean("uafActive")
            else -> null
        }
        if (active == null) null else {
            val written = when {
                o.has("written") && !o.isNull("written") -> o.optLong("written", 0)
                top.has("uaf_written") && !top.isNull("uaf_written") ->
                    top.optLong("uaf_written", 0)
                else -> o.optLong("written_primary", 0) + o.optLong("written_download", 0)
            }
            val err = when {
                o.has("last_error") && !o.isNull("last_error") -> o.optString("last_error", "")
                top.has("uaf_last_error") && !top.isNull("uaf_last_error") ->
                    top.optString("uaf_last_error", "")
                else -> ""
            }
            Status(active, written, err)
        }
    } catch (e: Exception) { null }

    fun statusLine(p: Probe): String = when (p) {
        is Probe.Active -> "so UAF 帧开关已开 active（/uaf-on，与 matsuri-on 分开），" +
            "written=${p.written}；等真帧落 hachimi/uaf 或 Download/uma_so/uaf" +
            "（so 3.32.9 待真机冒烟，未验证别用主号）"
        is Probe.Waiting -> "等待游戏/so…自动重试查 /uaf/status 再开 /uaf-on 中：${p.reason}" +
            "（so 3.32.9 待真机冒烟，未验证别用主号）"
    }

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 800; conn.readTimeout = 1500
        conn.requestMethod = "GET"
        try {
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw HttpException(code, body)
            return body
        } finally { conn.disconnect() }
    }

    private fun friendly(e: Exception): String = when (e) {
        is ConnectException -> "连接 127.0.0.1:18765 被拒，游戏/so 还没起来"
        is SocketTimeoutException -> "连接 so 超时，游戏可能还在启动"
        is UnknownHostException -> "本机地址解析失败：${e.message}"
        else -> e.message ?: e.javaClass.simpleName
    }

    /** 查 UAF status：先 /uaf/status，404/405（旧 so 未登记该端点）
     *  时回退 /status。成功返回 Status；失败返回 null 并把原因写入
     *  reason[0] 明示。认不出 UAF 字段同样失败，不盲调 /uaf-on。 */
    private fun fetchStatus(reason: Array<String>): Status? {
        val body = try { get(URL_STATUS) } catch (e: HttpException) {
            if (e.code != 404 && e.code != 405) {
                reason[0] = "/uaf/status ${friendly(e)}"; return null
            }
            try { get(URL_STATUS_FALLBACK) } catch (e2: Exception) {
                reason[0] = "/uaf/status 返回 ${e.code}，回退 /status 也失败：${friendly(e2)}" +
                    "（疑 so 不是 3.32.9）"
                return null
            }
        } catch (e: Exception) {
            reason[0] = friendly(e); return null
        }
        val s = parseStatus(body)
        if (s == null) reason[0] =
            "so 已响应但 status 里没有 UAF active 字段（疑 so 不是 3.32.9），不盲调 /uaf-on 防重复"
        return s
    }

    /** 一次探测：status -> (未 active 时) /uaf-on -> 复查 status。
     *  已 active 绝不重复调 on；失败明示原因，不静默。 */
    fun probeOnce(): Probe {
        val reason = arrayOf("")
        val first = fetchStatus(reason) ?: return Probe.Waiting(reason[0])
        if (first.active) return Probe.Active(first.written)
        try { get(URL_ON) } catch (e: HttpException) {
            return Probe.Waiting("已连上 so 但 /uaf-on 返回 HTTP ${e.code}" +
                "（疑 so 不是 3.32.9 或 UAF 端点未登记），自动重试")
        } catch (e: Exception) {
            return Probe.Waiting("已连上 so 但开 UAF 帧失败：${friendly(e)}")
        }
        val second = fetchStatus(reason)
            ?: return Probe.Waiting("调 /uaf-on 后复查失败：${reason[0]}")
        return if (second.active) Probe.Active(second.written)
            else Probe.Waiting("so 已响应但 UAF active=false" +
                if (second.lastError.isNotEmpty()) "，last_error=${second.lastError}"
                else "，等待游戏进主页后自动重试")
    }
}
