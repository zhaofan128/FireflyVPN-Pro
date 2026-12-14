# 节点采集与测速工具

这些脚本用于从公开免费节点源采集节点、用 Linux 版 sing-box 逐个测试连通性，并生成 `nodes/*.txt`。
GitHub Actions 已通过 `.github/workflows/refresh-nodes.yml` 每天自动执行整套流程，通常无需手动运行。

## 依赖

- Python 3（仅标准库）
- Linux 版 sing-box 1.14.x（放在 `tools/` 目录：`tools/sing-box-1.14.9-linux-amd64/sing-box`）

## 流程

1. 从 `tools/sources.txt` 中的订阅源下载文本到 `tools/sources/`（任一源失败可忽略）。
2. `parse_nodes.py`：把订阅文本解析为 sing-box outbound（输出 `tools/nodes_raw.json`），
   自动修正 `xtls-rprx-vision-udp443`、未知 uTLS 指纹、不支持的 SS 加密方式等常见兼容问题。
3. `test_subset.py`：启动 sing-box + Clash API，对每个节点执行 `http://www.gstatic.com/generate_204` 与 `https://cp.cloudflare.com/generate_204` 延迟测试，仅保留通过节点，输出结果 JSON。
   ```bash
   NODES_FILE=tools/nodes_raw.json OUT_FILE=tools/results_working.json ROUNDS=3 TIMEOUT=5000 WORKERS=32 python3 tools/test_subset.py
   ```
4. `build_public_nodes.py` 按节点名称中的国旗/国家关键词分组，生成并安装到客户端：
   ```bash
   python3 tools/build_public_nodes.py tools/results_working.json --install
   ```
   产出 `out_nodes/{jp,asia,us,all}.txt`，同时覆盖仓库根目录 `nodes/` 与 `app/src/main/assets/public_nodes/`。
   只有连续两轮以上实测可用的节点才会保留；Cloudflare 共享出口节点会被剔除。

> 测速结果与运行地网络有关。CI 在境外机房执行，只用于验证“节点是否真的能代理”，
> 客户端会用自己的 URL Test 显示本地真实延迟。
