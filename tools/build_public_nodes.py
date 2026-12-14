#!/usr/bin/env python3
"""把实测结果整理成客户端使用的节点文件（jp/asia/us/all）。

输入：test_subset.py 产出的 results_*.json（含 ok_count / delays / link / name）。
输出：out_nodes/{jp,asia,us,all}.txt，加 --install 时同步写入仓库 nodes/ 与 APK assets。

分组规则按节点名称里的国旗/国家关键词识别，未识别的节点归入“欧美线路”，
避免因为来源命名差异把可用节点丢掉。
"""
import json
import os
import re
import shutil
import sys
import urllib.parse

W = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(W)
SRC = os.path.join(W, "results_working.json")
OUT_DIR = os.path.join(W, "out_nodes")

MIN_OK_COUNT = 2
MAX_AVG_DELAY = 4000
LIMITS = {"jp": 12, "asia": 32, "us": 36, "all": 90}

# Cloudflare 共享出口/Worker 中继的网段，多人共用易触发账号风控，直接剔除。
CF_PREFIXES = (
    "104.16.", "104.17.", "104.18.", "104.19.", "104.20.", "104.21.", "104.22.",
    "104.23.", "104.24.", "104.25.", "104.26.", "104.27.", "104.28.", "104.29.",
    "104.30.", "104.31.", "172.64.", "172.65.", "172.66.", "172.67.", "172.68.",
    "172.69.", "172.70.", "172.71.", "188.114.", "162.159.", "173.245.",
)

PROTO_LABEL = {
    "hysteria2": "Hy2",
    "hy2": "Hy2",
    "anytls": "AnyTLS",
    "vless": "VLESS",
    "vmess": "VMess",
    "trojan": "Trojan",
    "ss": "SS",
    "tuic": "TUIC",
}

# (分组, 国旗, 中文名)，顺序即匹配优先级
REGIONS = [
    ("jp", "🇯🇵", "日本", ("日本", "东京", "大阪", "japan", "tokyo", "osaka", "🇯🇵")),
    ("asia", "🇭🇰", "香港", ("香港", "hong kong", "hongkong", "🇭🇰")),
    ("asia", "🇸🇬", "新加坡", ("新加坡", "狮城", "singapore", "🇸🇬")),
    ("asia", "🇰🇷", "韩国", ("韩国", "韓國", "首尔", "korea", "seoul", "🇰🇷")),
    ("asia", "🇹🇼", "台湾", ("台湾", "臺灣", "台北", "taiwan", "taipei", "🇹🇼")),
    ("asia", "🇲🇴", "澳门", ("澳门", "澳門", "macao", "macau", "🇲🇴")),
    ("asia", "🇲🇾", "马来西亚", ("马来西亚", "馬來西亞", "malaysia", "🇲🇾")),
    ("asia", "🇹🇭", "泰国", ("泰国", "泰國", "thailand", "🇹🇭")),
    ("asia", "🇻🇳", "越南", ("越南", "vietnam", "🇻🇳")),
    ("asia", "🇮🇩", "印尼", ("印尼", "印度尼西亚", "indonesia", "🇮🇩")),
    ("asia", "🇵🇭", "菲律宾", ("菲律宾", "菲律賓", "philippines", "🇵🇭")),
    ("asia", "🇮🇳", "印度", ("印度", "india", "🇮🇳")),
    ("us", "🇺🇸", "美国", ("美国", "美國", "洛杉矶", "圣何塞", "西雅图", "united states", "usa", "🇺🇸")),
    ("us", "🇩🇪", "德国", ("德国", "德國", "法兰克福", "germany", "🇩🇪")),
    ("us", "🇫🇷", "法国", ("法国", "法國", "巴黎", "france", "🇫🇷")),
    ("us", "🇬🇧", "英国", ("英国", "英國", "伦敦", "britain", "united kingdom", "🇬🇧")),
    ("us", "🇳🇱", "荷兰", ("荷兰", "荷蘭", "netherlands", "🇳🇱")),
    ("us", "🇮🇹", "意大利", ("意大利", "米兰", "italy", "🇮🇹")),
    ("us", "🇨🇭", "瑞士", ("瑞士", "switzerland", "🇨🇭")),
    ("us", "🇸🇪", "瑞典", ("瑞典", "sweden", "🇸🇪")),
    ("us", "🇫🇮", "芬兰", ("芬兰", "芬蘭", "finland", "🇫🇮")),
    ("us", "🇵🇱", "波兰", ("波兰", "波蘭", "poland", "🇵🇱")),
    ("us", "🇹🇷", "土耳其", ("土耳其", "turkey", "🇹🇷")),
    ("us", "🇷🇺", "俄罗斯", ("俄罗斯", "俄羅斯", "russia", "🇷🇺")),
    ("us", "🇨🇦", "加拿大", ("加拿大", "canada", "🇨🇦")),
    ("us", "🇦🇺", "澳大利亚", ("澳大利亚", "澳洲", "australia", "🇦🇺")),
    ("us", "🇧🇷", "巴西", ("巴西", "brazil", "🇧🇷")),
    ("us", "🇦🇪", "阿联酋", ("阿联酋", "迪拜", "emirates", "dubai", "🇦🇪")),
]


def detect_region(name):
    lowered = (name or "").lower()
    for group, flag, cn, keys in REGIONS:
        if any(key.lower() in lowered for key in keys):
            return group, flag, cn
    return "us", "🌐", "其他"


def is_cloudflare(server):
    return any(server.startswith(prefix) for prefix in CF_PREFIXES)


def avg_delay(node):
    delays = [d for d in (node.get("delays") or []) if d > 0]
    return int(sum(delays) / len(delays)) if delays else 10 ** 9


def format_delay(ms):
    return f"{ms}ms" if ms < 1000 else f"{ms / 1000:.1f}s"


def rewrite_name(link, name):
    base = link.split("#", 1)[0]
    return base + "#" + urllib.parse.quote(name)


def load_results():
    path = sys.argv[1] if len(sys.argv) > 1 and not sys.argv[1].startswith("--") else SRC
    with open(path, encoding="utf-8") as fp:
        return json.load(fp)


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    nodes = [
        n for n in load_results()
        if n.get("ok_count", 0) >= MIN_OK_COUNT
        and avg_delay(n) <= MAX_AVG_DELAY
        and n.get("link")
        and not is_cloudflare(n.get("server", ""))
    ]
    nodes.sort(key=avg_delay)

    buckets = {"jp": [], "asia": [], "us": [], "all": []}
    seen = set()
    counters = {}
    for node in nodes:
        group, flag, country = detect_region(node.get("name"))
        key = (node.get("proto"), node.get("server", "").lower(), node.get("port"))
        if key in seen:
            continue
        seen.add(key)
        counters[group] = counters.get(group, 0) + 1
        index = counters[group]
        proto = PROTO_LABEL.get(node.get("proto", ""), node.get("proto", "").upper())
        label = f"{flag} {country} {index:02d} · {proto} · {format_delay(avg_delay(node))} ★"
        record = {"name": label, "link": rewrite_name(node["link"], label), "avg": avg_delay(node)}
        buckets[group].append(record)
        buckets["all"].append(record)

    for name in ("jp", "asia", "us", "all"):
        items = buckets[name][: LIMITS[name]]
        path = os.path.join(OUT_DIR, f"{name}.txt")
        with open(path, "w", encoding="utf-8") as fp:
            fp.write("\n".join(item["link"] for item in items) + ("\n" if items else ""))
        print(f"{name}: {len(items)}")
        for item in items:
            print("   ", item["name"])

    if "--install" in sys.argv:
        for name in ("jp", "asia", "us", "all"):
            source = os.path.join(OUT_DIR, f"{name}.txt")
            if os.path.getsize(source) == 0:
                print(f"skip installing empty {name}.txt (keep previous data)")
                continue
            for target in (
                os.path.join(REPO, "nodes", f"{name}.txt"),
                os.path.join(REPO, "app", "src", "main", "assets", "public_nodes", f"{name}.txt"),
            ):
                os.makedirs(os.path.dirname(target), exist_ok=True)
                shutil.copyfile(source, target)
        print("installed to nodes/ and app assets")


if __name__ == "__main__":
    main()
