//! 帧回放一致性工具（CI 桌面跑）：同一批帧逐帧喂手机决策库同一代码路径
//! （init_engine + handle_frame_json，即 JNI 之下的全部逻辑，含帧齐全
//! fail-closed 校验与终局帧分类），输出 JSONL，与桌面 `uaf online
//! --root <帧目录>` 基准逐帧比对（tools/replay_compare.py）。
//!
//! 用法：replay --data <engine/data> --frames <帧目录> --search-n <N> --out <文件>
//! 帧序：文件名 turn 升序、同回合后缀序；终局帧（*_finalScore.json）
//! 无 turn 段排最后。会话有状态，中途不 reset（终局帧自动重置运气）。
//! turn 0 基。
//!
//! 口径：手写档（search_n=0）候选分表确定性，与桌面逐项全等才过；
//! 搜索档种子含会话盐、采样估值，只报一致率（--report-only）。

use std::path::PathBuf;
use std::process::ExitCode;

fn arg_value(args: &[String], name: &str) -> Option<String> {
    args.windows(2)
        .find(|pair| pair[0] == name)
        .map(|pair| pair[1].clone())
}

/// 从文件名解析回合号：`game0_turn31.json` -> 32；终局帧无 turn -> 排最后。
fn turn_of(name: &str) -> i64 {
    let Some(pos) = name.find("turn") else {
        return i64::MAX;
    };
    let digits: String = name[pos + 4..]
        .chars()
        .skip_while(|c| !c.is_ascii_digit())
        .take_while(|c| c.is_ascii_digit())
        .collect();
    digits.parse().unwrap_or(i64::MAX)
}

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().collect();
    let (Some(data), Some(frames), Some(out)) = (
        arg_value(&args, "--data"),
        arg_value(&args, "--frames"),
        arg_value(&args, "--out"),
    ) else {
        eprintln!("用法: replay --data <dir> --frames <dir> --search-n <N> --out <file>");
        return ExitCode::FAILURE;
    };
    let search_n: usize = arg_value(&args, "--search-n")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);

    let mut files: Vec<PathBuf> = match std::fs::read_dir(&frames) {
        Ok(entries) => entries
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| p.extension().is_some_and(|ext| ext == "json"))
            .collect(),
        Err(err) => {
            eprintln!("读帧目录失败 {frames}: {err}");
            return ExitCode::FAILURE;
        }
    };
    files.sort_by(|a, b| {
        let (an, bn) = (
            a.file_name().unwrap_or_default().to_string_lossy(),
            b.file_name().unwrap_or_default().to_string_lossy(),
        );
        turn_of(&an).cmp(&turn_of(&bn)).then_with(|| an.cmp(&bn))
    });
    if files.is_empty() {
        eprintln!("帧目录为空: {frames}");
        return ExitCode::FAILURE;
    }

    if let Err(err) = uaf_mobile::init_engine(std::path::Path::new(&data), search_n, 0) {
        eprintln!("引擎初始化失败: {err:#}");
        return ExitCode::FAILURE;
    }

    let mut lines = String::new();
    let (mut decisions, mut finals, mut errors) = (0usize, 0usize, 0usize);
    for file in &files {
        let name = file
            .file_name()
            .unwrap_or_default()
            .to_string_lossy()
            .into_owned();
        let frame = match std::fs::read_to_string(file) {
            Ok(text) => text,
            Err(err) => {
                eprintln!("读帧失败 {name}: {err}");
                return ExitCode::FAILURE;
            }
        };
        let payload: serde_json::Value =
            serde_json::from_str(&uaf_mobile::handle_frame_json(&frame))
                .unwrap_or_else(|_| serde_json::json!({"type": "error", "message": "非 JSON 输出"}));
        match payload.get("type").and_then(|t| t.as_str()) {
            Some("decision") => decisions += 1,
            Some("final") => finals += 1,
            _ => errors += 1,
        }
        lines.push_str(&serde_json::json!({"file": name, "payload": payload}).to_string());
        lines.push('\n');
    }
    if let Err(err) = std::fs::write(&out, lines) {
        eprintln!("写输出失败 {out}: {err}");
        return ExitCode::FAILURE;
    }
    println!(
        "replay search_n={search_n} frames={} decision={decisions} final={finals} error={errors} -> {out}",
        files.len()
    );
    if errors > 0 {
        eprintln!("回放出现 error 帧，样本帧/装配口径有问题");
        return ExitCode::FAILURE;
    }
    ExitCode::SUCCESS
}
