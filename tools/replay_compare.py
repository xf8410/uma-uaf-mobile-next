#!/usr/bin/env python3
"""帧回放一致性比对：手机决策库 replay 输出 vs 桌面 uaf-cli online 基准。

口径：
- 手写档 search_n=0：候选分表确定性，逐帧 turn / candidate_descriptions /
  candidate_scores 全等才过（action_index 含种子采样，只报告不判失败）；
  终局帧 type/accepted 全等。
- 搜索档是采样估值（种子含会话盐）：只报动作一致率与首选分差，
  --report-only 时不失败。
- 分数口径：搜索档 candidate_scores 是 APEX CE（非期望终局分），
  手写档是启发式分；两边同口径才可比，本工具不跨档比。
- turn 0 基；桌面输出首行 connected 握手、末行 loop_finished 自动跳过。

用法: replay_compare.py <mobile.jsonl> <desktop.jsonl> [--report-only]
mobile 每行 {"file":..., "payload":{...}}；desktop 每行 payload 本体。
"""
import json
import sys


def load_mobile(path):
    rows = []
    for line in open(path, encoding="utf-8"):
        line = line.strip()
        if line:
            rows.append(json.loads(line)["payload"])
    return rows


def load_desktop(path):
    rows = []
    for line in open(path, encoding="utf-8"):
        line = line.strip()
        if not line:
            continue
        payload = json.loads(line)
        if payload.get("event") == "connected":
            continue
        extra = payload.get("scenario_extra") or {}
        if payload.get("type") == "final" and extra.get("reason") == "loop_finished":
            continue
        if payload.get("reason") == "loop_finished":
            continue
        rows.append(payload)
    return rows


def close(a, b):
    if a is None or b is None:
        return a is b
    return abs(a - b) <= 1e-6 * max(1.0, abs(a), abs(b))


def main():
    report_only = "--report-only" in sys.argv
    mobile = load_mobile(sys.argv[1])
    desktop = load_desktop(sys.argv[2])
    print(f"mobile={len(mobile)} desktop={len(desktop)}")
    if len(mobile) != len(desktop):
        print("FAIL 帧数不一致")
        return 0 if report_only else 1
    failures = 0
    agree = 0
    decisions = 0
    for i, (m, d) in enumerate(zip(mobile, desktop)):
        if m.get("type") != d.get("type"):
            print(f"[{i}] FAIL type mobile={m.get('type')} desktop={d.get('type')}")
            failures += 1
            continue
        if m.get("type") == "final":
            if m.get("accepted") != d.get("accepted"):
                print(f"[{i}] FAIL final accepted mobile={m.get('accepted')} desktop={d.get('accepted')}")
                failures += 1
            continue
        if m.get("type") != "decision":
            print(f"[{i}] FAIL 非决策帧 type={m.get('type')} mobile={m}")
            failures += 1
            continue
        decisions += 1
        if m.get("action_index") == d.get("action_index"):
            agree += 1
        if report_only:
            print(
                f"[{i}] turn={m.get('turn')} mobile_idx={m.get('action_index')} "
                f"desktop_idx={d.get('action_index')} mobile_score={m.get('score')} "
                f"desktop_score={d.get('score')}"
            )
            continue
        # 手写档严格：turn / 描述表 / 分数表全等
        if m.get("turn") != d.get("turn"):
            print(f"[{i}] FAIL turn mobile={m.get('turn')} desktop={d.get('turn')}")
            failures += 1
        if m.get("candidate_descriptions") != d.get("candidate_descriptions"):
            print(f"[{i}] FAIL candidate_descriptions 不一致")
            print(f"  mobile={m.get('candidate_descriptions')}")
            print(f"  desktop={d.get('candidate_descriptions')}")
            failures += 1
        ms, ds = m.get("candidate_scores") or [], d.get("candidate_scores") or []
        if len(ms) != len(ds) or not all(close(a, b) for a, b in zip(ms, ds)):
            print(f"[{i}] FAIL candidate_scores 不一致")
            print(f"  mobile={ms}")
            print(f"  desktop={ds}")
            failures += 1
        me = (m.get("scenario_extra") or {}).get("distilled_active")
        de = (d.get("scenario_extra") or {}).get("distilled_active")
        if me != de:
            print(f"[{i}] FAIL distilled_active mobile={me} desktop={de}")
            failures += 1
    if decisions:
        print(f"action agree {agree}/{decisions}")
    if failures:
        print(f"FAIL {failures} 处不一致")
        return 0 if report_only else 1
    print("OK 回放一致")
    return 0


if __name__ == "__main__":
    sys.exit(main())
