import sys, json, os, time, subprocess, signal, urllib.request, urllib.parse, concurrent.futures, re

W = os.path.dirname(os.path.abspath(__file__))
SB = os.path.join(W, "sing-box-1.14.9-linux-amd64", "sing-box")
inp = os.environ.get("NODES_FILE", "nodes_new.json")
outfile = os.environ.get("OUT_FILE", "results_new.json")
ROUNDS = int(os.environ.get("ROUNDS", "3"))
TIMEOUT = int(os.environ.get("TIMEOUT", "6000"))
WORKERS = int(os.environ.get("WORKERS", "10"))
API_PORT = int(os.environ.get("API_PORT", "19095"))
MIX_PORT = int(os.environ.get("MIX_PORT", "17895"))
API = f"http://127.0.0.1:{API_PORT}"

nodes = json.load(open(inp))
log_path = os.path.join(W, "subset.log")
cfg_path = os.path.join(W, "subset.json")


def make_cfg(nodes):
    outbounds = [{"type": "selector", "tag": "proxy",
                  "outbounds": [f"n{i}" for i in range(len(nodes))], "default": "n0"}]
    for i, n in enumerate(nodes):
        o = dict(n["outbound"])
        o["tag"] = f"n{i}"
        outbounds.append(o)
    outbounds.append({"type": "direct", "tag": "direct"})
    return {
        "log": {"level": "error"},
        "inbounds": [{"type": "mixed", "tag": "in", "listen": "127.0.0.1", "listen_port": MIX_PORT}],
        "outbounds": outbounds,
        "route": {"final": "proxy"},
        "experimental": {"clash_api": {"external_controller": f"127.0.0.1:{API_PORT}"}},
    }


def start_sb(nodes):
    dropped = 0
    while True:
        json.dump(make_cfg(nodes), open(cfg_path, "w"))
        lf = open(log_path, "w")
        proc = subprocess.Popen([SB, "run", "-c", cfg_path], stdout=lf, stderr=subprocess.STDOUT)
        ready = False
        for _ in range(40):
            if proc.poll() is not None:
                break
            try:
                if urllib.request.urlopen(API + "/version", timeout=1).status == 200:
                    ready = True
                    break
            except Exception:
                time.sleep(0.15)
        if ready:
            return proc, nodes, dropped
        try:
            proc.kill()
        except Exception:
            pass
        log = open(log_path, errors="ignore").read()
        m = re.search(r"(?:initialize outbound|outbounds)\[(\d+)\]", log)
        if m:
            idx = int(m.group(1)) - 1
            if 0 <= idx < len(nodes):
                print("drop invalid outbound", nodes[idx]["proto"], nodes[idx]["server"], log.strip().splitlines()[-1][:120], flush=True)
                nodes.pop(idx)
                dropped += 1
                time.sleep(0.1)
                continue
        print("sing-box failed to start:", log[-400:], flush=True)
        return None, nodes, dropped


proc, nodes, dropped = start_sb(nodes)
if proc is None:
    sys.exit(1)


def t(i):
    tag = urllib.parse.quote(f"n{i}")
    for url in ["http://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204"]:
        u = f"{API}/proxies/{tag}/delay?url={urllib.parse.quote(url, safe='')}&timeout={TIMEOUT}"
        try:
            with urllib.request.urlopen(u, timeout=TIMEOUT / 1000 + 4) as r:
                d = json.loads(r.read().decode())
                if d.get("delay", 0) > 0:
                    return True, d["delay"]
        except Exception:
            pass
    return False, -1


res = [{"idx": i, "ok": 0, "delays": []} for i in range(len(nodes))]
try:
    for rnd in range(ROUNDS):
        targets = [i for i, r in enumerate(res) if rnd == 0 or r["ok"] > 0]
        if not targets:
            break
        print("round", rnd + 1, "targets", len(targets), flush=True)
        with concurrent.futures.ThreadPoolExecutor(max_workers=WORKERS) as ex:
            futs = {ex.submit(t, i): i for i in targets}
            done = 0
            for f in concurrent.futures.as_completed(futs):
                i = futs[f]
                ok, d = f.result()
                if ok:
                    res[i]["ok"] += 1
                    res[i]["delays"].append(d)
                done += 1
                if done % 50 == 0:
                    print(f"  {done}/{len(targets)} alive={sum(1 for r in res if r['ok']>0)}", flush=True)
finally:
    proc.send_signal(signal.SIGTERM)
    try:
        proc.wait(timeout=5)
    except Exception:
        proc.kill()

out = []
for i, r in enumerate(res):
    n = dict(nodes[i])
    n.update(ok_count=r["ok"], delays=r["delays"],
             avg_delay=int(sum(r["delays"]) / len(r["delays"])) if r["delays"] else -1)
    out.append(n)
out.sort(key=lambda x: (-x["ok_count"], x["avg_delay"] if x["avg_delay"] > 0 else 99999))
json.dump(out, open(outfile, "w"), ensure_ascii=False, indent=1)
print("dropped invalid:", dropped, "alive:", sum(1 for x in out if x["ok_count"] > 0))
for x in out:
    if x["ok_count"] > 0:
        print(x["ok_count"], x["avg_delay"], x["proto"], x["server"], x["port"], x["name"][:44])
