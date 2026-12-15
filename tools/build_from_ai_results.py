#!/usr/bin/env python3
"""根据 AI 解锁实测结果重建节点分组（日本/亚洲/欧美/全部/AI 专线）。

只保留实测存活的节点；优先 443 等 TLS 端口，显著降低“海外能连、国内连不上”的概率。
AI 专线要求 ChatGPT / Gemini / Grok 三项全部可用。
"""
import json
import os
import sys

W = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(W)
sys.path.insert(0, W)
from build_public_nodes import detect_region, PROTO_LABEL, rewrite_name  # noqa: E402

SRC = sys.argv[1] if len(sys.argv) > 1 else os.path.join(W, "ai_results.json")
TLS_PORTS = {443, 2053, 2083, 2087, 2096, 8443, 4443}
LIMITS = {"ai": 40, "jp": 8, "asia": 20, "us": 30, "all": 50}


def service_ok(node, name):
    return bool(node.get("services", {}).get(name, {}).get("ok"))


def main():
    nodes = json.load(open(SRC, encoding="utf-8"))
    alive = [n for n in nodes if n.get("alive")]
    print("alive", len(alive))

    # AI 专线：三项全过且走 TLS 端口
    ai = [n for n in alive if n["port"] in TLS_PORTS
          and all(service_ok(n, s) for s in ("chatgpt", "gemini", "grok"))]

    # 其他分组优先 TLS 端口；JP 节点数量少，允许全部存活节点
    buckets = {"ai": ai, "jp": [], "asia": [], "us": [], "all": []}
    seen = set()
    counters = {}
    for node in sorted(alive, key=lambda n: (n["port"] not in TLS_PORTS, n["port"])):
        key = (node["proto"], node["server"], node["port"])
        if key in seen:
            continue
        seen.add(key)
        group, flag, country = detect_region(node.get("name"))
        # 国内网络对非 443 高位端口封锁严重，所有分组只保留 TLS 端口节点
        if node["port"] not in TLS_PORTS:
            continue
        counters[group] = counters.get(group, 0) + 1
        index = counters[group]
        proto = PROTO_LABEL.get(node["proto"], node["proto"].upper())
        label = f"{flag} {country} {index:02d} · {proto}"
        record = {"name": label, "link": rewrite_name(node["link"], label)}
        buckets[group].append(record)
        buckets["all"].append(record)

    # AI 专线单独编号
    ai_records = []
    for i, node in enumerate(sorted(ai, key=lambda n: (n["port"] != 443, n["proto"])), 1):
        _, flag, country = detect_region(node.get("name"))
        proto = PROTO_LABEL.get(node["proto"], node["proto"].upper())
        label = f"{flag} {country} AI {i:02d} · {proto}"
        ai_records.append({"name": label, "link": rewrite_name(node["link"], label)})
    buckets["ai"] = ai_records

    for name in ("ai", "jp", "asia", "us", "all"):
        items = buckets[name][: LIMITS[name]]
        path = os.path.join(W, "out_nodes", f"{name}.txt")
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as fp:
            fp.write("\n".join(x["link"] for x in items) + ("\n" if items else ""))
        print(f"{name}: {len(items)}")
        for x in items:
            print("   ", x["name"])

    if "--install" in sys.argv:
        for name in ("ai", "jp", "asia", "us", "all"):
            src = os.path.join(W, "out_nodes", f"{name}.txt")
            if os.path.getsize(src) == 0:
                print("skip empty", name)
                continue
            for target in (os.path.join(REPO, "nodes", f"{name}.txt"),
                           os.path.join(REPO, "app", "src", "main", "assets", "public_nodes", f"{name}.txt")):
                os.makedirs(os.path.dirname(target), exist_ok=True)
                with open(src, encoding="utf-8") as r, open(target, "w", encoding="utf-8") as w:
                    w.write(r.read())
        print("installed")


if __name__ == "__main__":
    main()
