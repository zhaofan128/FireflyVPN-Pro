# 节点采集与测速工具

这些脚本用于从公开免费节点源采集节点、用 Linux 版 sing-box 逐个测试连通性，并生成 `nodes/*.txt`。

## 依赖

- Python 3（仅标准库）
- Linux 版 sing-box 1.14.x（放在 `tools/` 上一级目录：`../sing-box-1.14.9-linux-amd64/sing-box`）

## 流程

1. `parse_nodes.py`：把订阅文本解析为 sing-box outbound（输出 `nodes_raw.json`）。
2. `test_subset.py`：启动 sing-box + Clash API，对每个节点执行 `http://www.gstatic.com/generate_204` 与 `https://cp.cloudflare.com/generate_204` 延迟测试，仅保留通过节点，输出结果 JSON。
   ```bash
   NODES_FILE=nodes_valid.json OUT_FILE=results_working.json ROUNDS=2 TIMEOUT=6000 WORKERS=12 python3 test_subset.py
   ```
3. 将多轮测试中稳定存活的节点整理成 `results_working_geo.json` 后执行：
   ```bash
   python3 build_public_nodes.py
   ```
   生成 `out_nodes/{asia,us,all}.txt`，复制到仓库根目录 `nodes/` 和 `app/src/main/assets/public_nodes/` 即可。

> 测速结果与运行地网络有关，建议在中国大陆网络环境下执行，结果更贴近实际使用。
