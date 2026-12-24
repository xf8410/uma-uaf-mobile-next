//! uaf-mobile：UAF（scenarioId=7）真决策引擎接线
//! （JNI init / handle_frame / reset / last_error）。
//!
//! 决策本体复用 `uaf_ai::OnlineSession::decide_frame`（上游
//! LaplaceTor/umaai-uaf 最新机制，经 fork xf8410/umaai-uaf master
//! 8fe7865 内嵌），不重写机制口径。装配与桌面 `uaf-cli online`
//! 一致：`Data::init` + `ai_config.toml`（无覆盖层）+
//! `UafData::load` + `uaf_config.toml`（仅 `search_n` 由档位覆盖）+
//! 蒸馏头严格加载（`use_distilled=true` 时缺失/退化报错，不静默
//! 回退）+ 凉花 `friend_chara_id=9044` + 每帧派生种子
//! （会话盐 + 帧序号 + 帧内容哈希，同桌面口径）。
//!
//! 帧纪律（fail-closed）：顶层 `baseGame`（scenarioId=7）+
//! `uaf_*`/`lianghua_*` 扩展段必须齐全才决策——上游还原层对缺失
//! 扩展段静默用默认账本，手机层先拒，绝不拿默认状态出推荐。
//! 终局帧（无 baseGame、scenarioId=7）走 `handle_final_frame`
//! 并重置运气会话；`islegal=false` 明示不决策。未初始化 / 帧
//! 错误 / panic 一律 error JSON，绝不冒充推荐。
//!
//! 口径：turn 0 基（0..=77，共 78 回合）；搜索档候选分是 APEX
//! 确定性等价分（CE），不是期望终局分；运气只输出上游
//! `scenario_extra.luck`（p90/luck_z/quit），无三笔账不编。

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

use anyhow::{Context, Result};
use jni::objects::{JObject, JString};
use jni::sys::{jboolean, jint, jstring};
use jni::JNIEnv;
use serde_json::{json, Value};
use uaf_ai::OnlineSession;
use uaf_core::heads::distilled_head::DistilledPolicy;
use uaf_core::{UafConfig, UafData};
use umaai::protocol::BaseParams;

/// 档位：默认 8192 与上游生产配置同档，可降档（状态行明示耗时）。
pub const SEARCH_TIERS: [u32; 6] = [0, 512, 1024, 2048, 4096, 8192];
pub const DEFAULT_SEARCH_N: usize = 8192;
pub const TARGET_THREADS: usize = 8;
pub const SCENARIO_ID: u32 = 7;
pub const TOTAL_TURNS: i32 = 78;
/// 日服 UAF 友人：都留岐凉花 chara 9044（SSR 卡 30188，默认组含 301884）。
pub const FRIEND_CHARA_ID: u32 = 9044;

/// data_dir/search_n/threads 为装配留档（换档重 init 时核对口径）。
#[allow(dead_code)]
struct Engine {
    session: OnlineSession,
    cfg: umaai::Config,
    race_grades: Vec<i32>,
    config: UafConfig,
    data: Arc<UafData>,
    distilled: Option<Arc<DistilledPolicy>>,
    data_dir: PathBuf,
    search_n: usize,
    threads: usize,
    salt: u64,
    frame_seq: u64,
}

static ENGINE: Mutex<Option<Engine>> = Mutex::new(None);
static LAST_ERROR: Mutex<String> = Mutex::new(String::new());

fn set_last_error(msg: String) {
    if let Ok(mut slot) = LAST_ERROR.lock() {
        *slot = msg;
    }
}

/// 最近一次初始化 / 重置失败原因（成功后为空串）。
pub fn last_error() -> String {
    LAST_ERROR.lock().map(|s| s.clone()).unwrap_or_default()
}

/// 搜索线程：8 核运行，上限按设备核心数（rayon 全局池，搜索并行走全局池）。
fn default_threads() -> usize {
    std::thread::available_parallelism()
        .map(|n| n.get().clamp(1, TARGET_THREADS))
        .unwrap_or(TARGET_THREADS)
}

fn session_salt() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0x5541_465F_5345_4544, |d| d.as_nanos() as u64)
}

/// 每帧派生非零搜索种子（同桌面 `uaf-cli online` 口径：会话盐 +
/// 帧序号 + 帧内容 FNV-1a 哈希，避免全回合写死 seed=0）。
pub fn derive_online_seed(salt: u64, frame_seq: u64, frame_contents: &str) -> u64 {
    let mut h: u64 =
        0xcbf2_9ce4_8422_2325 ^ salt ^ frame_seq.wrapping_mul(0x9E37_79B9_7F4A_7C15);
    for &b in frame_contents.as_bytes() {
        h ^= u64::from(b);
        h = h.wrapping_mul(0x0000_0100_0000_01b3);
    }
    if h == 0 {
        1
    } else {
        h
    }
}

/// 蒸馏头严格加载（同桌面口径）：`use_distilled=true` 时缺失/退化
/// 直接报错，不静默回退纯手写。
fn load_distilled_if_enabled(
    uaf_cfg: &UafConfig,
    data_dir: &Path,
) -> Result<Option<Arc<DistilledPolicy>>> {
    if !uaf_cfg.trainer.use_distilled {
        return Ok(None);
    }
    let policy = DistilledPolicy::load_optional(data_dir)
        .context("载入蒸馏残差头失败")?
        .ok_or_else(|| anyhow::anyhow!("use_distilled=true 但 distilled_apex.toml 缺失"))?;
    // 上游 8fe7865 已删 state_path_is_dead()；用全零策略等值判退化
    if *policy == DistilledPolicy::zeros() {
        anyhow::bail!("distilled_apex.toml 权重全零，退化，拒绝启用");
    }
    Ok(Some(policy))
}

/// 装配真引擎会话。`data_dir` 须含引擎 `data/` 全套文件
/// （ai_config.toml / uaf_config.toml / scenario_uaf.json /
/// distilled_apex.toml / 静态表等，CI 从引擎仓 data/ 拷入 assets
/// 的 data-uaf 分目录，首启解到 App 私有目录）。
/// `threads = 0` 用默认 8 核（上限设备核心数）；rayon 全局池只建
/// 一次，换档重建会话不换池。
pub fn init_engine(data_dir: &Path, search_n: usize, threads: usize) -> Result<()> {
    let threads = if threads == 0 {
        default_threads()
    } else {
        threads
    };
    // 全局池已建时 build_global 报错，忽略（沿用首次线程数）。
    let _ = rayon::ThreadPoolBuilder::new()
        .num_threads(threads)
        .build_global();

    umaai_core::Data::init(data_dir)?;
    let cfg = umaai::Config::load_from_data_root(data_dir, None)
        .context("载入引擎配置 ai_config.toml 失败")?;
    let race_grades = cfg.race_grades()?.to_vec();
    let data = Arc::new(UafData::load(data_dir).context("载入剧本数据失败")?);
    anyhow::ensure!(
        data.scenario_id == SCENARIO_ID as i32,
        "剧本数据 scenario_id={} 不是 UAF(7)",
        data.scenario_id
    );
    let mut uaf_cfg = UafConfig::load(data_dir.join("uaf_config.toml"), None)
        .context("载入剧本配置 uaf_config.toml 失败")?;
    // 档位只覆盖 search_n，其余（APEX/skill_eval/value/蒸馏开关）
    // 全按上游生产配置，不在手机层改口径。
    uaf_cfg.search.search_n = search_n;
    let distilled = load_distilled_if_enabled(&uaf_cfg, data_dir)?;
    let session = OnlineSession::new(TOTAL_TURNS).context("装配 OnlineSession 失败")?;

    let mut slot = ENGINE.lock().map_err(|_| anyhow::anyhow!("引擎锁中毒"))?;
    *slot = Some(Engine {
        session,
        cfg,
        race_grades,
        config: uaf_cfg,
        data,
        distilled,
        data_dir: data_dir.to_path_buf(),
        search_n,
        threads,
        salt: session_salt(),
        frame_seq: 0,
    });
    set_last_error(String::new());
    Ok(())
}

/// 帧分类：回合决策帧 / 终局帧 / 明示不决策帧。
#[derive(Debug, PartialEq)]
pub enum FrameClass {
    Turn,
    Final,
    Info { turn: i64, reason: String },
}

fn int_array(v: Option<&Value>, len: usize, lo: i64, hi: i64) -> bool {
    match v.and_then(Value::as_array) {
        Some(a) => {
            a.len() == len
                && a.iter()
                    .all(|x| x.as_i64().is_some_and(|n| (lo..=hi).contains(&n)))
        }
        None => false,
    }
}


/// 首帧对账派生（2026-12-25 真机 frame-t1-5 + 日志）：
/// so 3.32.9 帧只有 baseGame/uaf_trainingColor/uaf_trainingLevel/
/// uaf_winHistory/uaf_xiangtanRemain + raw_scenario，App 因此拒绝。
/// raw 内实物足够派生缺段，不填猜测默认值：
/// - personDistribution：home_info 当前五槽 training_partner_array，
///   target_id 1..=6 为卡组位（转 0..=5），102 理事长/103 记者/
///   111 非卡凉花（master single_mode_unique_chara scenario7 实物）；
///   未知 partner id 不派生，继续 fail-closed。
/// - uaf_buffActivated：三色等级总和 /50 档（master stance
///   total_sport_rank=50..500、引擎 check_new_buff 同口径）；
///   uaf_buffNum：effected_stance_array 按 stance_id 百位 genre
///   （101..110/201..210/301..310）汇总 remain_count。
/// - lianghua：卡组含 30188/10104 时取其 evaluation_info
///   story_step=已用出行、is_outing 或 story_step>0 为已解锁 stage2，
///   否则 stage0；无凉花卡为 0/0（非卡人头口径）。
///   候选口径待核（2026-12-25 t34 帧）：story_step=5 时出行命令
///   401 仍 is_enable=1，story_step 可能含点击/解锁段（used=step-2）；
///   无下一帧实物不改映射，见 UAF-T34-FRAME.md。
/// - uaf_rankGainIncreased（上回合未训练）：turn<=1 确定 false；
///   其余跨帧派生（与 so 3.32.10 同口径）：上一帧 turn-1 且三色
///   等级总和未涨=true、涨了=false；中途首帧无证据不派生。
/// - persons：evaluation 羁绊 + home tips_event_partner 标记 hint。

/// 跨帧 rankGain 证据：(turn, 三色等级总和, 该帧 rankGain)。
static PREV_FRAME: Mutex<Option<(i64, i64, Option<bool>)>> = Mutex::new(None);

fn derive_rank_gain(
    prev: Option<(i64, i64, Option<bool>)>,
    turn: i64,
    level_sum: i64,
) -> Option<bool> {
    if turn <= 1 {
        return Some(false);
    }
    let (prev_turn, prev_sum, prev_flag) = prev?;
    if prev_turn == turn {
        prev_flag
    } else if prev_turn == turn - 1 {
        Some(level_sum <= prev_sum)
    } else {
        None
    }
}

pub fn normalize_raw_frame(frame_json: &str) -> String {
    let Ok(mut root) = serde_json::from_str::<Value>(frame_json) else {
        return frame_json.to_string();
    };
    let Some(obj) = root.as_object_mut() else { return frame_json.to_string() };
    let Some(raw) = obj.get("raw_scenario").cloned() else { return frame_json.to_string() };
    let home_cmds = raw.pointer("/home_info/command_info_array")
        .and_then(Value::as_array).cloned().unwrap_or_default();
    let sport_cmd = |cid: i64| -> Option<(i64, i64)> {
        let (c, t) = (cid / 100 - 20, cid % 100);
        ((1..=3).contains(&c) && (1..=5).contains(&t)).then_some((c, t))
    };
    if !obj.contains_key("personDistribution") {
        let mut rows: [Option<Vec<i64>>; 5] = Default::default();
        let mut ok = true;
        for item in &home_cmds {
            let Some(cid) = item.get("command_id").and_then(Value::as_i64) else { continue };
            let Some((_, target)) = sport_cmd(cid) else { continue };
            let Some(partners) = item.get("training_partner_array").and_then(Value::as_array) else { ok = false; break };
            let mut row = Vec::new();
            for pid in partners {
                match pid.as_i64() {
                    Some(1..=6) => row.push(pid.as_i64().unwrap() - 1),
                    Some(102) | Some(103) | Some(111) => row.push(pid.as_i64().unwrap()),
                    _ => { ok = false; break; }
                }
            }
            if !ok { break; }
            rows[(target - 1) as usize] = Some(row);
        }
        if ok && rows.iter().all(Option::is_some) {
            obj.insert("personDistribution".into(), json!(rows.into_iter().map(Option::unwrap).collect::<Vec<_>>()));
        }
    }
    if !obj.contains_key("uaf_buffActivated") {
        if let Some(levels) = obj.get("uaf_trainingLevel").and_then(Value::as_array) {
            if levels.len() == 15 && levels.iter().all(|x| x.as_i64().is_some()) {
                let act: Vec<i64> = (0..3).map(|c| {
                    let total: i64 = levels[c*5..c*5+5].iter().filter_map(Value::as_i64).sum();
                    (total / 50).min(10)
                }).collect();
                obj.insert("uaf_buffActivated".into(), json!(act));
            }
        }
    }
    if !obj.contains_key("uaf_buffNum") {
        if let Some(stances) = raw.pointer("/sport_data_set/effected_stance_array").and_then(Value::as_array) {
            let mut num = [0i64; 3]; let mut ok = true;
            for st in stances {
                let (Some(id), Some(remain)) = (st.get("stance_id").and_then(Value::as_i64),
                    st.get("remain_count").and_then(Value::as_i64)) else { ok = false; break };
                let genre = id / 100; let tier = id % 100;
                if !(1..=3).contains(&genre) || !(1..=10).contains(&tier) || remain < 0 { ok = false; break; }
                num[(genre - 1) as usize] += remain;
            }
            if ok { obj.insert("uaf_buffNum".into(), json!(num)); }
        }
    }
    let evals = raw.pointer("/chara_subset/evaluation_info_array")
        .and_then(Value::as_array).cloned().unwrap_or_default();
    if !obj.contains_key("lianghua_outgoingUsed") || !obj.contains_key("lianghua_outgoingStage") {
        let cards: Vec<i64> = obj.get("baseGame").and_then(|b| b.get("cardId")).and_then(Value::as_array)
            .map(|a| a.iter().filter_map(Value::as_i64).collect()).unwrap_or_default();
        let pos = cards.iter().position(|id| *id == 30188 || *id == 10104);
        let (used, stage) = match pos {
            None => (0, 0),
            Some(i) => {
                let ev = evals.iter().find(|e| e.get("target_id").and_then(Value::as_i64) == Some(i as i64 + 1));
                match ev {
                    Some(ev) => {
                        let used = ev.get("story_step").and_then(Value::as_i64).unwrap_or(-1);
                        let outing = ev.get("is_outing").and_then(Value::as_i64).unwrap_or(0);
                        (used, if used > 0 || outing != 0 { 2 } else { 0 })
                    }
                    None => (-1, -1),
                }
            }
        };
        if (0..=5).contains(&used) {
            obj.entry("lianghua_outgoingUsed").or_insert(json!(used));
            obj.entry("lianghua_outgoingStage").or_insert(json!(stage));
        }
    }
    {
        let turn = obj.get("baseGame").and_then(|b| b.get("turn")).and_then(Value::as_i64);
        let level_sum = obj.get("uaf_trainingLevel").and_then(Value::as_array)
            .filter(|a| a.len() == 15 && a.iter().all(|x| x.as_i64().is_some()))
            .map(|a| a.iter().filter_map(Value::as_i64).sum::<i64>());
        if let (Some(turn), Some(level_sum)) = (turn, level_sum) {
            let existing = obj.get("uaf_rankGainIncreased").and_then(Value::as_bool);
            let flag = existing.or_else(|| {
                let prev = PREV_FRAME.lock().ok().and_then(|s| *s);
                derive_rank_gain(prev, turn, level_sum)
            });
            if let Some(flag) = flag {
                obj.entry("uaf_rankGainIncreased").or_insert(json!(flag));
            }
            if let Ok(mut slot) = PREV_FRAME.lock() {
                let keep = match *slot {
                    Some((t, _, f)) if t == turn => flag.or(f),
                    _ => flag,
                };
                *slot = Some((turn, level_sum, keep));
            }
        }
    }
    if !obj.contains_key("persons") && !evals.is_empty() {
        let mut hints = [false; 6];
        for item in &home_cmds {
            if let Some(tips) = item.get("tips_event_partner_array").and_then(Value::as_array) {
                for pid in tips { if let Some(1..=6) = pid.as_i64() { hints[(pid.as_i64().unwrap()-1) as usize] = true; } }
            }
        }
        let persons: Vec<Value> = (1..=6i64).map(|target| {
            let friendship = evals.iter()
                .find(|e| e.get("target_id").and_then(Value::as_i64) == Some(target))
                .and_then(|e| e.get("evaluation")).and_then(Value::as_i64).unwrap_or(0);
            json!({"friendship": friendship, "is_hint": hints[(target-1) as usize]})
        }).collect();
        obj.insert("persons".into(), json!(persons));
    }
    root.to_string()
}

/// 帧齐全校验（fail-closed）：顶层 baseGame + uaf_* 扩展段齐全且
/// 形态合法才放行决策；缺失/非法逐项列出，不拿默认账本冒充。
/// persons / skillHints 可选（缺失走上游静态先验，口径已登记）。
pub fn classify_frame(frame_json: &str) -> Result<FrameClass, String> {
    let normalized = normalize_raw_frame(frame_json);
    let root: Value =
        serde_json::from_str(&normalized).map_err(|e| format!("帧不是合法 JSON：{e}"))?;
    let obj = root
        .as_object()
        .ok_or_else(|| "帧顶层不是 JSON 对象".to_string())?;
    let base = match obj.get("baseGame").and_then(Value::as_object) {
        Some(b) => b,
        None => {
            // 终局帧形态：无 baseGame、顶层 scenarioId + fiveStatus。
            return match obj.get("scenarioId").and_then(Value::as_i64) {
                Some(7) if obj.get("fiveStatus").is_some_and(Value::is_array) => {
                    Ok(FrameClass::Final)
                }
                Some(id) => Err(format!("帧 scenarioId={id} 不是 UAF(7)，拒绝决策")),
                None => Err("帧缺 baseGame（也不是终局帧），拒绝决策".to_string()),
            };
        }
    };
    let mut problems: Vec<String> = Vec::new();
    match base.get("scenarioId").and_then(Value::as_i64) {
        Some(7) => {}
        Some(id) => return Err(format!("帧 scenarioId={id} 不是 UAF(7)，串剧本拒绝决策")),
        None => problems.push("baseGame.scenarioId 缺失".to_string()),
    }
    let turn = base.get("turn").and_then(Value::as_i64);
    match turn {
        Some(t) if (0..=77).contains(&t) => {}
        _ => problems.push("baseGame.turn 缺失或不在 0..=77".to_string()),
    }
    if base.get("islegal") == Some(&Value::Bool(false)) {
        return Ok(FrameClass::Info {
            turn: turn.unwrap_or(-1),
            reason: "islegal=false（事件/比赛/结算中间态），本帧不决策".to_string(),
        });
    }
    // 中间态帧（2026-12-25 t34 实物）：五项训练命令全 is_enable=0、
    // 人头全空、仅出行命令 401 启用——事件/出行流程中，不是决策点。
    // 旧逻辑会拿空人头分布出推荐，或因 rankGain 缺失误报帧不齐全。
    if let Some(cmds) = obj.get("raw_scenario")
        .and_then(|r| r.get("home_info"))
        .and_then(|h| h.get("command_info_array"))
        .and_then(Value::as_array)
    {
        let trainings: Vec<&Value> = cmds.iter().filter(|c| {
            c.get("command_id").and_then(Value::as_i64)
                .is_some_and(|cid| (2101..=2305).contains(&cid) && (1..=5).contains(&(cid % 100)))
        }).collect();
        if trainings.len() == 5
            && trainings.iter().all(|c| c.get("is_enable").and_then(Value::as_i64) == Some(0))
        {
            return Ok(FrameClass::Info {
                turn: turn.unwrap_or(-1),
                reason: "五项训练全 is_enable=0（事件/出行中间态），本帧不决策，等下一决策帧".to_string(),
            });
        }
    }
    // 无 raw 时的兜底：决策点 6 张卡必分布在五槽，全空必是中间态。
    if let Some(dist) = obj.get("personDistribution").and_then(Value::as_array) {
        if dist.len() == 5
            && dist.iter().all(|r| r.as_array().is_some_and(|a| a.is_empty()))
        {
            return Ok(FrameClass::Info {
                turn: turn.unwrap_or(-1),
                reason: "personDistribution 五槽全空（中间态），本帧不决策，等下一决策帧".to_string(),
            });
        }
    }
    if !int_array(base.get("cardId"), 6, 1, i64::MAX) {
        problems.push("baseGame.cardId 应为 6 张卡".to_string());
    }
    let ext = |key: &str| obj.get(key);
    if !int_array(ext("uaf_trainingColor"), 5, 1, 3) {
        problems.push("uaf_trainingColor 应为 5 项且每项 1..=3（蓝/红/黄）".to_string());
    }
    if !int_array(ext("uaf_trainingLevel"), 15, 0, 100) {
        problems.push("uaf_trainingLevel 应为 15 项（三色×五项）且每项 0..=100".to_string());
    }
    let win_ok = ext("uaf_winHistory")
        .and_then(Value::as_array)
        .is_some_and(|a| {
            a.len() == 75 && a.iter().all(|x| x.is_boolean() || x.is_number())
        });
    if !win_ok {
        problems.push("uaf_winHistory 应为 75 项（5届×三色×五项）".to_string());
    }
    if !matches!(ext("lianghua_outgoingUsed").and_then(Value::as_i64), Some(0..=5)) {
        problems.push("lianghua_outgoingUsed 应为 0..=5".to_string());
    }
    if !matches!(ext("lianghua_outgoingStage").and_then(Value::as_i64), Some(0..=2)) {
        problems.push("lianghua_outgoingStage 应为 0..=2".to_string());
    }
    if !ext("uaf_rankGainIncreased").is_some_and(Value::is_boolean) {
        problems.push("uaf_rankGainIncreased 应为布尔".to_string());
    }
    if !matches!(ext("uaf_xiangtanRemain").and_then(Value::as_i64), Some(0..=3)) {
        problems.push("uaf_xiangtanRemain 应为 0..=3".to_string());
    }
    if !int_array(ext("uaf_buffActivated"), 3, 0, i64::MAX) {
        problems.push("uaf_buffActivated 应为 3 项".to_string());
    }
    if !int_array(ext("uaf_buffNum"), 3, 0, i64::MAX) {
        problems.push("uaf_buffNum 应为 3 项".to_string());
    }
    let dist_ok = ext("personDistribution")
        .and_then(Value::as_array)
        .is_some_and(|a| a.len() == 5 && a.iter().all(Value::is_array));
    if !dist_ok {
        problems.push("personDistribution 应为 5 行数组".to_string());
    }
    if problems.is_empty() {
        Ok(FrameClass::Turn)
    } else {
        Err(format!(
            "UAF 帧不齐全（fail-closed 拒绝决策）：{}",
            problems.join("；")
        ))
    }
}

/// 喂一帧 JSON 返回决策 JSON（引擎信封十字段原样）。
/// 未初始化 / 帧不齐全 / 引擎 panic 一律 error JSON，fail-closed。
pub fn handle_frame_json(frame_json: &str) -> String {
    let normalized = normalize_raw_frame(frame_json);
    let frame_json = normalized.as_str();
    let class = match classify_frame(frame_json) {
        Ok(c) => c,
        Err(msg) => return error_json(&msg),
    };
    if let FrameClass::Info { turn, reason } = class {
        return json!({
            "type": "info",
            "turn": turn,
            "scenario": "uaf",
            "reason": reason,
        })
        .to_string();
    }
    let mut slot = match ENGINE.lock() {
        Ok(slot) => slot,
        Err(_) => return error_json("引擎锁中毒，请重启 App"),
    };
    let engine = match slot.as_mut() {
        Some(engine) => engine,
        None => return error_json("决策库未初始化（先调 nativeInit）"),
    };
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<Value> {
        match class {
            FrameClass::Final => engine.session.handle_final_frame(frame_json, SCENARIO_ID),
            FrameClass::Turn => {
                let extra_count = engine.cfg.inherit().extra_count;
                let race_grades = engine.race_grades.clone();
                let config = engine.config.clone();
                let data = engine.data.clone();
                let distilled = engine.distilled.clone();
                engine.frame_seq = engine.frame_seq.wrapping_add(1);
                let seed = derive_online_seed(engine.salt, engine.frame_seq, frame_json);
                let params = BaseParams {
                    extra_count,
                    race_grades: &race_grades,
                    friend_chara_id: FRIEND_CHARA_ID,
                    friend_first_event: 0,
                };
                engine
                    .session
                    .decide_frame(frame_json, &params, &config, data, distilled, seed)
            }
            FrameClass::Info { .. } => unreachable!("info 帧已在上方返回"),
        }
    }));
    match result {
        Ok(Ok(value)) => value.to_string(),
        Ok(Err(err)) => error_json(&format!("{err:#}")),
        Err(_) => error_json("引擎处理帧时 panic，已拦截；请重置会话"),
    }
}

/// 重置会话（新一局）：运气追踪清零、帧序号清零、换会话盐。
/// 档位/数据不变；换档走重新 init。
pub fn reset_engine() -> Result<()> {
    let mut slot = ENGINE.lock().map_err(|_| anyhow::anyhow!("引擎锁中毒"))?;
    let engine = slot
        .as_mut()
        .ok_or_else(|| anyhow::anyhow!("决策库未初始化，无法重置"))?;
    engine.session.reset().context("重置运气会话失败")?;
    engine.frame_seq = 0;
    engine.salt = session_salt();
    set_last_error(String::new());
    Ok(())
}

fn error_json(message: &str) -> String {
    umaai::protocol::error_payload("uaf", message).to_string()
}

fn jstring_to_string(env: &mut JNIEnv, value: &JString) -> String {
    env.get_string(value)
        .map(|s| s.into())
        .unwrap_or_default()
}

fn string_to_jstring(env: &mut JNIEnv, value: String) -> jstring {
    match env.new_string(value) {
        Ok(s) => s.into_raw(),
        Err(_) => JObject::null().into_raw(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_xf8410_uaf_NativeBridge_nativeInit(
    mut env: JNIEnv,
    _this: JObject,
    data_dir: JString,
    search_n: jint,
) -> jboolean {
    let dir = jstring_to_string(&mut env, &data_dir);
    let search_n = usize::try_from(search_n).unwrap_or(0);
    match catch_unwind(AssertUnwindSafe(|| {
        init_engine(Path::new(&dir), search_n, 0)
    })) {
        Ok(Ok(())) => 1,
        Ok(Err(err)) => {
            set_last_error(format!("{err:#}"));
            0
        }
        Err(_) => {
            set_last_error("引擎初始化 panic，已拦截".to_string());
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_xf8410_uaf_NativeBridge_nativeHandleFrame(
    mut env: JNIEnv,
    _this: JObject,
    frame_json: JString,
) -> jstring {
    let frame = jstring_to_string(&mut env, &frame_json);
    let out = handle_frame_json(&frame);
    string_to_jstring(&mut env, out)
}

#[no_mangle]
pub extern "system" fn Java_com_xf8410_uaf_NativeBridge_nativeReset(
    _env: JNIEnv,
    _this: JObject,
) {
    if let Err(err) = reset_engine() {
        set_last_error(format!("{err:#}"));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_xf8410_uaf_NativeBridge_nativeLastError(
    mut env: JNIEnv,
    _this: JObject,
) -> jstring {
    string_to_jstring(&mut env, last_error())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn complete_frame() -> Value {
        json!({
            "baseGame": {
                "scenarioId": 7, "turn": 32,
                "cardId": [302424, 302464, 302484, 302564, 301884, 302644]
            },
            "uaf_trainingColor": [1, 1, 2, 2, 3],
            "uaf_trainingLevel": [20,20,20,20,20,15,15,15,15,15,10,10,10,10,10],
            "uaf_winHistory": vec![0; 75],
            "lianghua_outgoingUsed": 0,
            "lianghua_outgoingStage": 0,
            "uaf_rankGainIncreased": true,
            "uaf_xiangtanRemain": 2,
            "uaf_buffActivated": [2, 1, 1],
            "uaf_buffNum": [2, 0, 1],
            "personDistribution": [[0, 102], [103], [111], [], []]
        })
    }

    #[test]
    fn complete_frame_is_turn() {
        assert_eq!(
            classify_frame(&complete_frame().to_string()),
            Ok(FrameClass::Turn)
        );
    }


    #[test]
    fn raw_first_frame_derived_and_classified() {
        // 真机首帧形态（脱敏构造）：缺 6 段、raw_scenario 齐全
        let f = json!({
            "baseGame": {"scenarioId":7,"turn":1,"cardId":[30188,30311,30165,30322,30264,30289]},
            "uaf_trainingColor":[2,2,3,1,1],
            "uaf_trainingLevel":vec![1;15],
            "uaf_winHistory":vec![0;75],
            "uaf_xiangtanRemain":3,
            "raw_scenario":{
                "sport_data_set":{"effected_stance_array":[]},
                "home_info":{"command_info_array":[
                    {"command_id":2201,"training_partner_array":[2],"tips_event_partner_array":[]},
                    {"command_id":2202,"training_partner_array":[5],"tips_event_partner_array":[]},
                    {"command_id":2303,"training_partner_array":[4,102],"tips_event_partner_array":[]},
                    {"command_id":2104,"training_partner_array":[],"tips_event_partner_array":[]},
                    {"command_id":2105,"training_partner_array":[1,3,6],"tips_event_partner_array":[1]}
                ]},
                "chara_subset":{"evaluation_info_array":[
                    {"target_id":1,"evaluation":25,"is_outing":0,"story_step":0},
                    {"target_id":2,"evaluation":35,"is_outing":0,"story_step":0}
                ]}
            }
        });
        let n: Value = serde_json::from_str(&normalize_raw_frame(&f.to_string())).unwrap();
        assert_eq!(n["personDistribution"], json!([[1],[4],[3,102],[],[0,2,5]]));
        assert_eq!(n["uaf_buffActivated"], json!([0,0,0]));
        assert_eq!(n["uaf_buffNum"], json!([0,0,0]));
        assert_eq!(n["lianghua_outgoingUsed"], json!(0));
        assert_eq!(n["lianghua_outgoingStage"], json!(0));
        assert_eq!(n["uaf_rankGainIncreased"], json!(false));
        assert_eq!(n["persons"][0]["is_hint"], json!(true));
        assert_eq!(classify_frame(&f.to_string()), Ok(FrameClass::Turn));
    }

    #[test]
    fn t34_intermediate_frame_info_and_buff_derived() {
        // 真机 frame-t34-2 形态（脱敏构造）：三色总和 164/131/230，
        // effected stance 仅 103 remain1，相谈 0，凉花 story_step=5，
        // 五项训练全 is_enable=0 人头全空、出行 401 启用。
        let levels = json!([23,35,27,47,32,16,35,21,28,31,49,52,42,31,56]);
        let cmds: Vec<Value> = [2301, 2202, 2203, 2304, 2305].iter().map(|cid| json!({
            "command_id": cid, "is_enable": 0,
            "training_partner_array": [], "tips_event_partner_array": []
        })).chain([json!({"command_id": 401, "is_enable": 1,
            "training_partner_array": [], "tips_event_partner_array": []})]).collect();
        let f = json!({
            "baseGame": {"scenarioId":7,"turn":34,"cardId":[30188,30311,30165,30322,30264,30289]},
            "uaf_trainingColor":[3,2,2,3,3],
            "uaf_trainingLevel":levels,
            "uaf_winHistory":vec![0;75],
            "uaf_xiangtanRemain":0,
            "raw_scenario":{
                "sport_data_set":{"effected_stance_array":[{"stance_id":103,"remain_count":1}]},
                "home_info":{"command_info_array":cmds},
                "chara_subset":{"evaluation_info_array":[
                    {"target_id":1,"evaluation":100,"is_outing":1,"story_step":5}
                ]}
            }
        });
        let n: Value = serde_json::from_str(&normalize_raw_frame(&f.to_string())).unwrap();
        assert_eq!(n["uaf_buffActivated"], json!([3,2,4]));
        assert_eq!(n["uaf_buffNum"], json!([1,0,0]));
        assert_eq!(n["lianghua_outgoingStage"], json!(2));
        match classify_frame(&f.to_string()) {
            Ok(FrameClass::Info { turn, reason }) => {
                assert_eq!(turn, 34);
                assert!(reason.contains("中间态"), "{reason}");
            }
            other => panic!("应为 Info 中间态，实际 {other:?}"),
        }
    }

    #[test]
    fn t33_decision_frame_distribution_derived() {
        // 真机 frame-t33-1 形态：决策帧 is_enable=1，速槽 partners
        // [2,6,103]、智槽 [1,3,4,5]，颜色 [3,1,1,1,2]，相谈 0。
        let levels = json!([23,35,27,47,32,16,35,21,28,31,49,52,42,31,56]);
        let f = json!({
            "baseGame": {"scenarioId":7,"turn":33,"cardId":[30188,30311,30165,30322,30264,30289]},
            "uaf_trainingColor":[3,1,1,1,2],
            "uaf_trainingLevel":levels,
            "uaf_winHistory":vec![0;75],
            "uaf_xiangtanRemain":0,
            "raw_scenario":{
                "sport_data_set":{"effected_stance_array":[{"stance_id":103,"remain_count":1}]},
                "home_info":{"command_info_array":[
                    {"command_id":2301,"is_enable":1,"training_partner_array":[2,6,103],"tips_event_partner_array":[2,6]},
                    {"command_id":2102,"is_enable":1,"training_partner_array":[],"tips_event_partner_array":[]},
                    {"command_id":2103,"is_enable":1,"training_partner_array":[],"tips_event_partner_array":[]},
                    {"command_id":2104,"is_enable":1,"training_partner_array":[],"tips_event_partner_array":[]},
                    {"command_id":2205,"is_enable":1,"training_partner_array":[1,3,4,5],"tips_event_partner_array":[3,4,5]}
                ]},
                "chara_subset":{"evaluation_info_array":[
                    {"target_id":1,"evaluation":100,"is_outing":1,"story_step":5}
                ]}
            }
        });
        let n: Value = serde_json::from_str(&normalize_raw_frame(&f.to_string())).unwrap();
        assert_eq!(n["personDistribution"], json!([[1,5,103],[],[],[],[0,2,3,4]]));
        assert_eq!(n["uaf_buffActivated"], json!([3,2,4]));
        assert_eq!(n["uaf_buffNum"], json!([1,0,0]));
        assert_eq!(n["persons"][0]["is_hint"], json!(false));
        assert_eq!(n["persons"][1]["is_hint"], json!(true));
    }

    #[test]
    fn rank_gain_cross_frame_derivation() {
        assert_eq!(derive_rank_gain(None, 1, 15), Some(false));
        assert_eq!(derive_rank_gain(None, 34, 525), None);
        assert_eq!(derive_rank_gain(Some((33, 525, None)), 34, 525), Some(true));
        assert_eq!(derive_rank_gain(Some((33, 500, None)), 34, 525), Some(false));
        assert_eq!(derive_rank_gain(Some((34, 525, Some(true))), 34, 525), Some(true));
        assert_eq!(derive_rank_gain(Some((30, 500, None)), 34, 525), None);
    }

    #[test]
    fn missing_extension_rejected_fail_closed() {
        let mut f = complete_frame();
        f.as_object_mut().unwrap().remove("uaf_winHistory");
        let err = classify_frame(&f.to_string()).unwrap_err();
        assert!(err.contains("uaf_winHistory"), "{err}");
        assert!(err.contains("fail-closed"), "{err}");
    }

    #[test]
    fn wrong_scenario_rejected() {
        let mut f = complete_frame();
        f["baseGame"]["scenarioId"] = json!(15);
        assert!(classify_frame(&f.to_string())
            .unwrap_err()
            .contains("不是 UAF(7)"));
    }

    #[test]
    fn final_frame_classified() {
        let f = json!({"scenarioId": 7, "fiveStatus": [1,2,3,4,5], "turn": 77});
        assert_eq!(classify_frame(&f.to_string()), Ok(FrameClass::Final));
    }

    #[test]
    fn seed_nonzero_and_frame_sensitive() {
        let a = derive_online_seed(42, 1, "frame-a");
        let b = derive_online_seed(42, 1, "frame-b");
        assert_ne!(a, 0);
        assert_ne!(a, b);
        assert_eq!(a, derive_online_seed(42, 1, "frame-a"));
    }
}
