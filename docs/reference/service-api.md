# Service 接口参考

本文供开发 Service 时查阅，第一次接入请先看[开发指南](../guides/develop-service.md)。

## 命名规则

- **`serviceId`**：第三方用域名倒写，如 `com.example.notes`。自有服务用短词，如 `memory`、`phone`、`personal`。不含点的短标识只接受与 Runtime 同签名或证书已配置为可信的应用，用户点「允许」不能解除这个限制。发布后不要再改，否则 Runtime 会把它当成另一个 Service，用户得重新授权。
- **能力 `id`**：用动词，如 `search`、`add`。需要区分对象时用「对象.动词」，如 `tag.list`。不重复服务名。
- **业务参数**：用完整单词和小驼峰，编号以 `Id` 结尾，如 `noteId`。固定选项用有含义的词，如 `summary` 和 `detail`，不用数字代号。
- **协议字段**：`serviceId`、`capabilityId`、`sessionId` 等保持原名。

## 描述符字段

描述符是 `assets` 下的 JSON 文件，由 Manifest 里的 `com.kylinos.ai.capability.descriptor` 指定。文件里不能有注释。Runtime 忽略不认识的字段名，[描述符测试](../guides/develop-service.md#描述符测试)遇到时会报错。

### Service

| 字段 | 必填 | 说明 |
|---|---|---|
| `serviceId` | 是 | 全局标识，见[命名规则](#命名规则)。发布后不要改 |
| `serviceVersion` | 是 | 你的发布版本，只用于显示和诊断 |
| `name` | 是 | 用户和 Agent 都会看到 |
| `description` | 否 | 会附在这个 Service 的每个工具说明里，只写各项能力都需要知道的内容 |
| `capabilities` | 是 | 能力列表 |
| `descriptorVersion` | 否 | 描述符格式的版本，默认 `1.0`，不用写 |

### 能力

| 字段 | 取值 | 说明 |
|---|---|---|
| `id`、`version` | 如 `search`、`1.0` | 必填。版本为 `主版本.次版本`。请求 1.0 时，Runtime 可以使用 1.3 |
| `name` | 文本 | 必填 |
| `description` | 文本 | 可省略，但 Agent 主要靠它选择工具，应当写 |
| `encoding` | `application/json` | 必填，目前只支持这一种 |
| `inputSchema` | 相对描述符的路径 | 必填 |
| `outputSchema` | 相对描述符的路径 | 可选。Runtime 和 SDK 都不检查返回内容是否与它一致 |
| `mode` | 见[调用方式](#调用方式) | 必填 |
| `combines` | `mode` 取值的数组 | 可选，说明还会用到哪些方式，例如 `batch` 能力返回长任务时写 `["job"]` |
| `retryPolicy` | `read_only`、`safe`、`unsafe` | 可选，默认 `unsafe` |
| `cancellable` | `true`、`false` | 可选，默认 `false`，这时取消请求不会送到 Service |
| `session` | `none`、`optional`、`required` | 可选，是否需要先打开业务会话，默认 `none` |
| `interaction` | `none`、`user` | 可选，是否需要用户在屏幕上操作，默认 `none` |
| `exclusiveResource` | `system.ui` | 可选，默认不占用。会弹出界面或自动点击时必须声明，见[占用界面](../guides/develop-service.md#占用界面) |
| `details` | JSON 对象 | 可选，补充数量上限、保留时间等 |

### 限制

| 项目 | 上限 |
|---|---|
| 标识 | 128 个字符，可用字母、数字和 `_ . : @ / -` |
| 描述符和每个 Schema 文件 | 64 KB |
| 一个 Service 的能力 | 128 项 |
| 单次调用的参数或返回 | 240 KB。加上外层字段后，单条请求或响应最多 256 KB |
| 一次调用附带的文件，一次返回的文件 | 各 8 个 |
| 单个文件 | 返回时不限，但 `runtime-mcp` 只下载 64 MiB 以内的。由 Agent 交来的最多 64 MiB |
| 单个事件 | 32 KB |
| 同时进行的调用 | 每个连接 32 个，每个 Service 32 个 |
| 单次调用的时间 | 10 分钟。默认值由调用方决定：`client-sdk` 和 `runtime-cli` 为 10 秒，`runtime-mcp` 为 50 秒 |
| `service-sdk` 默认的工作线程和排队位置 | 8 个和 32 个，占满后返回 `SERVICE_BUSY` |

更大的数据请[作为文件传递](../guides/develop-service.md#返回和接收文件)，不要放进 JSON。完整配置见 [`RuntimeConfig`](../../runtime-service/src/main/kotlin/com/kylinos/ai/capability/RuntimeConfig.kt) 和 [`ContractLimits`](../../contract/src/main/kotlin/com/kylinos/ai/capability/contract/ContractNames.kt)。

## 参数 Schema

最外层必须是 `object`。SDK 在调用 `onInvoke` 之前检查参数，支持这些关键字：

`type`、`enum`、`const`、`required`、`properties`、`additionalProperties`、`items`、`minItems`、`maxItems`、`minLength`、`maxLength`、`minimum`、`maximum`、`exclusiveMinimum`、`exclusiveMaximum`、`anyOf`、`oneOf`、`allOf`，以及指向同一文件内的 `$ref`。

`pattern`、`format`、`uniqueItems` 等其他关键字会被忽略，需要时在代码里检查。引用其他文件的 `$ref` 会使描述符校验失败。

### 文件参数

用 `x-file` 标记哪个参数是文件，例子见[返回和接收文件](../guides/develop-service.md#返回和接收文件)。它只能写在最外层的字符串参数上，或字符串数组的 `items` 上，写在别处时描述符校验失败。

| 字段 | 说明 |
|---|---|
| `accept` | 可选，接受的扩展名（如 `.docx`）或媒体类型（如 `image/*`） |
| `maxSize` | 可选，单个文件的字节数上限 |

两者只让 `runtime-mcp` 提前拒绝，Runtime 和 SDK 都不检查，Service 仍要自己检查文件。标记的参数没有对应的文件，或附带的文件没有参数引用时，SDK 返回 `INVALID_REQUEST`，不执行。

## 调用方式

| `mode` | 适用场景 | 怎么答复 |
|---|---|---|
| `unary` | 截止时间前能有结果 | `call.complete(result)`，可以在 `onInvoke` 返回后从其他线程答复 |
| `batch` | 一次处理多项，逐项返回结果 | `call.complete(result)`。部分失败时用 `call.fail(..., execution = PARTIAL, result = ...)` |
| `job` | 耗时长，先受理再查询结果 | `call.accept(jobId, queryCapability)`，结束时调用 `finishJob(jobId)`。另外提供查询能力，重写 `onCancelJob` 处理取消 |
| `subscription` | 持续推送事件 | `openStream` 后 `call.complete(subscription = ...)`。另外提供退订能力，在里面调用 `closeStream` |
| `session` | 需要保持上下文的连续操作 | `call.complete(session = ...)`，关闭时调用 `finishSession(id)`，例子见[占用界面](../guides/develop-service.md#占用界面) |

任务和会话没有报告结束时，Runtime 会让 Service 一直保持绑定，直到期限：任务为受理时的 `maxRunTime`，默认 1 小时；会话为 `expiresAtEpochMillis`，最长 1 小时，之后的答复再次带上同一个会话时重新计算。断开规则见[Service 什么时候运行](../guides/develop-service.md#service-什么时候运行)。

订阅的写法：

```kotlin
val stream = openStream(call, "clock-${call.invocationId}")
call.complete(subscription = reference(stream, closeCapability = "clock.unwatch"))
thread {
    while (stream.publish(buildJsonObject { put("now", System.currentTimeMillis()) })) Thread.sleep(1_000)
}
```

订阅事件在 MCP 中以日志通知送达，许多 Agent 不会处理。重要状态要另外提供可以主动读取的能力。

所有方式的完整例子见 [`FixtureService`](../../testing/fixture-service/src/main/kotlin/com/example/fixture/FixtureService.kt)。不用 SDK 时可以直接实现 `ICapabilityService`，参考 [`RawService`](../../testing/fixture-service/src/main/kotlin/com/example/fixture/RawService.kt)，在 Manifest 的 `<application>` 里声明 `com.kylinos.ai.capability.interface.min` 和 `com.kylinos.ai.capability.interface.max`（目前都是 `1`），并自行完成[自查表末尾](service-checklist.md#runtime-和-sdk-已经负责的部分)列出的 SDK 职责。

## Agent 实际看到什么

`runtime-mcp` 把每项能力变成一个 MCP 工具：

| 描述符 | 变成 |
|---|---|
| `serviceId` 和能力 `id` | 工具名，如 `com_example_notes__search`。字母、数字、`_` 和 `-` 以外的字符换成 `_`，最长 60 个字符 |
| 能力 `name` | 工具标题。没写 `description` 时也用作说明 |
| Service `name` 和能力 `description` | 说明的开头 |
| Service `description` | 附在每个工具的说明里 |
| `mode`、`interaction`、`exclusiveResource`、`retryPolicy` | 固定的英文提示，例如“需要用户操作设备”，不用自己再写 |
| `inputSchema` | 工具的参数格式。[文件参数](#文件参数)改为说明“填本地文件的绝对路径”，并列出接受的类型和大小 |
| `outputSchema`、`details` | 以 JSON 文本附在说明末尾，各超过 4096 字节时只提示过长 |

同一能力有多个主版本时，最新的用原名，旧的加 `_v1` 这样的后缀。

Agent 看不到 `session` 和 `cancellable`。需要先打开会话时，在 `description` 里写明先调用哪项能力。也不要在说明里要求 Agent 提供 `callerId`、`sessionId` 或 `projectId`，它们由 Runtime 和 `runtime-mcp` 填写。

Agent 收到的是完整回执，你返回的内容在 `result.data` 里，文件在 `files` 里，见[文件](../guides/connect-agent.md#文件)。

## 接入失败的代码

「Runtime 管理」会显示这些代码，也可以用命令查看，`isolated` 开头的行就是没有通过的项：

```sh
adb shell dumpsys activity service com.kylinos.ai.capability/.android.RuntimeService
```

| 代码 | 常见原因 |
|---|---|
| `RESERVED_SERVICE_ID` | 短标识需要可信签名。第三方改用域名倒写的 `serviceId` |
| `PERMISSION_MISMATCH` | 组件没有导出，或没有声明 `BIND_CAPABILITY_SERVICE` |
| `INVALID_DESCRIPTOR` | `meta-data` 缺失，JSON 或 Schema 有错。只是某项能力的取值不认识时，只停用这一项 |
| `RUNTIME_OUTDATED` | 用到了这个 Runtime 不支持的功能，需要更新 Runtime。通常只停用相应的能力 |
| `SERVICE_OUTDATED` | 应用没有声明接口版本，通常是用 0.8.0 或更早的测试版 SDK 构建的。换成 1.0 重新构建 |
| `DUPLICATE_SERVICE_ID` | 别的应用先启用了同一个 `serviceId` |
| `CONTRACT_CONFLICT` | 运行中的 Service 报告的能力与 APK 里的描述符不一致 |

调用时的错误码见[返回结果与错误码](results-and-errors.md#错误码)。用户没有给调用方勾选这个 Service 时，返回 `CAPABILITY_UNAVAILABLE`，与没有安装时相同。

## 调用方标识

`callerId` 由 Runtime 核实，格式取决于调用方：

| 调用方 | `callerId` | 是否会变 |
|---|---|---|
| 同签名或系统特权应用 | `android:u0:包名` | 不变 |
| 用户允许的应用、智能体和虚拟机 | `agent:随机标识` | 恢复接入或重新允许后会变 |
| 由系统组件经 vsock 接入的虚拟机 | `guest:虚拟机标识` | 由这个组件决定 |

`callerName` 可能重名，也可能由对方自报，只用于显示。`sessionId` 和 `projectId` 由调用方填写，不能作为权限依据。
