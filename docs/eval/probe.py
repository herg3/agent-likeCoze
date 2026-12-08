#!/usr/bin/env python3
"""探针：跑 A2/A3/A4 三题，打印完整输出，人工判断工具是否真被调用"""
import json
import requests

BASE = "http://localhost:8080"
CONV_ID = 52


def login():
    r = requests.post(f"{BASE}/admin/system/auth/login/guest", json={}, timeout=10)
    return r.json()["data"]["token"]


def chat(token, content):
    h = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
    b = {"conversationId": CONV_ID, "content": content, "usePlan": False, "useReasoning": False}
    full = []
    with requests.post(f"{BASE}/chat/message/send-stream", json=b, headers=h,
                       stream=True, timeout=180) as r:
        for raw in r.iter_lines():
            if not raw:
                continue
            line = raw.decode("utf-8", "ignore")
            if not line.startswith("data:"):
                continue
            d = line[5:].strip()
            if d in ("", "[DONE]"):
                continue
            try:
                c = json.loads(d).get("data", {}).get("receive", {}).get("content") or ""
            except Exception:
                c = ""
            full.append(c)
    return "".join(full)


if __name__ == "__main__":
    t = login()
    for q in ["北京现在天气如何", "50 万标的的诉讼费是多少", "当前时间是什么时候"]:
        print(f"\n===== 问：{q} =====")
        out = chat(t, q)
        print(out)
        print(f"----- 输出长度 {len(out)} -----")
