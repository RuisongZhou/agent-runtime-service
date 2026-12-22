# 对上协议

Android 本机调用方和 Guest 用同一套 JSON 封套。本机经 Binder（`IAgentRuntime`）传递封套的 UTF-8 字节，Guest 经任意可靠字节流传递帧。`fixtures/` 是 Kotlin 与 Rust 两侧共用的样例，两边的单元测试都读取它。

## 帧

每帧是 4 字节大端长度加一个 UTF-8 JSON 对象 `{"type": ..., "body": {...}}`，JSON 最大 260 KiB，单个封套最大 256 KiB。长度非法时关闭连接。长度正确但内容不是合法消息的帧直接跳过，因为一条连接可能由多个调用方共用。未知 `type` 忽略。

JSON 必须符合 RFC 8259，业务正文最多嵌套 32 层。Runtime 不转发 `NaN` 之类其他解析器会拒绝的内容。连接建立后 10 秒内没有 `hello` 时关闭。

| type | 方向 | body |
|---|---|---|
| `guest` | 网关 → Runtime | `guestId`。只在宿主网关接入时作为首帧，由宿主侧组件担保 |
| `hello` | 客户端 → Runtime | `protocolVersions`、`client` |
| `welcome` | Runtime → 客户端 | `protocolVersion`、`instanceId`、`buildId`、`catalogRevision`、`maxInFlight`、`maxMessageBytes`、`time` |
| `discover`、`call`、`getHealth`、`cancel` | 客户端 → Runtime | 请求封套 |
| `response` | Runtime → 客户端 | 响应封套 |
| `progress` | Runtime → 客户端 | `requestId`、`sequence`、`payload`，可能丢弃 |
| `event` | Runtime → 客户端 | `serviceId`、`subscriptionId`、`sequence`、可选 `cursor`、`payload` |
| `ackEvents` | 客户端 → Runtime | `serviceId`、`subscriptionId`、`count` |
| `dropSubscription` | 客户端 → Runtime | `serviceId`、`subscriptionId`。订阅者已离开而连接仍在时使用，例如 Bridge 的一个本地客户端退出 |
| `subscriptionClosed` | Runtime → 客户端 | `serviceId`、`subscriptionId`、`reason`、`lastSequence` |
| `catalogChanged` | Runtime → 客户端 | `catalogRevision` |
| `ping`、`pong` | 双向 | Runtime 发出的 `ping` 带宿主时间 `time`，其余为空对象 |
| `goodbye` | 双向 | `reason`，拒绝连接时带 `code` |

Guest Bridge 向虚拟机内的客户端提供同一套协议。Bridge 与宿主重新连接后，会再次向本地客户端发送 `welcome`，客户端据此重置时间基准、目录缓存和订阅。

连接的发起方不影响协议角色。宿主主动连到虚拟机时，仍由虚拟机一侧先发 `hello`。

## 时间

`deadline` 是宿主时钟下的绝对时间。虚拟机时钟可能与宿主不同，客户端用 `welcome.time` 加本地单调时钟的流逝时间换算，收到带 `time` 的 `ping` 时重新校准。

同一连接上的请求按到达顺序处理，紧跟在调用之后的取消一定能找到该调用。

## 事件流控

每个订阅各有一个窗口，未确认的事件最多 16 条。客户端处理完一条后发 `ackEvents`。窗口满时 Runtime 最多再缓冲 64 条或 256 KiB，超出后以 `SLOW_CONSUMER` 结束该订阅，其他订阅和调用不受影响。序号出现缺口说明事件丢失，调用方重新读取当前状态。

## 重启与断连

`instanceId` 变化表示 Runtime 已重启，目录、Schema 缓存和订阅全部失效。断连时已发出的调用按 `unknown` 处理，尚未发出的按 `error` 加 `not_started` 处理，客户端和 Bridge 都不自动重发。
