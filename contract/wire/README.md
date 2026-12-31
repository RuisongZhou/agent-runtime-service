# 对上协议

Android 本机调用方和 Guest 用同一套 JSON 封套。本机经 Binder（`IRuntime`）传递封套的 UTF-8 字节，Guest 经任意可靠字节流传递帧。`fixtures/` 是 Kotlin 与 Rust 两侧共用的样例，两边的单元测试都读取它。

## 帧

每帧是 4 字节大端长度加一个 UTF-8 JSON 对象 `{"type": ..., "body": {...}}`，JSON 最大 260 KiB，单个封套最大 256 KiB。长度的最高位为 1 时，JSON 后面还有[文件内容](#文件)。长度非法时关闭连接。长度正确但内容不是合法消息的帧直接跳过，因为一条连接可能由多个调用方共用。未知 `type` 忽略。

JSON 必须符合 RFC 8259，业务正文最多嵌套 32 层。Runtime 不转发 `NaN` 之类其他解析器会拒绝的内容。连接建立后 10 秒内没有 `hello` 时关闭。其他应用里的 Agent 须先发送[接入首帧](#配对)。

| type | 方向 | body |
|---|---|---|
| `guest` | 网关 → Runtime | `guestId`。只在宿主网关接入时作为首帧，由宿主侧组件担保 |
| `pair` | 其他应用里的 Agent → Runtime | `secret`、`name`、可选 `renew` 和 `checkOnly`。只作为首帧，见[配对](#配对) |
| `pairResult` | Runtime → Agent | `status`，等待用户处理时带 `code` |
| `hello` | 客户端 → Runtime | `protocolVersions`、`client` |
| `welcome` | Runtime → 客户端 | `protocolVersion`、`instanceId`、`buildId`、`catalogRevision`、`maxInFlight`、`maxMessageBytes`、`time` |
| `discover`、`call`、`getHealth`、`cancel` | 客户端 → Runtime | 请求封套 |
| `readFile`、`writeFile` | 客户端 → Runtime | 请求封套，见[文件](#文件) |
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

### 版本协商

客户端在 `hello.protocolVersions` 中列出自己支持的全部协议版本，每个版本是一个整数的字符串，目前只有 `"1"`。Runtime 选用双方都支持的最高版本，写入 `welcome.protocolVersion`，之后的请求封套都带这个版本。没有共同的版本时，Runtime 拒绝连接，Guest Bridge 对虚拟机内的客户端也一样：

| `code` | 含义 |
|---|---|
| `RUNTIME_OUTDATED` | 客户端列出的版本都比对方新。需要更新 Runtime，经 Bridge 连接时也可能是 Bridge 太旧 |
| `UNSUPPORTED_PROTOCOL` | 没有列出版本、版本格式不对，或列出的版本对方不支持 |

协议只增加内容。收到不认识的字段和帧类型时忽略，不要报错。`fixtures/` 里已发布的样例不能删改。

## 配对

其他应用里的 Agent 连接 `unix-abstract:com.kylinos.ai.capability.guest`，首帧必须是 `pair`。Runtime 从内核取得对方的 UID。UID 为 root 或 system 的连接按宿主网关处理，首帧是 `guest`。

- `secret` 是 Agent 自己生成并保存的随机口令，格式为 64 个小写十六进制字符（32 字节）。普通配对的每条连接都用同一个口令。
- `name` 显示给用户。Runtime 只保留文字、数字、空格和 `._-`，最多 48 个字符。
- `checkOnly` 为 `true` 时只检查接入状态，优先于 `renew`。有授权就连接，查不到记录时返回 `revoked`，绝不生成新申请。恢复授权只能由管理应用经 Binder 提交。
- `renew` 为 `true` 时，在申请过期、被拒绝或授权被撤销之后重新申请。只应在用户要求时使用。

| `status` | 含义 | Agent 应该 |
|---|---|---|
| `allowed` | 已允许。连接保留，接着发 `hello` | 正常使用 |
| `pending` | 等待用户处理，`code` 是 6 位配对码 | 显示配对码，隔几秒用新连接再问 |
| `revoked` | 用户已撤销，或检查时已无记录 | 每 5 秒带 `checkOnly` 检查一次。用户也可以要求带 `renew` 主动重新申请 |
| `denied`、`expired` | 用户拒绝，或申请超过 5 分钟没有处理 | 停止询问，用户要求时带 `renew` 重新申请 |
| `invalid` | 口令格式错误，或属于另一个 UID | 停止询问，换用新口令 |
| `busy` | 申请或连接太多 | 逐步拉长间隔再试 |

受信应用仍发相同的 `pair` 首帧，必须有格式正确的 `secret`。Runtime 每次从内核 UID 核实当前用户的唯一包名和当前签名证书。命中有效受信记录直接返回 `allowed`，不产生申请或配对码。已在等待的程序按原流程再次询问即可。应用内所有程序和口令共享一个 callerId 和 4 个连接名额，计入全局 16 条上限。自报名称、口令和首帧均不能设置受信。

受信记录已撤销时一律返回 `revoked`，换口令或 `renew` 也不会发起申请。用户在管理页恢复后，下次检查可以连接。移出名单后走普通配对，原授权失效。身份无法核实或证书变化时不匹配受信记录。以上规则不改变服务范围、诊断权限或订阅的生命周期。

除 `allowed` 外，Runtime 答复后立即关闭连接，等待用户处理期间不占用会话。首帧不是 `pair`，或同一 UID 未答复的连接过多时，直接关闭且不答复。从连接到取走答复最多 3 秒，超时也直接关闭。

限额如下：同一 UID 最多 2 个待处理申请，10 分钟内最多 6 个新申请；全部 UID 合计最多 16 个待处理申请；每个已允许的 Agent 最多 4 条连接，合计最多 16 条。

未允许的服务在目录中不可见，调用和健康查询的答复与未安装的服务相同。服务范围改变后，Runtime 以 `PERMISSION_DENIED` 结束被取消的服务的订阅，拒绝还没有派发的调用，丢弃还没有发出的事件，并发送 `catalogChanged`。之后重新允许这些服务，也需要重新订阅。Runtime 收到请求时就确定它能用哪些服务：当时没有允许的，或者处理之前被取消过的，即使又重新允许，也按未安装的服务答复，需要重新发送。撤销后，等正在执行的调用答复完再以 `goodbye` 关闭连接。

### Android 应用

没有 `ACCESS_RUNTIME` 权限的 Android 应用不使用 `pair` 帧。它绑定 Action `com.kylinos.ai.capability.action.APP_RUNTIME`，再调用 `IRuntime.connect`。Runtime 从 Binder 取得 UID 并核实包名和签名证书，所以没有口令和配对码。

`hello` 可带 `renewAccess: true`，在申请过期、被拒绝或被移出名单后重新申请，只应在用户要求时使用。其他入口忽略这个字段。没有连上时，`ConnectResult.connection` 为空，`message` 是带错误码的响应封套：

| `error.code` | 含义 | 应用应该 |
|---|---|---|
| `ACCESS_PENDING` | 等待用户处理 | 隔几秒再连接一次，不带 `renewAccess` |
| `PERMISSION_DENIED` | 用户拒绝、没有及时处理、撤销或移出名单，或者应用身份无法核实 | 停止询问。用户要求时带 `renewAccess` 重新连接。撤销后须由用户先恢复 |
| `RESOURCE_EXHAUSTED` | 连接或申请太多 | 稍后再试 |

申请限额与配对相同。连接由 Runtime 结束时，客户端会收到 `IRuntimeClientCallback.onDisconnected`。

## 时间

`deadline` 是宿主时钟下的绝对时间。虚拟机时钟可能与宿主不同，客户端用 `welcome.time` 加本地单调时钟的流逝时间换算，收到带 `time` 的 `ping` 时重新校准。

同一连接上的请求按到达顺序处理，紧跟在调用之后的取消一定能找到该调用。

## 事件流控

每个订阅各有一个窗口，未确认的事件最多 16 条。客户端处理完一条后发 `ackEvents`。窗口满时 Runtime 最多再缓冲 64 条或 256 KiB，超出后以 `SLOW_CONSUMER` 结束该订阅，其他订阅和调用不受影响。序号出现缺口说明事件丢失，调用方重新读取当前状态。

## 文件

调用和结果都可以附带文件。文件信息在封套里，内容另外分块传输。本机调用方用 `IRuntimeConnection` 的 `callWithFiles` 和 `openFile` 直接传递描述符，不使用下面的请求。

**帧。** 长度字段的最高位为 1 时，其余 31 位仍是 JSON 的长度，JSON 后面跟 4 字节大端长度和相应的原始字节，最多 256 KiB，可以为 0。只有 `writeFile` 的请求和 `readFile` 的成功响应使用这种帧。

**封套。** 响应可带 `files`，`call` 请求也可带 `files`，最多 8 项：

| 字段 | 响应 | `call` 请求 |
|---|---|---|
| `fileId` | 用于 `readFile` | 由 `writeFile` 返回 |
| `name` | 正文用它指代文件，在一次调用里不重复。1 至 255 字节，不含 `/` 和控制字符 | 同左 |
| `size` | 字节数 | 必须与上传的内容一致 |
| `mimeType` | 可选，不带参数 | 同左 |
| `writable` | 本机调用方能否直接修改 | 无 |
| `publicPath` | 可选，公共目录里的相对路径，例如 `Download/报告.pdf` | 无 |

**请求。** 两种请求都没有 `sessionId` 之类的调用上下文：

| 请求 | 字段 | 成功时 |
|---|---|---|
| `readFile` | `fileId`、`offset` | 从 `offset` 开始的一块内容，`result.eof` 表示是否读完。除最后一块外都是 256 KiB |
| `writeFile` | `offset` 和一块内容。第一块不带 `fileId`，后面各块都带上 | `result.fileId` |

第一块的响应到达后，其余各块可以同时发送，不必按顺序。每条连接同时最多 8 个文件请求，超出时返回 `RESOURCE_EXHAUSTED`，稍后可以重发同一块。上传的内容超过额度时也返回这个错误，文件随即关闭，再次使用会得到 `FILE_UNAVAILABLE`。

文件属于收到它或上传它的连接，断开后失效。编号不存在、已过期、不属于这条连接或授权已撤销时，都返回 `FILE_UNAVAILABLE`。上传的文件只能用于一次 `call`，调用被拒绝后也不能再用。

## 重启与断连

`instanceId` 变化表示 Runtime 已重启，目录、Schema 缓存和订阅全部失效。断连时已发出的调用按 `unknown` 处理，尚未发出的按 `error` 加 `not_started` 处理，客户端和 Bridge 都不自动重发。
