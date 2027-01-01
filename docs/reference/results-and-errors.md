# 返回结果与错误码

每次调用都会得到一个 `status`，失败时另有错误码。Android SDK、MCP 工具和命令行都返回这些内容。

## 返回状态

| `status` | 含义 | 调用方该怎么做 |
|---|---|---|
| `ok` | 已完成 | 使用 `result` |
| `accepted` | 长任务已受理，不代表已经完成 | 用 `jobRef` 里的查询能力获取结果 |
| `error` | 没有派发，或 Service 明确报告失败 | 看 `error.execution` 判断是否产生了影响 |
| `unknown` | 没收到结果，**可能已经执行** | 按下面的重试规则处理，不要直接当作失败重做 |

只有 `error` 会带 `error.execution`，取值为 `not_started`（没有执行）、`partial`（执行了一部分）和 `executed`（已执行）。没有这个字段表示影响不明，不能当作没有执行。

## 重试规则

SDK、Bridge 和 Runtime 都不会自动重试。每项能力在描述符里用 `retryPolicy` 声明能否重试，没有声明时按 `unsafe` 处理。遇到 `unknown`，或 `error` 没有说明执行影响时，按下表处理：

| `retryPolicy` | 适用的能力 | 调用方该怎么做 |
|---|---|---|
| `read_only` | 查询、搜索、读取快照 | 直接再调用一次 |
| `safe` | 能按幂等键去重的写入 | 用相同的幂等键和相同参数再调用，不会重复执行。这类能力每次调用都必须带幂等键 |
| `unsafe` | 点击、输入、发送等重复执行会产生新影响的操作 | 先查询任务或当前状态，确认没有执行再重新发起。无法确认时交给用户决定 |

幂等键是调用方给一次操作的唯一编号，要在首次调用前生成并保存，重试时沿用同一个。

## 错误码

下面是 Runtime、SDK 和各 Service 共用的全部错误码：

| 错误码 | 原因 |
|---|---|
| `INVALID_REQUEST` | 参数或文件不符合要求，或缺少 `sessionId`、幂等键 |
| `CAPABILITY_UNAVAILABLE` | 没有这个能力，或 Service 未安装、已禁用 |
| `UNSUPPORTED_CAPABILITY_VERSION` | 没有兼容的版本 |
| `RUNTIME_OUTDATED` | 设备上的 Runtime 太旧，不支持这个 SDK 或用到的新功能，需要更新 Runtime |
| `UNSUPPORTED_PROTOCOL` | 没有共同支持的协议版本，通常是用 0.8.0 或更早的测试版 SDK 构建的应用，需要换成 1.0 重新构建 |
| `SERVICE_UNAVAILABLE` | Service 启动失败或没有响应 |
| `SERVICE_BUSY` | Service 正忙，本次没有执行 |
| `RESOURCE_BUSY` | 界面正被其他操作占用 |
| `RESOURCE_UNCONFIRMED` | 正在确认界面是否已空闲，稍后再试 |
| `RESOURCE_EXHAUSTED` | 同时进行的请求太多，或上传的文件超过额度 |
| `FILE_UNAVAILABLE` | 文件不存在、已过期、不属于这条连接或授权已撤销。`runtime-mcp` 上传失败时也返回它，本次没有执行 |
| `IDEMPOTENCY_CONFLICT` | 这个幂等键已用于另一份参数。由 Service 判断，换一个键再试 |
| `DEADLINE_EXCEEDED` | 超时。`status` 为 `unknown` 时可能已经执行 |
| `CANCELLED` | 调用已取消。是否产生影响看 `error.execution` |
| `SERVICE_DISCONNECTED`、`CONNECTION_LOST` | 执行期间 Service 退出，或与 Runtime 的连接断开。没有等到连接时也返回 `CONNECTION_LOST`，执行影响为 `not_started` |
| `ACCESS_PENDING` | 用户还没有决定是否允许这个应用或这台虚拟机，本次没有执行 |
| `PERMISSION_DENIED` | 用户没有允许，或撤销了授权 |
| `RESPONSE_TOO_LARGE` | 返回内容超过上限。查询能力列表时缩小范围；调用能力时通常已经执行 |
| `INVALID_SERVICE_RESPONSE` | Service 的答复不符合约定，`status` 为 `unknown`，可能已经执行 |
| `INTERNAL` | Runtime 或 Service 内部出错，原因看错误说明和日志 |

Service 也可以返回自己的错误码，例如 `CONFLICT` 或 `USER_INTERRUPTED`，平台会原样转发，含义看该 Service 的说明。

取消请求的答复见[设计文档 §7.2](../design/runtime-service.md#72-调度超时与取消)，订阅和连接结束的原因见[协议文档](../../contract/wire/README.md)。Service 没能接入 Runtime 时显示的代码是另一组，见[接入失败的代码](service-api.md#接入失败的代码)。
