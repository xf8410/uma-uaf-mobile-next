package com.xf8410.uaf
import android.content.Context
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
/** Rust 真决策库 JNI 桥：init/handleFrame/reset/lastError，游戏逻辑全在
 *  Rust（uaf-ai OnlineSession::decide_frame，上游最新机制）。
 *  未初始化/帧不齐全回 error JSON 明示，不拿假推荐冒充。 */
object NativeBridge {
    val loaded: Boolean = runCatching { System.loadLibrary("uaf_mobile") }.isSuccess
    external fun nativeInit(dataDir: String, searchN: Int): Boolean
    external fun nativeHandleFrame(frameJson: String): String
    external fun nativeReset()
    external fun nativeLastError(): String
    fun handleFrame(json: String): String =
        if (loaded) nativeHandleFrame(json)
        else "{\"type\":\"error\",\"message\":\"决策库未装（.so 缺失）\"}"
    fun lastError(): String = if (loaded) nativeLastError() else "决策库未装（.so 缺失）"
}
/** 引擎 data 随包 assets/data-uaf 分目录（CI 从引擎仓 data/ 拷入，约 7.4MB，
 *  与 matsuri 的 data 分开不混用），首启解到 App 私有目录 filesDir/data-uaf；
 *  assets/data-version.txt 变了重解。 */
object EngineData {
    fun ensure(ctx: Context): File {
        val dir = File(ctx.filesDir, "data-uaf")
        val version = runCatching {
            ctx.assets.open("data-version.txt").bufferedReader().readText().trim()
        }.getOrDefault("unknown")
        val marker = File(dir, ".version")
        if (marker.exists() && marker.readText().trim() == version) return dir
        dir.deleteRecursively(); dir.mkdirs()
        val names = ctx.assets.list("data-uaf") ?: emptyArray()
        for (name in names) {
            ctx.assets.open("data-uaf/$name").use { input ->
                File(dir, name).outputStream().use { input.copyTo(it) }
            }
        }
        marker.writeText(version)
        return dir
    }
}
/** 引擎初始化状态：档位 search_n（默认 8192 与上游生产配置同档，
 *  可降档 4096/2048/1024/512/0 手写）。换档 = 重新 init。
 *  8192 每回合耗时/发热待真机实测，状态行明示实际耗时，不擅自降档。 */
object Engine {
    const val DEFAULT_SEARCH_N: Int = 8192
    /** 搜索线程：8 核运行，上限按设备核心数（Rust 侧同口径）。 */
    const val TARGET_THREADS: Int = 8
    fun actualThreads(): Int =
        minOf(TARGET_THREADS, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
    @Volatile var searchN: Int = DEFAULT_SEARCH_N
    @Volatile var lastElapsedMs: Long = -1
    fun tierLabel(n: Int): String = when (n) {
        0 -> "手写档(0)"
        512 -> "搜索档512（快速）"
        1024 -> "搜索档1024（均衡）"
        2048 -> "搜索档2048（全力）"
        4096 -> "搜索档4096（高）"
        8192 -> "搜索档8192（上游生产同档，默认）"
        else -> "搜索档$n"
    }
    /** 状态行：档位 + 线程 + 上回合耗时，明示不藏；太慢就降档。 */
    fun perfLine(): String {
        val t = if (lastElapsedMs >= 0) "本回合 ${"%.1f".format(lastElapsedMs / 1000.0)}s" else "本回合耗时暂无"
        return "${tierLabel(searchN)} · ${actualThreads()}核 · $t（太慢可降档）"
    }
    @Volatile var ready: Boolean = false
    @Volatile var status: String = "决策库未初始化"
    @Synchronized fun init(ctx: Context, n: Int): String {
        searchN = n
        if (!NativeBridge.loaded) { ready = false; status = "决策库未装（.so 缺失）"; return status }
        val dir = runCatching { EngineData.ensure(ctx) }
            .getOrElse { ready = false; status = "data 解压失败: ${it.message}"; return status }
        ready = NativeBridge.nativeInit(dir.absolutePath, n)
        status = if (ready) "真引擎就绪（当前档：${tierLabel(n)}），等待 UAF 帧"
                 else "引擎初始化失败: ${NativeBridge.lastError()}"
        return status
    }
    @Synchronized fun ensure(ctx: Context): String =
        if (ready) status else init(ctx, searchN)
}
/** 双目录文件桥（与赛道存储目录统一）：
 *  优先 `Android/media/jp.co.cygames.umamusume/hachimi/uaf/`
 *  （游戏进程可写区），其次 `Download/uma_so/uaf/`。
 *  生产者原子改名写 `frame-t{turn}-{seq}.json`；App 只读最新一帧。
 *  优先口径：最新 mtime 为准，1.5s 窗口内视为同一批、hachimi 先行，
 *  避免优先目录里的旧帧挡住 Download 的新帧。同内容 SHA-256 去重
 *  （双目录镜像/重写不重复喂引擎，运气会话不双推进）；半截/坏 JSON
 *  不标记已见、下一轮重试，且不让坏文件挡住次新好帧；最新帧已处理
 *  时不回退处理更旧帧。target 34 分区存储下直读两目录需全部文件访问。
 *  so 侧按 3.32.9 的 /uaf-on 对接（与 matsuri-on 分开），尚未真机
 *  冒烟：真帧落入双目录即决策，面板明示真帧完整路径+文件名；
 *  样本帧试算单独标注，绝不拿样本冒充真帧。 */
data class FrameMeta(
    val path: String, val name: String, val lastModified: Long,
    val length: Long, val priority: Int, val sourceLabel: String,
)
data class Frame(
    val json: String, val sourceLabel: String, val fileName: String, val path: String,
)
/** 帧来源行（面板/状态行明示）：真帧给双目录完整路径+文件名，
 *  样本帧试算明确标注非真机帧，两者绝不混淆、不互相冒充。 */
object FrameSource {
    fun realLine(path: String): String = "帧来源：真帧 $path"
    fun sampleLine(asset: String): String = "帧来源：样本帧试算（非真机帧）$asset"
    fun waitingLine(): String =
        "帧来源：暂无真帧（监听 hachimi/uaf 优先 + Download/uma_so/uaf；" +
        "so 3.32.9 待真机冒烟，样本帧试算在主界面单独标注）"
}
/** 候选帧文件名：含 frame 或 turn 的 .json，或 latest.json；隐藏/半截文件排除。 */
object FrameNames {
    fun isCandidate(name: String): Boolean {
        val n = name.lowercase()
        if (n.startsWith(".") || !n.endsWith(".json")) return false
        return n.contains("frame") || n.contains("turn") || n == "latest.json"
    }
}
/** 纯逻辑排序（CI 单测覆盖）：窗口内优先目录先行，窗口外最新者先行。 */
object FramePick {
    const val PRIORITY_WINDOW_MS = 1500L
    fun order(metas: List<FrameMeta>): List<FrameMeta> {
        if (metas.isEmpty()) return emptyList()
        val newest = metas.maxOf { it.lastModified }
        val front = metas.filter { it.lastModified >= newest - PRIORITY_WINDOW_MS }
            .sortedWith(compareBy<FrameMeta> { it.priority }
                .thenByDescending { it.lastModified }.thenBy { it.name })
        val rest = metas.filter { it.lastModified < newest - PRIORITY_WINDOW_MS }
            .sortedWith(compareByDescending<FrameMeta> { it.lastModified }
                .thenBy { it.priority }.thenBy { it.name })
        return front + rest
    }
}
/** 已处理内容摘要集（有界，防双目录镜像与 A/B 目录来回翻转重复喂帧）。 */
class SeenDigests(private val cap: Int = 128) {
    private val seen = LinkedHashSet<String>()
    @Synchronized fun offer(digest: String): Boolean {
        if (!seen.add(digest)) return false
        while (seen.size > cap) seen.remove(seen.first())
        return true
    }
    @Synchronized fun mark(digest: String) { offer(digest) }
}
object FrameStore {
    // 优先序：hachimi（赛道存储统一目录）= 0，Download = 1。
    private val dirs = listOf(
        Triple(File("/sdcard/Android/media/jp.co.cygames.umamusume/hachimi/uaf"), 0, "hachimi/uaf"),
        Triple(File("/sdcard/Download/uma_so/uaf"), 1, "Download/uma_so/uaf"),
    )
    val dirLabels: String = dirs.joinToString(" + ") { it.third }
    private val seen = SeenDigests()
    private fun scan(): List<FrameMeta> = dirs.flatMap { (dir, pri, label) ->
        runCatching {
            dir.listFiles { x -> x.isFile && FrameNames.isCandidate(x.name) }
                ?.map { FrameMeta(it.absolutePath, it.name, it.lastModified(), it.length(), pri, label) }
                ?: emptyList()
        }.getOrDefault(emptyList())
    }
    private fun readStable(meta: FrameMeta): String? {
        val f = File(meta.path)
        val text = runCatching { f.readText() }.getOrNull() ?: return null
        // 读期间文件被改写（非原子写）则本轮放弃，下一轮重读，不喂半截帧。
        if (f.length() != meta.length || f.lastModified() != meta.lastModified) return null
        if (runCatching { JSONObject(text) }.isFailure) return null
        return text
    }
    private fun digest(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    /** 最新未处理帧；无新帧返回 null。坏/半截文件跳过看次新，重复内容不回退旧帧。 */
    @Synchronized fun latest(): Frame? {
        for (meta in FramePick.order(scan())) {
            val text = readStable(meta) ?: continue
            if (!seen.offer(digest(text))) return null
            return Frame(text, meta.sourceLabel, meta.name, meta.path)
        }
        return null
    }
    /** 重置会话后把当前最新帧标为已见基线，只等更新的帧，不把旧帧喂进新会话。 */
    @Synchronized fun markLatestSeen() {
        for (meta in FramePick.order(scan())) {
            val text = readStable(meta) ?: continue
            seen.mark(digest(text)); return
        }
    }
}
/** 决策 JSON -> 普通悬浮窗人话：首选 / 点哪个位置 / 第二候选分差 /
 *  五个选择 / 运气。只显示推荐、用户自己在游戏里点，不自动化。
 *  口径：turn 0 基；搜索档候选分是 APEX CE（确定性等价分），
 *  不是期望终局分，分差标 CE 分差；运气只有上游 scenario_extra.luck
 *  的 p90/luck_z/quit，期望终局分与三笔账上游未输出，明示暂无，
 *  绝不拿 CE 分冒充。动作描述形态（上游 action.rs）：「速」/
 *  「速 相谈:蓝->红」/「休息」/「出行」/「比赛」/「治病」。 */
object DecisionText {
    val AXES = listOf("速", "耐", "力", "根", "智")
    fun actionName(desc: String): String =
        desc.trim().replace(Regex("""\s+-?\d+(\.\d+)?$"""), "").ifBlank { desc.trim() }
    /** 游戏内位置对应：训练五钮左->右 速/耐/力/根/智；相谈复合动作
     *  先点相谈（描述里写明颜色转换）再点训练钮。认不出的不猜。 */
    fun positionHint(desc: String): String {
        val d = actionName(desc)
        val axis = AXES.indexOfFirst { d == it || d.startsWith("$it ") || d.startsWith("${it}训练") }
        if (axis >= 0) {
            val xiangtan = d.substringAfter("相谈:", "").trim()
            return if (xiangtan.isNotEmpty())
                "先点相谈（$xiangtan）再点训练页从左第${axis + 1}个按钮（${AXES[axis]}）"
            else "点训练页从左第${axis + 1}个按钮（${AXES[axis]}）"
        }
        return when {
            d.contains("休息") -> "点「休息」按钮"
            d.contains("出行") || d.contains("外出") || d.contains("出门") -> "点「出行」按钮"
            d.contains("比赛") || d.contains("出赛") -> "点「比赛」按钮"
            d.contains("治病") || d.contains("保健室") -> "点「保健室」治病"
            else -> "在游戏里点同名按钮"
        }
    }
    private fun isSearch(extra: JSONObject?): Boolean =
        extra?.optString("source") == "race-apex"

    /** 运气行：字段来自上游 scenario_extra.luck（LuckTracker 快照），
     *  本层只渲染不计算；缺失/null 明示暂无。无三笔账、不编期望分。 */
    fun luckLines(extra: JSONObject?): String {
        val sb = StringBuilder()
        if (!isSearch(extra)) {
            sb.append("\n手写档：无搜索分、无运气分（切搜索档才有）")
            return sb.toString()
        }
        val luck = extra?.optJSONObject("luck")
        if (luck == null) {
            sb.append("\n运气分暂无（首帧/未推进）")
        } else {
            if (luck.has("p90_prob") && !luck.isNull("p90_prob"))
                sb.append("\n冲高分概率 ${"%.1f".format(luck.optDouble("p90_prob") * 100)}%")
            else sb.append("\n冲高分概率暂无")
            if (luck.has("luck_z") && !luck.isNull("luck_z"))
                sb.append("｜luck_z ${"%.2f".format(luck.optDouble("luck_z"))}")
            val quit = luck.optString("quit_status", "")
            if (quit.isNotEmpty() && !quit.equals("Ok", true) && quit != "ok")
                sb.append("｜预警 $quit")
        }
        sb.append("\n期望终局分/三笔账暂无（上游未输出，不拿 CE 分冒充）")
        if (extra?.optBoolean("apex_ess_warning") == true)
            sb.append("\n⚠ APEX 有效样本偏低（ESS 警告），本回合推荐可信度下降")
        return sb.toString()
    }

    /** 五个选择：引擎 candidate_descriptions/scores 同表，按分降序
     *  取前五，首选即 action_index 高亮标「首选」，其余标与首选
     *  分差（搜索档 CE 分差/手写档启发式分差，明示口径）；候选
     *  不足五显示实际数，无候选明示暂无，不编。 */
    fun topFive(o: JSONObject): String {
        val desc = o.optJSONArray("candidate_descriptions")
        val scores = o.optJSONArray("candidate_scores")
        val idx = o.optInt("action_index", -1)
        if (desc == null || scores == null || desc.length() == 0)
            return "五个选择暂无（本帧无候选表）"
        val rows = (0 until minOf(desc.length(), scores.length()))
            .filter { !scores.isNull(it) }
            .map { it to scores.optDouble(it) }
            .sortedByDescending { it.second }
            .take(5)
        if (rows.isEmpty()) return "五个选择暂无（候选无分数）"
        val diffLabel = if (isSearch(o.optJSONObject("scenario_extra"))) "CE差" else "启发式差"
        val bestScore = rows.first().second
        val sb = StringBuilder("五个选择（$diffLabel，非期望分差）：")
        rows.forEachIndexed { rank, (i, s) ->
            val name = actionName(desc.optString(i))
            val tag = if (i == idx) "【首选】" else "$diffLabel ${"%.0f".format(bestScore - s)}"
            sb.append("\n${rank + 1}. $name $tag · ${positionHint(name)}")
        }
        if (rows.size < 5) sb.append("\n（本帧只有 ${rows.size} 个候选）")
        return sb.toString()
    }

    fun render(json: String): String = runCatching {
        val o = JSONObject(json)
        when (o.optString("type")) {
            "decision" -> {
                val turn = o.optInt("turn", -1)
                if (o.optString("decision_kind") == "race") {
                    // 上游 8fe7865：生涯/URA 比赛回合无训练动作，空候选信封
                    val extra = o.optJSONObject("scenario_extra")
                    val sb = StringBuilder("比赛回合（T$turn）：无训练推荐，手动点比赛")
                    if (extra != null && extra.has("distilled_active"))
                        sb.append("\n蒸馏头：${if (extra.optBoolean("distilled_active")) "已启用" else "未启用"}")
                    sb.append("\n运气分暂无（比赛回合不计）")
                    return@runCatching sb.toString()
                }
                val idx = o.optInt("action_index", -1)
                val desc = o.optJSONArray("candidate_descriptions")
                val scores = o.optJSONArray("candidate_scores")
                val best = desc?.optString(idx) ?: "动作#$idx"
                val extra = o.optJSONObject("scenario_extra")
                val sb = StringBuilder("推荐：${actionName(best)}（T$turn）\n${positionHint(best)}")
                if (scores != null && idx >= 0 && !scores.isNull(idx)) {
                    var second = Double.NEGATIVE_INFINITY; var secondDesc = ""
                    for (i in 0 until scores.length()) {
                        if (i == idx || scores.isNull(i)) continue
                        val s = scores.optDouble(i)
                        if (s > second) { second = s; secondDesc = desc?.optString(i) ?: "" }
                    }
                    if (second != Double.NEGATIVE_INFINITY) {
                        val diff = scores.optDouble(idx) - second
                        val label = if (isSearch(extra)) "CE差" else "启发式差"
                        sb.append("\n第二：${actionName(secondDesc)}（$label ${"%.0f".format(diff)}，不用点）")
                    }
                }
                if (extra != null && extra.has("distilled_active"))
                    sb.append("\n蒸馏头：${if (extra.optBoolean("distilled_active")) "已启用" else "未启用"}")
                sb.append(luckLines(extra))
                sb.append("\n").append(topFive(o))
                sb.toString()
            }
            "info" -> "T${o.optInt("turn", -1)} 本帧不决策：${o.optString("reason", o.optString("message", ""))}"
            "final" -> "终局帧已收到（accepted=${o.optBoolean("accepted")}），运气会话已重置，下一局从头算"
            "error" -> "决策失败：${o.optString("message", json)}" +
                "\n（缺项逐项如上；不拿样本帧/默认账本冒充，等下一真帧或查 so 3.32.9 帧组装）"
            else -> json
        }
    }.getOrDefault(json)
}

/** 面板数据（普通小黑板式）：只读帧 baseGame + uaf_* 扩展段展示，
 *  不参与决策。颜色编码 1蓝/2红/3黄；uaf_trainingLevel 三色×五项
 *  （色优先序）；人头数按 personDistribution 行内非负项计（含
 *  102理事长/103记者/111非卡凉花旧协议编码）。帧里没有的明示暂无。 */
object PanelData {
    val AXES = listOf("速", "耐", "力", "根", "智")
    val AXIS_NAMES = listOf("速度", "耐力", "力量", "根性", "智力")
    val COLORS = listOf("蓝", "红", "黄")
    val MOTIVATION = listOf("暂无", "绝不调", "不调", "普通", "好调", "绝好调")

    data class Column(
        val axis: Int, val color: String, val level: Int,
        val heads: Int, val detail: String,
    )

    fun header(frameJson: String?): String {
        if (frameJson.isNullOrBlank()) return "等待 UAF 帧…"
        return runCatching {
            val b = JSONObject(frameJson).optJSONObject("baseGame")
                ?: return "帧缺 baseGame，面板暂无"
            val turn = b.optInt("turn", -1)
            val five = b.optJSONArray("fiveStatus")
            val fiveText = if (five != null && five.length() >= 5)
                AXES.indices.joinToString(" ") { "${AXES[it]}${five.optInt(it)}" } else "五维暂无"
            val mot = b.optInt("motivation", 0)
            "T$turn 回合 · 体力 ${b.optInt("vital", -1)}/${b.optInt("maxVital", -1)}" +
                " · 干劲 ${MOTIVATION.getOrElse(mot) { "暂无" }}" +
                " · 技能点 ${b.optInt("skillPt", -1)}\n$fiveText"
        }.getOrDefault("帧解析失败，面板暂无")
    }

    /** 五列训练：当前颜色 + 该色等级 + 人头数；点开看三色等级。 */
    fun columns(frameJson: String?): List<Column> {
        val empty = AXES.indices.map {
            Column(it, "?", -1, -1, "${AXIS_NAMES[it]}训练：帧扩展段暂无")
        }
        if (frameJson.isNullOrBlank()) return empty
        return runCatching {
            val root = JSONObject(frameJson)
            val colors = root.optJSONArray("uaf_trainingColor")
            val levels = root.optJSONArray("uaf_trainingLevel")
            val dist = root.optJSONArray("personDistribution")
            if (colors == null || levels == null) return empty
            AXES.indices.map { axis ->
                val c = colors.optInt(axis, 0) // 1蓝 2红 3黄
                val colorName = COLORS.getOrElse(c - 1) { "?" }
                val level = if (c in 1..3) levels.optInt((c - 1) * 5 + axis, -1) else -1
                val heads = dist?.optJSONArray(axis)?.let { row ->
                    (0 until row.length()).count { row.optInt(it, -1) >= 0 }
                } ?: -1
                val detail = "${AXIS_NAMES[axis]}训练（左起第${axis + 1}个）当前$colorName" +
                    "\n三色等级：" + COLORS.indices.joinToString(" ") { ci ->
                        "${COLORS[ci]}${levels.optInt(ci * 5 + axis, -1)}"
                    } + "\n人头 ${if (heads >= 0) heads else "暂无"}"
                Column(axis, colorName, level, heads, detail)
            }
        }.getOrDefault(empty)
    }
    /** UAF 盘面页：三色总等级/Buff/相谈/凉花/运动会胜项，帧里没有的明示暂无。 */
    fun board(frameJson: String?, decisionJson: String?): String {
        if (frameJson.isNullOrBlank()) return "等待 UAF 真帧…（so 3.32.9 待真机冒烟，可先用样本帧试算）"
        return runCatching {
            val root = JSONObject(frameJson)
            val levels = root.optJSONArray("uaf_trainingLevel")
            val totals = if (levels != null && levels.length() >= 15)
                COLORS.indices.map { ci -> (0..4).sumOf { levels.optInt(ci * 5 + it, 0) } }
            else null
            val extra = decisionJson?.let {
                runCatching { JSONObject(it).optJSONObject("scenario_extra") }.getOrNull()
            }
            val sb = StringBuilder()
            sb.append(if (totals != null)
                "三色总等级：" + COLORS.indices.joinToString(" ") { "${COLORS[it]}${totals[it]}" }
            else "三色总等级暂无")
            val buff = root.optJSONArray("uaf_buffNum")
            sb.append("\nBuff剩余：" + if (buff != null && buff.length() >= 3)
                COLORS.indices.joinToString(" ") { "${COLORS[it]}${buff.optInt(it)}" } else "暂无")
            sb.append("\n相谈剩余 ${root.optInt("uaf_xiangtanRemain", -1)} 次")
            sb.append("\n凉花：出行已用 ${root.optInt("lianghua_outgoingUsed", -1)}" +
                " · 阶段 ${root.optInt("lianghua_outgoingStage", -1)}")
            val win = root.optJSONArray("uaf_winHistory")
            if (win != null) {
                val wins = (0 until win.length()).count {
                    win.optBoolean(it) || win.optInt(it, 0) != 0
                }
                sb.append("\n运动会已胜项 $wins/${win.length()}")
            } else sb.append("\n运动会胜项暂无")
            if (extra != null && extra.has("total_rollouts"))
                sb.append("\n本回合 rollout ${extra.optLong("total_rollouts")}" +
                    " · 粗筛过滤 ${extra.optLong("coarse_filtered", -1)}")
            sb.toString()
        }.getOrDefault("帧解析失败，盘面暂无")
    }
}
