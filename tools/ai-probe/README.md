# ai-probe

T201：测本机到模型厂商的连通性与延迟（ADR-0014）。只要 bash、curl、awk，不需要 JDK，可以直接在 dev-aws、Kamatera 上跑。

```bash
make ai-probe                                   # 只测连通性（无 Key 时，401 也说明网络通）
make ai-probe ARGS="--rounds 10"
make ai-probe ARGS="--env-file /opt/trustscf/deploy/.env"   # 从 .env 读两把 Key，再测真实小调用
```

Key 从环境变量 `TRUSTSCF_DASHSCOPE_API_KEY`、`TRUSTSCF_ANTHROPIC_API_KEY` 读，或用 `--env-file` 只读这两行（不 `source` 整个文件）。Key 经 stdin 交给 curl，不出现在命令行（`ps` 看不到），也不打印。

每轮新建连接，所以 `total` 含 TLS 握手；服务里的客户端会复用连接，只有第一次付这笔开销。真实调用每次只要 8 个输出 token，10 轮的花费可以忽略。

输出列：`http` 是各状态码出现次数；`connect`、`tls`、`ttfb`、`total` 是中位数（毫秒）；`first` 是第一个成功轮次的总耗时；`max` 是最大值。连不上（`000`）的轮次只计入 `http` 列，不参与耗时统计；全部失败时耗时列显示 `-`。经代理的环境（如云端会话）`connect` 接近 0，看 `tls` 与 `ttfb` 即可。
