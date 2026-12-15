#!/usr/bin/env python3
"""逐个节点实测 AI 服务可达性（ChatGPT / Gemini / Grok / Google / Muse）。

每个节点绑定一个本地 mixed 入站，通过 HTTP 代理直接请求目标站点，
根据状态码与页面特征判断是“可用”还是被 Cloudflare/地区限制拦截。
"""
import concurrent.futures
import json
import os
import re
import signal
import struct
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

W = os.path.dirname(os.path.abspath(__file__))
SB = os.path.join(W, "sing-box-1.14.9-linux-amd64", "sing-box")
sys.path.insert(0, W)
import parse_nodes  # noqa: E402

BASE_PORT = 20000
WORKERS = int(os.environ.get("WORKERS", "32"))
TIMEOUT = int(os.environ.get("TIMEOUT", "8"))
NODES_FILE = os.environ.get("NODES_FILE", os.path.join(W, "nodes_raw.json"))
OUT_FILE = os.environ.get("OUT_FILE", os.path.join(W, "ai_results.json"))
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

SERVICES = {
    "chatgpt": "https://chatgpt.com/backend-api/me",
    "gemini": "https://gemini.google.com/app",
    "grok": "https://grok.com/",
    "google": "https://www.google.com/generate_204",
    "muse": "https://muse.ai/",
}

BLOCK_MARKERS = (
    "just a moment",
    "access denied",
    "unusual traffic",
    "not available in your country",
    "isn't available in your country",
    "is not available in your country",
    "sorry, you have been blocked",
    "attention required",
)


def load_nodes():
    if NODES_FILE.endswith(".txt") or (os.path.exists(NODES_FILE) and not NODES_FILE.endswith(".json")):
        nodes = []
        for line in open(NODES_FILE, encoding="utf-8"):
            line = line.strip()
            if not line:
                continue
            node = parse_nodes.parse_link(line)
            if node:
                node["link"] = line
                nodes.append(node)
        return nodes
    if os.path.exists(NODES_FILE):
        return json.load(open(NODES_FILE, encoding="utf-8"))
    nodes = []
    for line in open(os.path.join(W, "..", "nodes", "all.txt"), encoding="utf-8"):
        line = line.strip()
        if not line:
            continue
        node = parse_nodes.parse_link(line)
        if node:
            nodes.append(node)
    return nodes


def build_config(nodes):
    inbounds, rules = [], []
    for i in range(len(nodes)):
        inbounds.append({
            "type": "mixed",
            "tag": f"in{i}",
            "listen": "127.0.0.1",
            "listen_port": BASE_PORT + i,
        })
        rules.append({"inbound": [f"in{i}"], "outbound": f"n{i}"})
    outbounds = [dict(n["outbound"], tag=f"n{i}") for i, n in enumerate(nodes)]
    outbounds.append({"type": "direct", "tag": "direct"})
    return {
        "log": {"level": "error"},
        "inbounds": inbounds,
        "outbounds": outbounds,
        "route": {"rules": rules, "final": "direct"},
    }


def start_sb(config):
    cfg_path = os.path.join(W, "ai_check.json")
    log_path = os.path.join(W, "ai_check.log")
    json.dump(config, open(cfg_path, "w"))
    log = open(log_path, "w")
    proc = subprocess.Popen([SB, "run", "-c", cfg_path], stdout=log, stderr=subprocess.STDOUT)
    import time
    for _ in range(60):
        if proc.poll() is not None:
            break
        if _port_open(BASE_PORT):
            return proc
        time.sleep(0.25)
    tail = open(log_path, errors="ignore").read()[-500:]
    print("sing-box failed:", tail, flush=True)
    return None


def _port_open(port):
    import socket
    with socket.socket() as s:
        s.settimeout(0.3)
        return s.connect_ex(("127.0.0.1", port)) == 0


def fetch(port, url):
    proxy = f"http://127.0.0.1:{port}"
    handler = urllib.request.ProxyHandler({"http": proxy, "https": proxy})
    opener = urllib.request.build_opener(handler)
    req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept-Language": "en-US,en;q=0.9"})
    try:
        with opener.open(req, timeout=TIMEOUT) as resp:
            body = resp.read(60000).decode("utf-8", "ignore").lower()
            return resp.status, body, resp.geturl()
    except urllib.error.HTTPError as e:
        # 403 页面可能很长或连接被中途断开，读取失败时按空内容处理
        try:
            body = e.read(20000).decode("utf-8", "ignore").lower()
        except Exception:
            body = ""
        return e.code, body, url
    except Exception as e:
        return 0, str(e).lower(), url


def check_service(port, name, url):
    status, body, final_url = fetch(port, url)
    blocked = any(marker in body for marker in BLOCK_MARKERS)
    if name == "chatgpt":
        # 未登录访问 /backend-api/me 正常返回 401；被 Cloudflare/地区拦截则是 403
        ok = status in (200, 401) and not blocked
    elif name == "gemini":
        ok = status == 200 and not blocked and "/faq" not in final_url and "unsupported" not in final_url
    elif name == "google":
        ok = status == 204
    else:
        ok = status in (200, 204) and not blocked
    return {"ok": ok, "status": status, "final": final_url}


def main():
    nodes = load_nodes()
    if not nodes:
        print("no nodes")
        return
    print(f"nodes: {len(nodes)}", flush=True)
    proc = start_sb(build_config(nodes))
    if proc is None:
        sys.exit(1)

    results = [{"proto": n["proto"], "server": n["server"], "port": n["port"],
                "name": n.get("name", ""), "link": n.get("link", ""),
                "services": {}, "alive": False} for n in nodes]

    # 1) 先测基础连通性，只对存活节点测 AI 站点，节省时间
    def basic(i):
        s, _, _ = fetch(BASE_PORT + i, "http://www.gstatic.com/generate_204")
        return i, s in (200, 204)

    try:
        with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as ex:
            for i, alive in ex.map(basic, range(len(nodes))):
                results[i]["alive"] = alive
        alive_idx = [i for i, r in enumerate(results) if r["alive"]]
        print(f"alive: {len(alive_idx)}/{len(nodes)}", flush=True)

        def probe(args):
            i, svc = args
            return i, svc, check_service(BASE_PORT + i, svc, url)

        tasks = [(i, svc) for i in alive_idx for svc in ("chatgpt", "gemini", "grok")]
        with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as ex:
            futures = {}
            for i, svc in tasks:
                futures[ex.submit(check_service, BASE_PORT + i, svc, SERVICES[svc])] = (i, svc)
            for fut in concurrent.futures.as_completed(futures):
                i, svc = futures[fut]
                results[i]["services"][svc] = fut.result()
    finally:
        proc.send_signal(signal.SIGTERM)
        try:
            proc.wait(timeout=5)
        except Exception:
            proc.kill()

    json.dump(results, open(OUT_FILE, "w"), ensure_ascii=False, indent=1)

    summary = {svc: sum(1 for r in results if r["services"].get(svc, {}).get("ok")) for svc in ("chatgpt", "gemini", "grok")}
    print("AI unlock summary:", summary, flush=True)
    for r in sorted(results, key=lambda x: (-sum(1 for s in x["services"].values() if s.get("ok")), x["server"])):
        got = [s for s, v in r["services"].items() if v.get("ok")]
        if got:
            print(f"  {r['proto']:9} {r['server']}:{r['port']} -> {','.join(got)}", flush=True)

    ok_links = [r["link"] for r in results if any(v.get("ok") for v in r["services"].values())]
    with open(os.path.join(W, "ai_nodes.txt"), "w", encoding="utf-8") as fp:
        fp.write("\n".join(ok_links) + ("\n" if ok_links else ""))
    print("ai-capable nodes:", len(ok_links), flush=True)


if __name__ == "__main__":
    main()
