#!/usr/bin/env python3
"""UAF(7) 帧齐全校验器：与 App 内 Rust classify_frame 同口径（fail-closed）。

用法: validate_frame.py <frame.json> [...]
回合帧要求顶层 baseGame(scenarioId=7, turn 0..=77, cardId 6 张) +
uaf_* / lianghua_* 扩展段齐全；终局帧（无 baseGame、scenarioId=7、
fiveStatus）单独放行。so 首帧对账时先过本校验再喂 App，
缺字段逐项报出，不拿默认账本冒充。persons / skillHints 可选。
"""
import json
import sys


def int_array(v, length, lo, hi):
    return (
        isinstance(v, list)
        and len(v) == length
        and all(isinstance(x, int) and not isinstance(x, bool) and lo <= x <= hi for x in v)
    )


def validate(frame):
    if not isinstance(frame, dict):
        return ["顶层不是 JSON 对象"]
    base = frame.get("baseGame")
    if not isinstance(base, dict):
        if frame.get("scenarioId") == 7 and isinstance(frame.get("fiveStatus"), list):
            return []  # 终局帧
        return ["缺 baseGame（也不是终局帧）"]
    problems = []
    if base.get("scenarioId") != 7:
        problems.append(f"baseGame.scenarioId={base.get('scenarioId')} 不是 UAF(7)")
    turn = base.get("turn")
    if not (isinstance(turn, int) and 0 <= turn <= 77):
        problems.append("baseGame.turn 缺失或不在 0..=77")
    if base.get("islegal") is False:
        return problems  # 明示不决策帧，扩展段可缺
    if not int_array(base.get("cardId"), 6, 1, 10**18):
        problems.append("baseGame.cardId 应为 6 张卡")
    if not int_array(frame.get("uaf_trainingColor"), 5, 1, 3):
        problems.append("uaf_trainingColor 应为 5 项且每项 1..=3（蓝/红/黄）")
    if not int_array(frame.get("uaf_trainingLevel"), 15, 0, 100):
        problems.append("uaf_trainingLevel 应为 15 项（三色×五项）且每项 0..=100")
    win = frame.get("uaf_winHistory")
    if not (
        isinstance(win, list)
        and len(win) == 75
        and all(isinstance(x, (bool, int, float)) for x in win)
    ):
        problems.append("uaf_winHistory 应为 75 项（5届×三色×五项）")
    if frame.get("lianghua_outgoingUsed") not in range(0, 6):
        problems.append("lianghua_outgoingUsed 应为 0..=5")
    if frame.get("lianghua_outgoingStage") not in range(0, 3):
        problems.append("lianghua_outgoingStage 应为 0..=2")
    if not isinstance(frame.get("uaf_rankGainIncreased"), bool):
        problems.append("uaf_rankGainIncreased 应为布尔")
    if frame.get("uaf_xiangtanRemain") not in range(0, 4):
        problems.append("uaf_xiangtanRemain 应为 0..=3")
    if not int_array(frame.get("uaf_buffActivated"), 3, 0, 10**18):
        problems.append("uaf_buffActivated 应为 3 项")
    if not int_array(frame.get("uaf_buffNum"), 3, 0, 10**18):
        problems.append("uaf_buffNum 应为 3 项")
    dist = frame.get("personDistribution")
    if not (isinstance(dist, list) and len(dist) == 5 and all(isinstance(r, list) for r in dist)):
        problems.append("personDistribution 应为 5 行数组")
    return problems


def main():
    if len(sys.argv) < 2:
        print("用法: validate_frame.py <frame.json> [...]")
        return 2
    bad = 0
    for path in sys.argv[1:]:
        try:
            frame = json.load(open(path, encoding="utf-8"))
        except Exception as e:  # noqa: BLE001
            print(f"FAIL {path}: 不是合法 JSON: {e}")
            bad += 1
            continue
        problems = validate(frame)
        if problems:
            bad += 1
            print(f"FAIL {path}: " + "；".join(problems))
        else:
            print(f"OK {path}")
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
