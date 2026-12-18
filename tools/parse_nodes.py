#!/usr/bin/env python3
"""Harvest public free proxy nodes from subscription files and test them with sing-box."""
import base64, json, os, re, sys, socket, time, urllib.parse, concurrent.futures, subprocess, signal

WORK = os.path.dirname(os.path.abspath(__file__))
SB = os.path.join(WORK, "sing-box-1.14.9-linux-amd64", "sing-box")
UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36"

def b64d(s):
    s = s.strip().replace("-", "+").replace("_", "/")
    s = re.sub(r"[^A-Za-z0-9+/=]", "", s)
    s += "=" * (-len(s) % 4)
    try:
        return base64.b64decode(s).decode("utf-8", "ignore")
    except Exception:
        return ""

def q1(q, *names, default=None):
    for n in names:
        v = q.get(n)
        if v:
            return v[0]
    return default

def truthy(v):
    return str(v).lower() in ("1", "true", "yes")

def parse_hostport(netloc):
    # strip userinfo and trailing path (e.g. "host:443/?type=ws")
    netloc = netloc.split("/", 1)[0]
    if "@" in netloc:
        netloc = netloc.rsplit("@", 1)[1]
    if netloc.startswith("["):
        host, _, rest = netloc[1:].partition("]")
        port = rest.lstrip(":").split("/")[0]
    else:
        host, _, port = netloc.rpartition(":")
        if not host:
            host, port = port, ""
    try:
        port_i = int(port) if port else 0
    except ValueError:
        port_i = 0
    return host.strip("[]"), port_i

def build_transport(network, params, host=None, path=None):
    network = (network or "tcp").lower()
    if network in ("tcp", "raw"):
        return None
    if network == "ws":
        ws = {"type": "ws", "path": path or params.get("path", "/")}
        h = host or params.get("host")
        if h:
            ws["headers"] = {"Host": h}
        return ws
    if network == "grpc":
        return {"type": "grpc", "service_name": params.get("serviceName") or params.get("service_name", "")}
    if network == "httpupgrade":
        h = host or params.get("host")
        t = {"type": "httpupgrade", "path": path or params.get("path", "/")}
        if h:
            t["host"] = h
        return t
    if network == "http":
        t = {"type": "http", "path": path or params.get("path", "/")}
        hosts = [x for x in (host or params.get("host", "")).split(",") if x]
        if hosts:
            t["host"] = hosts
        return t
    if network == "quic":
        return {"type": "quic"}
    return None

def normalize_fingerprint(fp):
    # sing-box 只认 chrome/firefox/safari/ios/android/edge/360/qq/random 等
    if not fp:
        return None
    fp = fp.strip().lower()
    return fp if fp in ("chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random") else "chrome"


def normalize_flow(flow):
    # 部分订阅使用 xtls-rprx-vision-udp443，sing-box 不支持该后缀
    if not flow:
        return None
    flow = flow.strip()
    if flow.startswith("xtls-rprx-vision"):
        return "xtls-rprx-vision"
    return flow


SS_METHOD_ALIASES = {
    "chacha20-poly1305": "chacha20-ietf-poly1305",
    "chacha20": "chacha20-ietf",
    "aes-128-cfb": "aes-128-gcm",
    "aes-256-cfb": "aes-256-gcm",
}
SS_METHODS = {
    "aes-128-gcm", "aes-192-gcm", "aes-256-gcm",
    "chacha20-ietf-poly1305", "xchacha20-ietf-poly1305",
    "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305",
}


def normalize_ss_method(method):
    method = (method or "").strip().lower()
    method = SS_METHOD_ALIASES.get(method, method)
    return method if method in SS_METHODS else None


def tls_obj(enabled=True, sni=None, insecure=False, alpn=None, fp=None, reality=None):
    t = {"enabled": enabled}
    if sni:
        t["server_name"] = sni
    if insecure:
        t["insecure"] = True
    if alpn:
        t["alpn"] = [a.strip() for a in alpn.split(",") if a.strip()]
    fp = normalize_fingerprint(fp)
    if reality:
        # reality 客户端必须启用 uTLS
        fp = fp or "chrome"
    if fp:
        t["utls"] = {"enabled": True, "fingerprint": fp}
    if reality:
        t["reality"] = reality
    return t

def parse_link(link):
    """Return dict(node metadata + sing-box outbound without tag) or None."""
    link = link.strip()
    if not link or "://" not in link:
        return None
    scheme, rest = link.split("://", 1)
    scheme = scheme.lower()
    name = ""
    if "#" in rest:
        rest, frag = rest.split("#", 1)
        name = urllib.parse.unquote(frag).strip()
    if scheme == "vmess":
        raw = rest.split("?")[0]
        try:
            j = json.loads(b64d(raw))
        except Exception:
            return None
        server = str(j.get("add", "")).strip()
        try:
            port = int(j.get("port", 0))
        except Exception:
            return None
        uid = str(j.get("id", "")).strip()
        if not server or not uid or not (0 < port < 65536):
            return None
        out = {"type": "vmess", "server": server, "server_port": port, "uuid": uid,
               "alter_id": int(j.get("aid", 0) or 0),
               "security": j.get("scy") or j.get("security") or "auto"}
        net = str(j.get("net") or j.get("network") or "tcp").lower()
        t = build_transport(net, {"path": j.get("path", "/"), "host": j.get("host", ""), "serviceName": j.get("path", "")})
        if t:
            out["transport"] = t
        if str(j.get("tls", "")).lower() in ("tls", "reality") or j.get("tls") is True:
            out["tls"] = tls_obj(True, j.get("sni") or j.get("host") or server,
                                 truthy(j.get("allowInsecure", j.get("insecure", False))),
                                 ",".join(j.get("alpn")) if isinstance(j.get("alpn"), list) else j.get("alpn"),
                                 j.get("fp"))
        if "://" in name or "\n" in name:
            name = ""
        return {"proto": "vmess", "name": name, "server": server, "port": port, "outbound": out, "id": uid}
    if scheme in ("ss", "shadowsocks"):
        # ss://base64(method:pass)@host:port or ss://base64(method:pass@host:port)
        m = link[len(scheme) + 3:].split("#")[0]
        query = ""
        if "?" in m:
            m, query = m.split("?", 1)
        if "@" in m:
            userinfo, hostpart = m.rsplit("@", 1)
            dec = b64d(userinfo)
            if ":" not in dec:
                dec = urllib.parse.unquote(userinfo)
            if ":" not in dec:
                return None
            method, password = dec.split(":", 1)
            server, port = parse_hostport(hostpart)
        else:
            dec = b64d(m)
            if "@" not in dec:
                return None
            cred, hostpart = dec.rsplit("@", 1)
            if ":" not in cred:
                return None
            method, password = cred.split(":", 1)
            server, port = parse_hostport(hostpart)
        if not server or not (0 < port < 65536) or not method:
            return None
        method = normalize_ss_method(method)
        if not method:
            return None
        out = {"type": "shadowsocks", "server": server, "server_port": port, "method": method, "password": password}
        q = urllib.parse.parse_qs(query)
        plugin = q1(q, "plugin")
        if plugin:
            parts = plugin.split(";")
            out["plugin"] = parts[0]
            if len(parts) > 1:
                out["plugin_opts"] = ";".join(parts[1:])
        return {"proto": "ss", "name": name, "server": server, "port": port, "outbound": out, "id": f"{server}:{port}:{method}:{password}"}
    if scheme in ("vless", "trojan", "anytls"):
        if "@" not in rest.split("?")[0]:
            return None
        auth, hostpart = rest.split("?", 1)[0].rsplit("@", 1)
        query = rest.split("?", 1)[1] if "?" in rest else ""
        q = urllib.parse.parse_qs(query)
        auth = urllib.parse.unquote(auth)
        server, port = parse_hostport(hostpart)
        if not server or not (0 < port < 65536):
            return None
        network = q1(q, "type", "network", default="tcp")
        path = q1(q, "path", default="/")
        host = q1(q, "host")
        sni = q1(q, "sni") or host or server
        fp = q1(q, "fp")
        security = q1(q, "security", default="none")
        insecure = truthy(q1(q, "allowInsecure", "insecure", "insecure", "skip-cert-verify", default="0"))
        alpn = q1(q, "alpn")
        if scheme == "vless":
            # Reality 只支持 TCP(RAW)，reality+ws/grpc 等组合会让 sing-box 核心 abort，采集时直接丢弃
            if security == "reality" and str(network).lower() not in ("", "tcp", "raw", "none"):
                return None
            out = {"type": "vless", "server": server, "server_port": port, "uuid": auth}
            flow = normalize_flow(q1(q, "flow"))
            if flow:
                out["flow"] = flow
            if security in ("tls", "reality"):
                reality = None
                if security == "reality":
                    reality = {
                        "enabled": True,
                        "public_key": q1(q, "pbk", "public_key", "publicKey", default=""),
                        "short_id": q1(q, "sid", "short_id", "shortId", default=""),
                    }
                    if not reality["public_key"]:
                        return None
                out["tls"] = tls_obj(True, sni, insecure, alpn, fp, reality)
            t = build_transport(network, {"path": path, "host": host, "serviceName": q1(q, "serviceName") or q1(q, "path")})
            if t:
                out["transport"] = t
            return {"proto": "vless", "name": name, "server": server, "port": port, "outbound": out, "id": auth}
        if scheme == "trojan":
            out = {"type": "trojan", "server": server, "server_port": port, "password": auth,
                   "tls": tls_obj(True, sni, insecure, alpn, fp)}
            t = build_transport(network, {"path": path, "host": host, "serviceName": q1(q, "serviceName") or path})
            if t:
                out["transport"] = t
            return {"proto": "trojan", "name": name, "server": server, "port": port, "outbound": out, "id": auth}
        if scheme == "anytls":
            out = {"type": "anytls", "server": server, "server_port": port, "password": auth,
                   "tls": tls_obj(True, sni, insecure, alpn, fp)}
            return {"proto": "anytls", "name": name, "server": server, "port": port, "outbound": out, "id": auth}
    if scheme in ("hysteria2", "hy2"):
        if "@" not in rest.split("?")[0]:
            return None
        auth, hostpart = rest.split("?", 1)[0].rsplit("@", 1)
        query = rest.split("?", 1)[1] if "?" in rest else ""
        q = urllib.parse.parse_qs(query)
        auth = urllib.parse.unquote(auth)
        server, port = parse_hostport(hostpart)
        if not server or not (0 < port < 65536):
            return None
        out = {"type": "hysteria2", "server": server, "server_port": port, "password": auth,
               "tls": tls_obj(True, q1(q, "sni", "host") or server,
                              truthy(q1(q, "insecure", "allowInsecure", default="0")),
                              q1(q, "alpn"), q1(q, "fp"))}
        obfs = q1(q, "obfs")
        if obfs and obfs.lower() not in ("none", "null"):
            out["obfs"] = {"type": obfs, "password": q1(q, "obfs-password", "obfs_password", default="")}
        return {"proto": "hysteria2", "name": name, "server": server, "port": port, "outbound": out, "id": auth}
    if scheme == "tuic":
        auth, hostpart = rest.split("?", 1)[0].rsplit("@", 1)
        query = rest.split("?", 1)[1] if "?" in rest else ""
        q = urllib.parse.parse_qs(query)
        if ":" in auth:
            uid, pwd = auth.split(":", 1)
        else:
            uid, pwd = "", auth
        server, port = parse_hostport(hostpart)
        if not server or not (0 < port < 65536):
            return None
        out = {"type": "tuic", "server": server, "server_port": port, "uuid": urllib.parse.unquote(uid),
               "password": urllib.parse.unquote(pwd),
               "tls": tls_obj(True, q1(q, "sni") or server, truthy(q1(q, "insecure", "allow_insecure", default="0")),
                              q1(q, "alpn"))}
        cc = q1(q, "congestion_control")
        if cc:
            out["congestion_control"] = cc
        return {"proto": "tuic", "name": name, "server": server, "port": port, "outbound": out, "id": f"{uid}:{pwd}"}
    return None

def load_sources():
    nodes = []
    seen = set()
    for fn in sorted(os.listdir(os.path.join(WORK, "sources"))):
        raw = open(os.path.join(WORK, "sources", fn), "rb").read().decode("utf-8", "ignore")
        text = raw
        if "://" not in text:
            text = b64d(text)
        if "://" not in text:
            continue
        count = 0
        for line in re.split(r"[\r\n]+", text):
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            # Some sources prefix lines with metadata; find scheme start
            m = re.search(r"(vmess|vless|trojan|ss|hysteria2|hy2|anytls|tuic)://", line)
            if not m:
                continue
            cand = line[m.start():]
            try:
                n = parse_link(cand)
            except Exception:
                n = None
            if not n:
                continue
            # skip obviously invalid hosts
            if any(x in n["server"] for x in (" ", "\t", "/", "\\")) or n["server"] in ("127.0.0.1", "localhost", "0.0.0.0"):
                continue
            key = (n["proto"], n["server"].lower(), n["port"], n.get("id"))
            if key in seen:
                continue
            seen.add(key)
            n["source"] = fn
            n["link"] = cand.split("#")[0] + (("#" + urllib.parse.quote(n["name"])) if n["name"] else "")
            nodes.append(n)
            count += 1
        print(f"source {fn}: +{count}")
    return nodes

if __name__ == "__main__":
    nodes = load_sources()
    print("total unique nodes", len(nodes))
    from collections import Counter
    print(Counter(n["proto"] for n in nodes))
    json.dump(nodes, open(os.path.join(WORK, "nodes_raw.json"), "w"), ensure_ascii=False, indent=1)
