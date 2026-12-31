# runtime-cli 命令行

`runtime-cli` 不经过 MCP 直接调用能力，每行输出一个 JSON，便于脚本处理。它不收发文件，结果里的 `fileId` 在命令结束后失效，需要文件时使用 [`runtime-mcp`](../guides/connect-agent.md#文件)。它的源码在 [`guest/crates/runtime-cli`](../../guest/crates/runtime-cli)。

## 命令

| 命令 | 作用 |
|---|---|
| `runtime-cli discover` | 列出能力 |
| `runtime-cli call SERVICE CAPABILITY VERSION [JSON]` | 调用能力 |
| `runtime-cli health SERVICE` | 查看 Service 状态 |
| `runtime-cli cancel-job SERVICE JOB` | 取消长任务 |
| `runtime-cli watch` | 持续显示能力列表的变化 |
| `runtime-cli info` | 显示 Runtime 的版本和连接信息 |

## 选项

| 选项 | 用于 | 作用 |
|---|---|---|
| `--service ID`、`--capability ID` | `discover` | 只列出指定的 Service 或能力 |
| `--full` | `discover` | 包含参数格式等详情 |
| `--refresh` | `discover` | 先让 Runtime 重新扫描已安装的应用 |
| `--session ID`、`--project ID` | `call`、`cancel-job` | 指定 Agent 会话和项目 |
| `--key KEY` | `call` | 幂等键，`safe` 能力必须提供 |
| `--events N` | `call` | 订阅成功后接收 N 条事件 |
| `--timeout MS` | 需要等待答复的命令 | 最多等待的毫秒数，默认 10000 |
| `--endpoint ADDR` | 所有命令 | Runtime 的地址，见[连接地址](#连接地址) |

## 退出码

| 退出码 | 含义 |
|---|---|
| 0 | 成功或已受理 |
| 1 | 失败 |
| 2 | 参数错误或无法连接 |
| 3 | 结果未知，不确定是否已执行 |

## 连接地址

依次取 `--endpoint`、环境变量 `RUNTIME_ENDPOINT`、`unix:/run/agent-runtime/bridge.sock`。支持 `unix:路径`、`unix-abstract:名称`、`tcp:主机:端口` 和 `vsock:CID:端口`。TCP 的主机写 `gateway` 时表示默认网关，虚拟机用它找到宿主。`runtime-mcp --pair` 例外，它不读取这个环境变量。
