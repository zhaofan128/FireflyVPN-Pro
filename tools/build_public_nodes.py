import json, re, base64, os, urllib.parse

W = os.path.dirname(os.path.abspath(__file__))
SRC = os.path.join(W, 'results_working_geo.json')
OUT_DIR = os.path.join(W, 'out_nodes')
os.makedirs(OUT_DIR, exist_ok=True)

# 基于真实代理出口检测结果（geo）与协议类型的显示名称
LABELS = {
    ('anytls', 'ibsdsf.df6h451rh.xin'): ('asia', '🇭🇰 香港 PCCW AnyTLS'),
    ('hysteria2', 'sing-vlh.w-mebel.pro'): ('asia', '🇸🇬 新加坡 Cherry Hy2'),
    ('ss', '47.250.112.63'): ('asia', '🇲🇾 马来西亚 阿里云 SS'),
    ('trojan', 'ddrr2.tube-cat.com'): ('asia', '🇰🇷 韩国 KT Trojan'),
    ('vless', '216.167.115.108'): ('us', '🇺🇸 美国 洛杉矶 NTT VLESS'),
    ('vless', '194.147.173.117'): ('us', '🇬🇧 英国 伦敦 VLESS'),
    ('vless', 'elm220.copperkiln.top'): ('us', '🇳🇱 荷兰 Eygelshoven VLESS'),
    ('anytls', 'ip5.934618.xyz'): ('us', '🇫🇷 法国 巴黎 AnyTLS'),
    ('hysteria2', 'de-tg.fastlanehosting.ru'): ('us', '🇩🇪 德国 Fastlane Hy2'),
    ('hysteria2', '178.17.58.55'): ('us', '🇩🇪 德国 法兰克福 Hy2'),
    ('vmess', '104.16.6.70'): ('us', '🇺🇸 美国 Cloudflare VMess-1'),
    ('vmess', '172.66.0.1'): ('us', '🇺🇸 美国 Cloudflare VMess-2'),
    ('vmess', '199.181.197.1'): ('us', '🇺🇸 美国 Cloudflare VMess-3'),
    ('vmess', '104.27.0.1'): ('us', '🇺🇸 美国 Cloudflare VMess-4'),
}

def rewrite_name(link, name):
    if link.startswith('vmess://'):
        raw = link[len('vmess://'):].split('#')[0]
        pad = '=' * (-len(raw) % 4)
        try:
            data = json.loads(base64.b64decode(raw + pad).decode('utf-8'))
        except Exception:
            return link
        data['ps'] = name
        enc = base64.b64encode(json.dumps(data, ensure_ascii=False, separators=(',', ':')).encode('utf-8')).decode()
        return 'vmess://' + enc
    base = link.split('#', 1)[0]
    return base + '#' + urllib.parse.quote(name)

nodes = [n for n in json.load(open(SRC)) if n.get('ok_count', 0) >= 2]
# 计算平均延迟用于排序
for n in nodes:
    ds = n.get('delays') or []
    n['_avg'] = int(sum(ds) / len(ds)) if ds else 99999

asia, us, alln = [], [], []
it_idx = 0
for n in sorted(nodes, key=lambda x: (x['_avg'], x['server'])):
    key = (n['proto'], n['server'])
    if key in LABELS:
        grp, label = LABELS[key]
    elif n['proto'] == 'ss' and n['server'].startswith('202.50.253.'):
        grp = 'us'
        it_idx += 1
        label = f'🇮🇹 意大利 米兰 SS-{it_idx}'
    else:
        grp = 'us'
        label = f"{n['proto'].upper()} {n['server']}"
    # 节点名带上实测延迟，方便用户直观看速
    avg = n['_avg']
    eta = f'{avg}ms' if avg < 1000 else f'{avg/1000:.1f}s'
    stable = '★' if n.get('ok_count', 0) >= 4 else '☆'
    full = f'{label} {eta} {stable}'
    link = rewrite_name(n['link'], full)
    rec = {'name': full, 'link': link, 'avg': avg, 'ok': n.get('ok_count')}
    alln.append(rec)
    if grp == 'asia':
        asia.append(rec)
    else:
        us.append(rec)

for fn, lst in (('asia.txt', asia), ('us.txt', us), ('all.txt', alln)):
    with open(os.path.join(OUT_DIR, fn), 'w', encoding='utf-8') as f:
        f.write('\n'.join(x['link'] for x in lst) + '\n')
    print(fn, len(lst))
    for x in lst:
        print('  ', x['name'], x['ok'])
