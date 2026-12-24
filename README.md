# uma-uaf-mobile-next（UAF 手机版·上游新版）

UAF 手机版：Android(Kotlin) + Rust 真决策引擎，内嵌 UAF
（scenarioId=7）剧本 AI，悬浮窗显示推荐，用户自己在游戏里点，
不自动化代玩、不发包。

机制以上游最新为准：引擎直接钉版上游 `LaplaceTor/umaai-uaf`
master `8fe7865`（2026-12-24，比旧手机版所用 2927fa5 新增 6 个
提交：训练口径/事件重复结算/帧还原修复、价值权重与 APEX 标定
+两轮 ExIt 蒸馏重训、P2 机制修复+动态技能池资产+4 套卡组预设、
Matsuri PT/Hint 分轨与事件机制对齐+技能池重标定+4 卡组
ExIt+PKPO 蒸馏、训练预览/事件热路径提速 2.84x+蒸馏先验粗筛预剪、
高峰固有/加练/大胃王/继承 Hint 补齐+重标定+PKPO 微调；含新
`distilled_apex.toml` 权重与新 `uaf_config.toml` 粗筛/APEX/技能池
参数，CI 构建时从引擎仓拷入 APK）。凉花友人卡 301884、
`friend_chara_id=9044`、帧 scenarioId=7 校验由手机壳保留。
旧仓 `xf8410/uma-uaf-mobile`（v0.2.1）保留不动，本仓为新开仓。
CI checkout 引擎仓 + `umaai_next` 子模块到 `engine/`，本仓不含
上游代码与真帧；`data/` 由 CI 拷入 APK `assets/data-uaf/` 分目录
（与 matsuri 手机版的 data 分开不混用）。

## 现在能做什么 / 缺口如实

- ✅ App 内嵌真引擎（arm64 Rust：`uaf-ai` + `uaf-core` +
  `umaai_next`，关 `file-channel`/`notify` 等桌面依赖），JNI
  四接口 `init/handleFrame/reset/lastError`，fail-closed。
- ✅ 双目录帧监听：`Android/media/jp.co.cygames.umamusume/hachimi/uaf/`
  （优先）+ `Download/uma_so/uaf/`，最新帧为准、SHA-256 去重、
  半截帧重试、忙时不叠帧。
- ✅ 帧齐全校验：顶层 `baseGame`（scenarioId=7）+ `uaf_*` /
  `lianghua_*` 扩展段必须齐全才决策，缺失逐项报错，不拿上游
  默认账本冒充（`tools/validate_frame.py` 同口径）。
- ✅ 普通悬浮面板：当前/五选/运气/UAF盘面页签，首选 + 五候选
  （搜索档标 CE 分差，非期望分差），运气显示上游
  `scenario_extra.luck` 的 p90/luck_z/quit；期望终局分与三笔账
  上游未输出，明示暂无，不拿 CE 分冒充。
- ✅ 搜索档可调：默认 8192 与上游生产同档、8 核运行，可降档
  4096/2048/1024/512/手写(0)，状态行明示档位/核数/本回合耗时。
- ✅ 自动拉起日服游戏 + 自动开 so UAF 帧开关：先查
  `http://127.0.0.1:18765/uaf/status`（404/405 回退 `/status`
  的 UAF 状态字段），已 active 不重复调，未 active 才调
  `http://127.0.0.1:18765/uaf-on`（与骏大祭 `matsuri-on` 分开，
  本 App 绝不调 matsuri-on）再复查；游戏/so 没起时每 3s 重试，
  状态行明示原因。只拉起/开开关，不进剧本不点训练。
- ✅ 帧来源明示：面板/状态行真帧显示双目录完整路径+文件名
  （如 `/sdcard/Android/media/jp.co.cygames.umamusume/hachimi/uaf/frame-t32-1.json`
  或 `/sdcard/Download/uma_so/uaf/...`）；样本帧试算单独标注
  「样本帧试算（非真机帧）」。真帧缺扩展段逐项报错拒绝决策，
  不拿样本帧/默认账本冒充。
- ✅ 样本帧试算：主界面按钮用合成样本帧（`samples/`，非真机帧）
  验证引擎装配/决策/运气链。
- ⚠️ **so 3.32.9 待真机冒烟**：App 已按 so 3.32.9 的
  `/uaf-on` + `/uaf/status` 对接，但尚未真机验证——开关是否真
  产 UAF(7) 帧、帧是否落双目录、字段是否齐全，都要小号首测
  证实。冒烟通过前状态行明示待验证，**别用主号**；旧 so 无
  UAF 端点时状态行明示疑非 3.32.9 并自动重试，不假装已通。

## so 对接约定（3.32.9，待真机冒烟核对）

1. 帧组装器 `build_uaf_frame()`：直读 `WorkSingleModeScenarioSport`
   数据集（722 反编译类名 `SingleModeSportDataSet`），映射到
   顶层扩展段：`uaf_trainingColor[5]`（1蓝/2红/3黄）、
   `uaf_trainingLevel[15]`（三色×五项，色优先序）、
   `uaf_winHistory[75]`（5届×三色×五项）、`uaf_xiangtanRemain`
   （0..=3）、`uaf_buffActivated[3]`、`uaf_buffNum[3]`、
   `uaf_rankGainIncreased`、`lianghua_outgoingUsed`（0..=5）、
   `lianghua_outgoingStage`（0..=2）、`personDistribution[5]`
   （行内人头下标，旧协议编码 102理事长/103记者/111非卡凉花），
   可选 `persons[]`、`skillHints`。字段来源与排列序须经 722
   偏移台账 + 小号真机首帧对账证实，证实前 fail-closed 不写帧。
2. `baseGame` 通用段与 matsuri 共用组装，`scenarioId=7`、
   `cardId` 恰 6 张、turn 0..=77；校验按 scenarioId 分发，
   未知剧本拒绝并记 rejects。
3. 输出白名单保留 `{baseGame, uaf_*, lianghua_*,
   personDistribution, persons, skillHints}` 并脱敏；双写
   `hachimi/uaf/` + `Download/uma_so/uaf/`，原子改名
   `frame-t{turn}-{seq}.json`；终局帧同目录落
   `game{id}_finalScore.json` 形态（顶层 scenarioId=7 +
   fiveStatus）或等价标记，口径首帧对账时定。
4. 端点：`GET /uaf-on` 开 UAF 帧生产者（与 `/matsuri-on` 分开，
   不增端口，端点登记 ENDPOINTS/routes）；`GET /uaf/status`
   回 `{active,written,last_error}`（或 `/status` 顶层
   `uaf_active/uaf_written`、嵌套 `uaf{...}`，App 三种都认；
   认不出 UAF 字段 App 不盲调 `/uaf-on` 防重复）。

## 结构

- `android/` App（arm64-v8a，minSdk 26 / target 34，v0.2.0）：
  首启解 data-uaf 到私有目录、档位按钮、悬浮面板、全部文件
  访问读双帧目录、悬浮窗权限守卫、自动拉起游戏、样本帧试算。
- `rust/uaf-mobile/` JNI 四接口 + 帧齐全校验 + `replay`
  回放一致性 bin（手写档对桌面 `uaf online` 候选分表严格全等）。
- `tools/validate_frame.py` 帧校验器；`tools/replay_compare.py`
  回放比对。
- `samples/game0_turn31.json` / `game0_finalScore.json` 合成
  样本帧（底本为 uaf-ai 单元测试帧补齐扩展段，非真机帧）。
- CI：回放一致性（手写档严格）→ Rust/Kotlin 单测 → NDK
  交叉编译 .so + assembleDebug 出 APK（正式 Release 附件）。

## 口径与许可

turn 0 基（0..=77）；搜索档候选分是 APEX CE，不是期望终局分；
数据为日服快照简中译名、版本未知、未与日服 master 对账
（引擎仓 `data/PROVENANCE.json`），强度结论不作官方口径宣称。
上游 umaai-uaf / umaai-next 均无 LICENSE 文件，署名/许可待确认。
只读观察、外部建议。未真机验证前首测别用主号。debug 签名：
覆盖安装若报签名不一致，先卸载旧版（外部帧目录不受影响）。

## 排查日志（v0.3.1 起）

日志保存在手机 `Download/uma_so/uaf/logs/uaf-日期.log`（按日分文件，
单文件超 2MB 轮转、最多留 7 个）。记录 App 版本、搜索档位、so 状态
变化、每帧文件名/来源/耗时/推荐摘要、异常；不记帧全文与账号信息。
出问题把当天日志文件发出来即可排查。未给全部文件访问权限时回退
App 内部目录，主界面状态行明示日志目录。

日志版 APK 以本仓 Latest Release 为准（v0.3.1）。
