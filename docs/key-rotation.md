# 更换模型 Key（不停机）

llm-gateway 持有千问、DeepSeek、OpenAI 的 Key。本文说明怎么在不重启网关、不中断请求的情况下更换，设计理由见 [ADR-0043](adr/0043-model-key-rotation.md)。

## 1. 原理

设了 `TRUSTSCF_LLM_GATEWAY_KEY_DIRECTORY` 后，网关每次调用厂商前都重新读这个目录里的 Key 文件，文件名与环境变量同名：

| 厂商 | 文件名 |
|---|---|
| 千问（百炼） | `TRUSTSCF_DASHSCOPE_API_KEY` |
| DeepSeek | `TRUSTSCF_DEEPSEEK_API_KEY` |
| OpenAI | `TRUSTSCF_OPENAI_API_KEY` |

文件优先于同名环境变量；没有文件的厂商仍用环境变量。文件用过之后，如果变成空的、丢失或含非法字符，网关继续用上一把有效的 Key，并记一条 `provider_key_ignored` 警告。

不停机靠的是新旧 Key 有一段时间同时有效，所以顺序固定为：**先建新 Key，再切换，确认没有人用旧 Key 之后才删旧 Key**。百炼一个账号在一个地域最多 50 把 Key，删除后立即失效且不能恢复（[官方说明](https://help.aliyun.com/zh/model-studio/apikey)，2026-12-22 查）。

## 2. 步骤

**第 1 步：建新 Key。** 在厂商控制台新建，不要用「重置」，也先不要动旧 Key。权限、可用模型、IP 白名单照旧 Key 设。

**第 2 步：单独测新 Key。** 网关不会验证新 Key 对不对，厂商返回 401 也不会切到别家，所以先测再换。`read -rs` 让 Key 不显示，也不进命令历史：

```bash
( read -rsp '新 Key: ' TRUSTSCF_DASHSCOPE_API_KEY; export TRUSTSCF_DASHSCOPE_API_KEY; make ai-probe )
```

`make ai-probe` 只测百炼和 Anthropic，会发真实的小请求。其他厂商用同样方式自己发一次最小请求。

**第 3 步：切换。** 按部署方式选一种。

单机，直接换文件。先写临时文件再改名，网关不会读到写了一半的内容。文件要让网关的运行账号能读：

```bash
cd <Key 目录>
( umask 077; read -rsp '新 Key: ' K; printf %s "$K" > .next && mv .next TRUSTSCF_DASHSCOPE_API_KEY )
```

Kubernetes，改 Secret。chart 已把 `llm-gateway-env` 里的三个 Key 挂成文件：

```bash
( read -rsp '新 Key: ' K; printf '{"stringData":{"TRUSTSCF_DASHSCOPE_API_KEY":"%s"}}' "$K" \
  | kubectl -n trustscf-dev patch secret llm-gateway-env --patch-file=/dev/stdin )
```

单机立即生效。Kubernetes 要等 kubelet 同步文件，实测 69 秒，按两分钟准备。

**第 4 步：确认每个实例都换了。** 看新 Key 的指纹（SHA-256 前 8 位），再和每个 Pod 里的文件比对，要全部一致：

```bash
( read -rsp '新 Key: ' K; printf %s "$K" | sha256sum | cut -c1-8 )
for p in $(kubectl -n trustscf-dev get pods -l app.kubernetes.io/instance=llm-gateway -o name); do
  kubectl -n trustscf-dev exec "$p" -- sh -c \
    'tr -d "[:space:]" < /etc/trustscf/model-keys/TRUSTSCF_DASHSCOPE_API_KEY | sha256sum | cut -c1-8'
done
```

网关第一次用新 Key 时还会记一条 `provider_key_loaded`，带同样的指纹。日志里不会出现 Key 本身。再看有没有 `upstream_failure` 且 `status` 为 401 的日志：有就是新 Key 不对，把旧 Key 按第 3 步换回去即可，此时旧 Key 还有效。

**第 5 步：处理不经过网关的使用者。** knowledge、risk-agent 默认直连厂商，各自的 Secret 里也有千问 Key，它们只在启动时读一次。更新 `knowledge-env`、`risk-agent-env` 后执行 `kubectl -n trustscf-dev rollout restart deploy/<服务>`，滚动更新会先起新 Pod 再停旧的。设了 `TRUSTSCF_AI_GATEWAY_ENABLED=true` 的服务只经网关调用，不需要自己的 Key，可以直接从它的 Secret 里删掉。另外检查 `.env`、CI 和云端会话的环境变量。

**第 6 步：删旧 Key。** 在厂商控制台看旧 Key 的最近使用时间或用量不再增长（控制台没有这项就等 10 分钟），再删除。然后再看一遍 401 日志。

## 3. Key 泄露时

顺序不变，但不等：建新 Key、切换、第 4 步确认后立刻删旧 Key，单机不到一分钟，Kubernetes 约两分钟。如果旧 Key 正在被大量盗用，就先删旧 Key，代价是切换完成前网关对该厂商的请求都返回 401。之后到厂商控制台核对用量，并与网关的 `/v1/usage` 对比，差额就是网关以外的使用。

## 4. 演示

```bash
make demo-key-rotation
```

只需要 JDK 25，不需要 Docker 和真实 Key。它启动一个真实的网关进程和一个会检查 Key 的假上游，两把 Key 都是现场随机生成的。8 个并发持续请求，同时按上面的顺序换 Key，任何一次请求不是 200 就失败。最后故意换回已吊销的 Key，确认会得到 401，证明假上游确实在检查。

2026-12-22 在云端会话的结果：

| 环境 | 请求 | 结果 | 新 Key 生效 |
|---|---|---|---|
| 单机，`make demo-key-rotation` | 2323 次 | 全部 200，同一进程 | 6 毫秒 |
| 单节点 k3s v1.33.6，1 个 Pod，用本仓库的 chart 和假上游 | 4461 次 | 全部 200，同一 Pod，重启 0 次 | 改 Secret 后 69 秒 |

没有用真实厂商的 Key 验证过，也没有测过多副本。

## 5. 正式环境的建议

现在 Key 以明文放在环境变量或 Kubernetes Secret 里，而 Secret 默认只是 base64 编码。正式环境建议：

- **Key 存进密钥管理服务**，例如阿里云 KMS 凭据管家或 HashiCorp Vault，由它管权限、版本和访问审计。
- **由同步组件写成文件，网关代码不变**。阿里云 ACK 可用 [ack-secret-manager](https://www.alibabacloud.com/help/zh/ack/ack-managed-and-ack-dedicated/security-and-compliance/use-ack-secret-manager-to-import-alibaba-cloud-kms-service-credentials) 把 KMS 凭据同步成 Secret；Vault 可用 Vault Agent 直接渲染文件。轮换时只改密钥管理服务里的值。
- **打开 Kubernetes 的静态加密**，并限制谁能读 `llm-gateway-env`。
- **所有服务都经网关调用**，其他服务不再持有厂商 Key，泄露面和轮换步骤都会变小。
- **每个环境一把 Key**，在厂商侧限定模型、来源 IP 和消费额度。
- **定期轮换**，例如每 90 天，人员离开或怀疑泄露时立即换。

本仓库只写了建议，没有接入这些服务。
