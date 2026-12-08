#!/usr/bin/env python3
"""
agent-admin 智能体评测脚本
跑法：启动应用后，在项目根目录执行  python docs/eval/eval_runner.py
依赖：pip install requests
输出：四类能力（工具调用 / Planning / RAG / 记忆）的完成率

说明：
- rule 类用关键词/正则匹配评判，全自动
- llm_judge 类当前用「输出非空且足够长」弱评判；严格评判需接入裁判模型（复用 CHAT 模型做 LLM-as-judge）
"""
import json
import sys
import time
from collections import defaultdict

import requests

BASE = "http://localhost:8080"
CONV_ID = 52  # guest 用户的评测会话（id=52，role_id=1 挂了工具+知识库）


def login_guest():
    r = requests.post(f"{BASE}/admin/system/auth/login/guest", json={}, timeout=10)
    return r.json()["data"]["token"]


def chat(token, content, use_plan=False):
    """打一次流式请求，返回完整回复文本"""
    headers = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
    body = {"conversationId": CONV_ID, "content": content,
            "usePlan": use_plan, "useReasoning": False}
    chunks = []
    with requests.post(f"{BASE}/chat/message/send-stream", json=body,
                       headers=headers, stream=True, timeout=600) as r:
        for raw in r.iter_lines():
            if not raw:
                continue
            line = raw.decode("utf-8", "ignore")
            if not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if data in ("", "[DONE]"):
                continue
            try:
                receive = json.loads(data).get("data", {}).get("receive", {})
                c = receive.get("content") or ""
            except Exception:
                c = ""
            chunks.append(c)
    return "".join(chunks)


def judge_rule(output, matches):
    return any(m in output for m in matches)


def main():
    dataset = json.load(open("docs/eval/eval_dataset.json", encoding="utf-8"))
    token = login_guest()
    print("guest 登录成功，开始评测...\n")

    skip_planning = "--skip-planning" in sys.argv
    results = defaultdict(lambda: {"pass": 0, "total": 0})
    for case in dataset["cases"]:
        cid = case["id"]
        if skip_planning and case["category"] == "planning":
            continue
        # memory 类：先发 setup 消息让记忆沉淀，再提问
        if case.get("setup"):
            chat(token, case["setup"])
            time.sleep(1)
        output = chat(token, case["input"], case.get("usePlan", False))

        if case["judge"] == "rule":
            ok = judge_rule(output, case["match"])
        else:
            # llm_judge 弱评判：输出非空且足够长（严格评判需接裁判模型）
            ok = len(output) > 50

        results[case["category"]]["total"] += 1
        if ok:
            results[case["category"]]["pass"] += 1
        print(f"[{cid}] {'PASS' if ok else 'FAIL'}  ({case['category']})  output_len={len(output)}")

    print("\n=== 完成率 ===")
    for cat, r in sorted(results.items()):
        rate = r["pass"] / r["total"] * 100 if r["total"] else 0
        print(f"{cat}: {r['pass']}/{r['total']} = {rate:.0f}%")


if __name__ == "__main__":
    main()
