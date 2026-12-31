# Runtime

[![CI](https://github.com/RuisongZhou/agent-runtime-service/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/RuisongZhou/agent-runtime-service/actions/workflows/ci.yml)

Runtime 是 Android 上的能力调用平台，为麒麟100 开发。它让 AI Agent 用同一套接口发现和调用手机上的各种能力，例如搜索记忆、操作界面、拍照。

- **能力提供方**写一个 Android Service，附上一份 JSON 说明。安装后 Runtime 就能发现它。其他开发者可以用自己的证书签名，用户在「Runtime 管理」里允许后即可启用，无需修改或重装平台。
- **能力调用方**可以是 Android 应用、虚拟机里的 Agent，也可以是其他应用里的 Agent。与平台不同签名的应用和其中的 Agent 须经用户允许。平台负责查找、转发、超时、取消和事件推送。

平台不认识任何具体 Service，也不保存业务数据。

**目录**：[工作原理](#工作原理) · [快速上手](#快速上手) · [开发一个 Service](#开发一个-service) · [调用能力](#调用能力) · [返回结果与重试](#返回结果与重试) · [界面占用](#界面占用) · [用 Freehands 操作界面](#用-freehands-操作界面) · [部署](#部署) · [Runtime 管理](#runtime-管理) · [排查问题](#排查问题) · [构建与测试](#构建与测试) · [项目结构](#项目结构)

## 工作原理

```mermaid
flowchart LR
  subgraph VM[虚拟机]
    Agent[Agent] --> Tools["runtime-cli / runtime-mcp"]
    Tools --> Bridge[guest-bridge]
  end
  subgraph Host[Android 宿主]
    App["Android APP（含其他 Service）"] -->|client-sdk| Runtime[Runtime]
    Runtime -->|绑定并调用| A[Service A]
    Runtime -->|绑定并调用| B[Service B]
  end
  Bridge -->|vsock| Runtime
  Other["其他应用里的 Agent<br>runtime-mcp --pair"] -->|用户允许后| Runtime
```

| 名词 | 含义 |
|---|---|
| Runtime | 本仓库的能力调用平台，入口组件为 `RuntimeService` |
| Service | 提供能力的 Android Service 组件，写在各自的 APK 里 |
| 能力（capability） | Service 提供的一项功能，用 `serviceId` + `capabilityId` + 版本定位，例如 `com.example.notes` 的 `search` 1.0 |
| 描述符 | APK 里的 `service.json`，说明有哪些能力、参数格式和能否重试 |
| `runtime-mcp` | 跟 Agent 运行在一起的程序，把能力变成 MCP 工具。每个 Agent 会话一个 |
| `guest-bridge` | 虚拟机里的常驻程序，维持与宿主的连接，供虚拟机里的程序共用。它不懂 MCP，也不知道有哪些能力 |
| `sessionId` | 标识是哪个 Agent 在调用，由调用方填写，不同 Agent 不能相同 |

Service 平时不运行。第一次被调用时，Runtime 才启动并绑定它。

每个模块的职责、输入输出和边界见[模块边界](docs/design/modules.md)。

## 快速上手

下面在模拟器上装好 Runtime 和一个测试 Service，再从电脑上调用它。

### 1. 准备环境

| 需要 | 版本 |
|---|---|
| JDK | 17 |
| Android SDK | platform 36、build-tools 36 |
| Rust | stable |
| 设备 | Android 14（API 34）以上的 arm64 模拟器，支持 `adb root`。带 Google Play 的镜像不支持 |

```sh
export ANDROID_HOME=/path/to/android-sdk
rustup target add aarch64-unknown-linux-musl
```

以下命令都在仓库根目录执行。

### 2. 安装 Runtime 和测试 Service

```sh
./gradlew :runtime-service:assembleDebug :testing:fixture-service:assembleAlphaDebug

adb install -r runtime-service/build/outputs/apk/debug/runtime-service-debug.apk
adb install -r testing/fixture-service/build/outputs/apk/alpha/debug/fixture-service-alpha-debug.apk
```

### 3. 启动 Runtime 并从电脑连接

`host-gateway` 是开发用的转接程序，在模拟器里运行，把 TCP 端口接到 Runtime。它只能配合调试版 Runtime 使用，并且需要 root。

```sh
(cd guest && cargo build --release --target aarch64-unknown-linux-musl -p host-gateway)

adb root && adb wait-for-device
adb shell am start-foreground-service -n com.kylinos.ai.capability/.android.RuntimeService
adb push guest/target/aarch64-unknown-linux-musl/release/host-gateway /data/local/tmp/
adb shell "nohup /data/local/tmp/host-gateway --listen tcp:127.0.0.1:7100 --guest dev >/dev/null 2>&1 &"
adb forward tcp:7100 tcp:7100
```

### 4. 发现并调用能力

```sh
(cd guest && cargo build -p runtime-cli)
export RUNTIME_ENDPOINT=tcp:127.0.0.1:7100
alias runtime-cli="'$PWD/guest/target/debug/runtime-cli'"

runtime-cli discover
runtime-cli call fixture.alpha echo 1.0 '{"hello":"world"}'
```

第二条命令返回类似下面的结果，`status` 为 `ok` 就说明整条链路已经通了：

```json
{"requestId":"9d55…","status":"ok","result":{"encoding":"application/json","data":{"callerId":"guest:dev","input":{"hello":"world"}}}}
```

用完后停止转接：

```sh
adb shell pkill host-gateway
adb forward --remove tcp:7100
```

## 开发一个 Service

在 Runtime 仓库根目录执行 `./gradlew sdkZip notesZip`，把 `build/distributions/` 下的两个压缩包放在同一个空目录再解压。解压出的示例无需 Runtime 源码，要求 Android 14（API 34）及以上，`compileSdk` 至少为 35。

```sh
unzip notes-example.zip
unzip agent-runtime-sdk-1.0.0-alpha.2.zip 'maven/*' -d notes
```

已发布的 SDK 0.8.0 是测试版，不能用于 1.0 的 Runtime。

[示例记事本](examples/notes/README.md) 已配置本地 Maven 仓库，同一个 APK 有记事界面，提供记事能力，也通过 Runtime 调用它。接入自己的工程时，把最后一行的 `notes` 换成工程根目录，按[添加依赖](docs/guides/develop-service.md#添加依赖)在 `settings.gradle.kts` 中将 `com.kylinos.ai.capability` 组限定到 `maven/`，再引入 `service-sdk` 或 `client-sdk`。

完整步骤见 **[Service 开发指南](docs/guides/develop-service.md)**，开头有目录。常用章节：

| 章节 | 要点 |
|---|---|
| [设计能力](docs/guides/develop-service.md#二设计能力) | 每项能力会变成一个 MCP 工具，Agent 只靠说明、参数和返回格式使用它 |
| [编写代码](docs/guides/develop-service.md#三编写代码) | 继承 `CapabilityService`，在 Manifest 声明组件，随 APK 附上描述符 `service.json` |
| [调用能力](docs/guides/develop-service.md#五调用能力) | 其他 Android 应用与 Agent 共用同一套能力，经 Runtime 调用，不用另写接口 |

**版本兼容只看 SDK。** 用 SDK 1.x 构建的应用，可以在 1.0 起的所有 Runtime 上使用，Runtime 更新后不用重新构建。SDK 比设备上的 Runtime 新时，原有功能照常使用，用到新功能的能力会停用，「Runtime 管理」里显示“更新 Runtime 后可用”。0.7.0 和 0.8.0 是测试版，用它们构建的应用会显示“应用需要更新”，要换成 1.0 的 SDK 重新构建。这项保证从 1.0 正式版开始，`1.0.0-alpha.2` 这样的预发布版本接口还可能变化，换版本时请重新构建应用。完整规则见[版本规则](docs/design/runtime-service.md#44-版本规则)。

设计评审用[设计约束 C1 至 C17](docs/design/runtime-service.md#45-service-设计约束)。有些问题只在排队、断开、写盘失败或进程被杀时才出现，上线前请对照 [Service 开发自查表](docs/reference/service-checklist.md)逐条检查。

## 调用能力

### Android 应用

按[添加依赖](docs/guides/develop-service.md#添加依赖)引入 `com.kylinos.ai.capability:client-sdk:1.0.0-alpha.2`。同一个应用可以同时使用两个 SDK。

与 Runtime 同签名的应用和系统特权应用可以直接连接。**其他应用首次连接时会自动提交申请**，用户在「Runtime 管理」里核对应用、勾选服务并允许后，SDK 自动连接。等待、拒绝和撤销的处理见[应用怎么获得授权](docs/guides/develop-service.md#应用怎么获得授权)。

```kotlin
val client = RuntimeClient(context, "my-app")
// 可以马上调用，还没连上时会在 timeout 内自动等待
val pending = client.call(
    serviceId = "com.example.notes",
    capabilityId = "search",
    version = "1.0",
    payload = buildJsonObject { put("query", "牛奶") },
    context = CallContext(sessionId = "agent-1"),
    timeout = Duration.ofSeconds(5),
)
pending.result.thenAccept { response ->
    when (response.status) {
        CallStatus.OK -> Log.i("App", "结果：${response.result}")
        CallStatus.ACCEPTED -> Log.i("App", "长任务已受理：${response.jobRef}")
        CallStatus.ERROR -> Log.w("App", "失败：${response.error}")
        CallStatus.UNKNOWN -> Log.w("App", "不确定是否已执行：${response.error}")
    }
}
```

- **连接**：断开后会自动重连，期间的新请求在时限内等待，已经发出的不会重发。用户还没有允许或已经拒绝时，请求立即失败，返回 `ACCESS_PENDING` 或 `PERMISSION_DENIED`。用完调用 `client.close()`。
- **超时**：默认 10 秒，最长 10 分钟。更久的工作应由 Service 做成 `job`。
- **取消**：`client.cancel(pending.requestId, callContext)`，`CallContext` 要与原调用相同。是否真的停下，以原调用的最终结果为准。
- **订阅**：用 `client.listen(response.subscriptionRef!!, listener)` 接收事件。Runtime 重启后需要重新订阅。

### 虚拟机

先启动 Bridge，虚拟机内的程序都通过它访问宿主：

```sh
guest-bridge --connect vsock:2:7100     # 虚拟机主动连接宿主
guest-bridge --accept vsock:any:7100    # 等待宿主连接，AVF 使用这种方式
```

### 其他应用里的 Agent

Agent 运行在别的应用里（包括应用内的 proot 环境和 Termux）时，用 `runtime-mcp --pair` 接入。不限制包名和签名，新增 Agent 不需要更新 Runtime。目前只有调试版 Runtime 开放这个入口。

设备的 SELinux 策略必须允许应用之间连接本地套接字。用 `adb shell getenforce` 查看：`Permissive` 可以直接使用；`Enforcing` 默认会拒绝，需要设备提供方在系统策略里放行。

1. 构建 `runtime-mcp`，放进 Agent 能执行的目录：

   ```sh
   (cd guest && cargo build --release --target aarch64-unknown-linux-musl)
   # 产物：guest/target/aarch64-unknown-linux-musl/release/runtime-mcp
   ```

2. 在 Agent 的 MCP 配置里添加：

   ```json
   {
     "mcpServers": {
       "shared-services": {
         "command": "/path/to/runtime-mcp",
         "args": ["--pair", "--name", "My Agent"]
       }
     }
   }
   ```

3. 启动 Agent，让它连接共享服务。若已在[接入管理](#接入管理)中添加受信应用，直接连接。普通配对会显示一个 6 位配对码。
4. 需要配对时，打开「Runtime 管理」，点「处理申请」。核对两边的配对码一致，勾选可以使用的服务，再点「允许」。

Agent 随后自动连接，不需要重启。之后可以随时在「智能体接入」里修改服务或撤销。撤销后条目会标为「已撤销」。点「恢复接入」可恢复上次仍有效的勾选，无需核对配对码。期间已移除记录或更换提供方的服务须重新勾选。

`runtime-mcp` 收到撤销答复后，每 5 秒静默检查一次。Runtime 和接入程序正常运行时，恢复后最多等一个检查周期就会开始连接，另计本机握手时间。检查不提交申请，也不保持等待连接。如果旧连接还有已经派发的调用，先等它们结束或超时。应用被系统暂停、Runtime 不可用或连接名额已满时，连上所需的时间会更长。

首次申请被拒绝时没有可恢复的授权。如果接入程序已有口令文件，但 Runtime 没有相应记录，也不会自动申请。这两种情况都要用 `runtime_access` 带 `{"retry": true}` 重新申请并核对配对码。

| 选项 | 作用 |
|---|---|
| `--pair` | 以应用内 Agent 身份接入本机 Runtime，受信应用也用此参数，默认连接 `unix-abstract:com.kylinos.ai.capability.guest`。口令会发到这个地址，因此这时不读取环境变量 `RUNTIME_ENDPOINT`，只能用 `--endpoint` 改 |
| `--name NAME` | 显示给用户的名称，省略时用 MCP 客户端自报的名称 |
| `--credential PATH` | 口令文件，默认 `~/.agent-runtime/credential`。首次启动时自动生成，权限 0600，被改动后在下次使用时恢复 |

没有连上时，工具列表里只有 `runtime_access`，调用它会返回当前状态和配对码。申请 5 分钟内没有处理就失效，再次调用这个工具会重新申请。用户拒绝或撤销后不会自动重新申请，只有用户明确要求时才用 `{"retry": true}` 再次申请。Runtime 重启或更新后，已允许的 Agent 会自动重连。已经连上但暂时读不到服务列表时，也会自动重试，读到后工具列表随之更新。

**安全边界**

- 普通配对授权绑定口令和提交申请的应用 UID，不看名称。若配对时还核实了包名和证书，重连时须匹配该身份。身份变化后可主动重新申请。口令被复制到另一个应用后不能使用。Runtime 只保存口令的摘要。
- 同一个应用里的所有程序都能读到口令文件，也就拥有同样的授权。授权的对象实际上是整个应用环境，不是单个 Agent。
- Agent 只能看到和调用勾选的服务，没有诊断权限。撤销或取消勾选后，新请求立即被拒绝，订阅停止，还没有发出的事件不再发送，正在执行的调用可以完成。以后重新允许，也要重新订阅，停用期间收到的请求不会补做。`runtime-mcp` 收到业务调用时若连接已断开，会返回未执行，恢复连接后需重新调用。
- 一项服务内部的数据是否按调用方隔离，由服务决定。例如记忆服务按项目和范围区分数据，不按 Agent 区分，允许使用记忆就能读到共用的记忆。
- 每次恢复接入或重新配对都会得到新的 `callerId`。按 `callerId` 识别调用方的服务会把它当成新的调用方。
- Runtime 没有运行时，其他应用可以抢先占用这个套接字名，冒充 Runtime 骗取请求内容。Agent 目前无法验证对方身份，因此正式版不开放这个入口。要在正式版开放，须先补上反向验证。

### 命令行

`runtime-cli` 每行输出一个 JSON，便于脚本处理。

| 命令 | 作用 |
|---|---|
| `runtime-cli discover [--service ID] [--full]` | 列出能力，`--full` 包含参数格式 |
| `runtime-cli call SERVICE CAPABILITY VERSION [JSON]` | 调用能力 |
| `runtime-cli health SERVICE` | 查看 Service 状态 |
| `runtime-cli cancel-job SERVICE JOB` | 取消长任务 |
| `runtime-cli watch` | 持续显示能力列表的变化 |
| `runtime-cli info` | 显示 Runtime 的版本和连接信息 |

`call` 的常用选项：`--session` 指定 Agent，`--key` 指定幂等键，`--timeout` 指定毫秒数，`--events N` 在订阅后接收 N 条事件。

| 退出码 | 含义 |
|---|---|
| 0 | 成功或已受理 |
| 1 | 失败 |
| 2 | 参数错误或无法连接 |
| 3 | 结果未知，不确定是否已执行 |

连接地址依次取 `--endpoint`、环境变量 `RUNTIME_ENDPOINT`、`unix:/run/agent-runtime/bridge.sock`。支持 `unix:路径`、`unix-abstract:名称`、`tcp:主机:端口` 和 `vsock:CID:端口`。`runtime-mcp --pair` 例外，它不读取这个环境变量。

### MCP

`runtime-mcp` 把所有能力变成 MCP 工具，供支持 MCP 的 Agent 使用。安装新的 Service 后，工具列表会自动更新。

```json
{
  "mcpServers": {
    "agent-runtime": {
      "command": "/path/to/runtime-mcp",
      "args": ["--session", "agent-1"],
      "env": { "RUNTIME_ENDPOINT": "tcp:127.0.0.1:7100" }
    }
  }
}
```

工具名由 `serviceId` 和 `capabilityId` 组成，例如 `com_example_notes__search`。工具说明包含 Service 和能力的说明、返回格式及补充说明，见 [Agent 实际看到什么](docs/reference/service-api.md#agent-实际看到什么)。每个 Agent 的 `--session` 必须不同。

每次工具调用默认最多等 50 秒，用 `--timeout` 指定其他毫秒数。许多 MCP 客户端等 60 秒就会放弃，所以这个值要比客户端的超时短几秒，否则 Agent 只看到客户端超时，收不到 `unknown` 和幂等键。

对声明为 `safe` 的能力，调用方应在首次调用前保存幂等键，通过 `tools/call` 的 `params._meta["com.kylinos.ai.capability/idempotencyKey"]` 传入。遇到结果不明时，保留原会话、项目、参数和幂等键重试。省略时适配器会生成键并在结果的 `_meta` 中返回，丢失整个响应后调用方就无法取回这个键。

需要用其他语言接入时，按[协议文档](contract/wire/README.md)实现即可。

## 返回结果与重试

| `status` | 含义 | 调用方该怎么做 |
|---|---|---|
| `ok` | 已完成 | 使用 `result` |
| `accepted` | 长任务已受理 | 用 `jobRef` 里的查询能力获取结果 |
| `error` | 失败 | 看 `error.execution` 判断是否产生了影响 |
| `unknown` | 没收到结果，**可能已经执行** | 按下面的重试规则处理，不要直接当作失败重做 |

`error.execution` 的取值为 `not_started`（没有执行）、`partial`（执行了一部分）和 `executed`（已执行）。没有这个字段表示影响不明。

SDK、Bridge 和 Runtime 都不会自动重试。遇到 `unknown` 时按能力的 `retryPolicy` 处理：

| `retryPolicy` | 处理 |
|---|---|
| `read_only` | 可以直接再调用一次 |
| `safe` | 用相同的幂等键和相同参数再调用，不会重复执行。这类能力每次调用都必须带幂等键 |
| `unsafe` | 先查询当前状态，再决定是否重做 |

常见错误码：

| 错误码 | 原因 |
|---|---|
| `INVALID_REQUEST` | 参数不符合格式，或缺少 `sessionId`、幂等键 |
| `CAPABILITY_UNAVAILABLE` | 没有这个能力，或 Service 未安装、已禁用 |
| `UNSUPPORTED_CAPABILITY_VERSION` | 没有兼容的版本 |
| `RUNTIME_OUTDATED` | 设备上的 Runtime 太旧，不支持这个 SDK 或用到的新功能，需要更新 Runtime |
| `SERVICE_UNAVAILABLE` | Service 启动失败或没有响应 |
| `SERVICE_BUSY` | Service 正忙，本次没有执行 |
| `RESOURCE_BUSY` | 界面正被其他操作占用 |
| `RESOURCE_UNCONFIRMED` | 正在确认界面是否已空闲，稍后再试 |
| `RESOURCE_EXHAUSTED` | 同时进行的请求太多 |
| `DEADLINE_EXCEEDED` | 超时。`status` 为 `unknown` 时可能已经执行 |
| `SERVICE_DISCONNECTED`、`CONNECTION_LOST` | 执行期间 Service 退出，或与 Runtime 的连接断开。没有等到连接时也返回 `CONNECTION_LOST`，执行影响为 `not_started` |
| `ACCESS_PENDING` | 用户还没有决定是否允许这个应用，本次没有执行 |
| `PERMISSION_DENIED` | 用户没有允许，或撤销了授权 |

Service 也可以返回自己的错误码，平台会原样转发。

## 界面占用

会弹出界面或自动点击的能力必须声明 `"exclusiveResource": "system.ui"`。**同一时间只有一个 Service 能占用界面**，其他界面操作会立即收到 `RESOURCE_BUSY`。平台不排队，由调用方决定是否稍后再试。

- **调用方**：虚拟机内的调用必须带 `sessionId`。
- **Service**：每一步界面操作都放在 `call.lease!!.use { }` 里。占用失效后，这里会抛出 `HoldReleasedException`，旧任务就不会再碰界面。
- **释放**：`complete` 和 `fail` 默认同时释放占用。

需要连续操作多步时，可以保留占用，直到会话关闭：

```kotlin
// 会话：保留 system.ui，直到会话关闭
private fun openPage(call: CapabilityCall) {
    val lease = call.lease!!
    val session = SessionRef().also {
        it.id = lease.holdId
        it.closeCapability = "page.close"
    }
    call.complete(session = session, hold = HoldState.RESERVED)
}

private fun closePage(call: CapabilityCall, id: String) {
    holds.find(id)?.takeIf { it.callerId == call.callerId }?.let {
        it.release()
        finishSession(id)   // 会话不再算作未做完的工作
    }
    call.complete()
}
```

用户的操作优先。自动点击的 Service 应在每一步之前确认页面符合预期，发现用户介入就停止，并返回 `USER_INTERRUPTED`。

占用界面的 Service 断开后，平台这样处理：

| 情况 | 占用 |
|---|---|
| 已卸载，进程已退出 | 立即解除 |
| 进程已退出，30 秒内没有恢复 | 解除 |
| 进程仍在运行但没有响应 | 保留，其他界面操作收到 `RESOURCE_UNCONFIRMED` |

## 用 Freehands 操作界面

[Freehands](https://github.com/RuisongZhou/Freehands) 是一个独立的 Android 应用，它的 Runtime 版提供 `phone` 服务。获得授权的智能体可以用它读取前台应用的控件，并点击、输入、滚动和打开应用。

1. **接入**：用 1.0 的 SDK 从源码构建 Freehands 的 Runtime 版，用与 Runtime 相同的签名安装，开启它的无障碍服务，再到「智能体接入」给智能体勾选 Freehands。
2. **使用**：通过 MCP 依次调用 `phone__open`、`phone__read`、`phone__act`、`phone__close`。每次操作一步，操作后重新读屏。会话最长 90 秒。
3. **停止**：连按三次音量下键，或点通知里的停止按钮，立即收回界面。

安装步骤、参数、示例和安全说明见 [Freehands 接入与使用](docs/guides/freehands.md)。

## 部署

### 安装方式

Runtime 按系统应用设计，预装到系统镜像后 `android:persistent` 才会生效。普通安装也能使用。收到开机广播 `BOOT_COMPLETED` 或自身覆盖更新广播 `MY_PACKAGE_REPLACED` 时，Runtime 会请求启动前台服务。首次安装不触发更新广播。强停、后台启动限制和厂商广播策略都可能阻止恢复。

可用 `adb shell dumpsys activity services com.kylinos.ai.capability` 核实 `isForeground=true`，结合 `adb shell dumpsys activity broadcasts` 和 logcat 检查是否投递。「Runtime 管理」不会代为启动 Runtime。

正式构建的 APK 没有签名，需要用你自己的证书签名：

```sh
./gradlew :runtime-service:assembleRelease
```

### 权限与签名

| 角色 | 要求 |
|---|---|
| Service | 组件须声明 `com.kylinos.ai.capability.permission.BIND_CAPABILITY_SERVICE`。除自动启用的应用外，由用户在「Runtime 管理」中按包名和签名证书允许 |
| 调用能力的 Android 应用（同签名或系统特权） | 权限 `com.kylinos.ai.capability.permission.ACCESS_RUNTIME`，可使用全部已启用的服务 |
| 调用能力的其他 Android 应用 | 不需要权限和签名，由用户在「Runtime 管理」里[逐个允许](#接入管理)，只能使用勾选的服务。部署时可把 [`config.xml`](runtime-service/src/main/res/values/config.xml) 的 `app_access` 设为 `false` 关闭 |
| 「Runtime 管理」 | 权限 `com.kylinos.ai.capability.permission.DIAGNOSTICS`，需要同签名或系统特权授权；接入管理另需 `com.kylinos.ai.capability.permission.MANAGE_AGENTS`，只授予同签名应用 |
| 管理虚拟机的系统组件 | 权限 `com.kylinos.ai.capability.permission.MANAGE_GUESTS`，需要签名相同或为系统特权应用 |
| 其他应用里的 Agent | 不需要权限和签名，由用户在「Runtime 管理」里[逐个允许](#其他应用里的-agent) |

与 Runtime 同签名、签名在固定信任列表中或获得调试版动态信任的 Service 自动启用。自动启用仍受用户停用决定和 `serviceId` 归属限制，也不会自动给智能体勾选服务。正式版的固定列表默认为空。若部署时需要固定信任其他发布者，把签名证书的 SHA-256 写入 [`config.xml`](runtime-service/src/main/res/values/config.xml) 的静态列表，然后重新构建 Runtime。

```xml
<string-array name="trusted_service_signers">
    <item>证书的 SHA-256</item>
</string-array>
```

```sh
apksigner verify --print-certs my-service.apk    # 取 certificate SHA-256 digest，不要用公钥摘要
```

调试版还会读取 `Settings.Global` 中的 `capability_runtime_trusted_signers`。正式版默认关闭 `dynamic_service_signers`，不读取也不监听这一项。只有具备 `WRITE_SECURE_SETTINGS` 权限的 shell 或系统组件才能修改。信任按证书生效，同一证书签名的所有 Service 都会通过签名检查。

先查看已有设置。每次 `put` 都会替换整个动态列表，多个摘要用英文逗号分隔。下面用 `CERT_A` 和 `CERT_B` 表示已核实的证书摘要，每个摘要为 64 位十六进制数，也可用冒号分隔各字节。格式错误的项会被忽略并记入日志。

```sh
adb shell settings get global capability_runtime_trusted_signers
adb shell settings put global capability_runtime_trusted_signers "$CERT_A,$CERT_B"
adb shell settings put global capability_runtime_trusted_signers "$CERT_A"  # 仅撤销 B
adb shell settings delete global capability_runtime_trusted_signers         # 撤销全部动态信任
```

设置变化后 Runtime 自动重扫，无需重装或重启。撤销动态信任只影响依靠这项配置启用的 Service。失去准入资格的 Service 会从目录移除并解绑，新调用被拒绝。已发出且尚未收到答复的调用返回 `SERVICE_DISCONNECTED`，执行结果未知。解绑不会终止对方进程。若它仍可能占用 `system.ui`，Runtime 保留未确认的占用，拒绝冲突请求，直到重新启用后核对占用，或确认进程结束后按原有规则释放。

### 接入虚拟机

管理虚拟机的系统组件负责建立 vsock 连接，再通过 [`IGuestChannels.attach(guestId, channel)`](contract/src/main/aidl/com/kylinos/ai/capability/api/IGuestChannels.aidl) 交给 Runtime。虚拟机运行期间要保持绑定。Runtime 不创建虚拟机，也不自己打开 vsock。

在禁止启动子进程的 Microdroid 载荷中，可把 `runtime-mcp` 作为 Rust 库链接进载荷。每个会话用一个独立线程运行 `runtime_mcp::serve(input, output, endpoint, context, timeout)`，传入两条单向管道的读端和写端、Bridge 地址、含会话和项目 ID 的 `Context` 及调用超时。请求和响应均为每行一条 JSON-RPC 消息，与命令行的标准输入输出共用实现。关闭输入结束会话，已派发的请求仍可完成。

没有可写目录时，Linux 和 Android 客体中的 Bridge 可用 `unix-abstract:agent-runtime` 监听本机客户端。抽象套接字没有文件权限保护，仅用于同一信任域内的进程。Bridge 与宿主之间仍走 vsock。

`host-gateway` 只用于开发。它依赖的本地套接字在正式版中是关闭的，由 `guest_gateway_socket` 控制。同一个套接字也供其他应用里的 Agent 接入：root 和系统进程可以作为虚拟机网关，普通应用凭配对授权或受信记录接入。

### 主要限制

| 项目 | 上限 |
|---|---|
| 单条请求或响应 | 256 KB，其中业务数据 240 KB |
| 单个事件 | 32 KB |
| 每个连接同时进行的调用 | 32 |
| 每个 Service 同时进行的调用 | 32 |
| 单次调用时长 | 10 分钟 |

更大的数据请传引用，不要放进请求里。完整配置见 [`RuntimeConfig`](runtime-service/src/main/kotlin/com/kylinos/ai/capability/RuntimeConfig.kt) 和 [`ContractLimits`](contract/src/main/kotlin/com/kylinos/ai/capability/contract/ContractNames.kt)。

## Runtime 管理

「Runtime 管理」是独立的 Android 应用，用来查看 Runtime 状态、允许应用提供服务，以及选择哪些智能体和应用可以使用这些服务。

先装 Runtime，再安装它的 APK。两者可分别构建、签名和升级。调试版示例：

```sh
./gradlew :runtime-service:assembleDebug :runtime-console:assembleDebug
adb install -r runtime-service/build/outputs/apk/debug/runtime-service-debug.apk
adb install -r runtime-console/build/outputs/apk/debug/runtime-console-debug.apk
adb shell am start -n com.kylinos.ai.capability.console/.ConsoleActivity
```

只更新界面时，单独构建并覆盖安装 `runtime-console` 即可。用 `-PconsoleVersionCode=9` 指定更高版本码，Runtime 的版本码可独立用 `-PruntimeVersionCode=19` 设置。更新界面会关闭旧窗口，重新打开即可查看进行中的调用。更新 Runtime 本身会结束旧进程，应先等调用完成。正式版用 `:runtime-console:assembleRelease` 构建并按上表签名授权。

应用分为五页：

| 页面 | 内容 |
|---|---|
| 概览 | Runtime 的运行状态、版本和运行时长，Service、调用和日志的概况，`system.ui` 占用，「复制诊断信息」 |
| 接入 | 允许哪些智能体和应用使用服务，允许哪些应用提供服务 |
| Service | 已发现的 Service、能力版本、运行情况和接入失败原因 |
| 连接 | 进行中的调用、各调用方的连接和虚拟机通道，随时更新 |
| 日志 | 调用结果、连接变化、占用变化、接入管理操作和错误，随时更新 |

有申请等待处理时，「概览」和「接入」都会显示，导航里标出数量。窗口较窄时，导航移到内容上方。

窗口可见时，「连接」和「日志」每 0.4 秒读取一次，其他页面每秒一次。运行时长从当前核心实例创建算起，前台服务状态单独显示。健康状态取自当前绑定上最近一次业务客户端的健康查询，断开后清空。查看页面不会唤醒 Service，也不会向它查询。虚拟机连接按 Guest 通道统计，无法据此判断虚拟机是否开机。

**Service 的运行情况**在「Service」页查看，包括最近使用时间、未做完的工作、断开后进程是否仍在，以及使用中退出的次数。两种情况会突出显示：

- 工作持续 30 分钟以上没有结束，可能是 Service 做完后漏了报告。
- 进程 1 小时内在使用中退出 3 次以上，应用可能在反复崩溃。

Runtime 只提示，不会停止或重启 Service。未做完的工作是 Runtime 准备断开空闲连接时向 Service 问到的，所以最后一次使用约 5 分钟后才会出现。

**谁在调用**在「连接」和「日志」里查看。「连接」只列此刻的情况，很快做完的调用通常看不到。每次调用得到答复后，「日志」会记下调用方、目标能力、结果和耗时。Service 用客户端 SDK 调用其他 Service 时也会出现在这两页，并标出它所在的应用提供哪些 Service，如 `com.example.briefing（提供 com.example.briefing）`。Runtime 只能确认是哪个应用在调用，分不清是应用里的 Service 还是界面。

**日志**默认停在最新一条，往回翻时停止跟随，点「回到最新」恢复。可以按级别筛选，也可以输入应用、Service、能力或错误码过滤，多个词用空格隔开，要全部符合。使用时注意：

- 「暂停」只停住画面，日志继续接收，点「继续」后补上。
- 「清除」只清空这个窗口，不影响 Runtime 里的记录。
- 「复制」复制当前筛选出的日志，内容很多时只取最新的部分。日志含包名、调用方和虚拟机标识，转发前请核对。
- 日志只保存在内存中。Runtime 保留本次运行的最近 1000 条，窗口最多保留 2000 条。Runtime 重启前的日志只留在当时打开的窗口里，关闭窗口后就没有了。
- Runtime 被强行停止时，最后一瞬间的日志可能没有读到，需要用 `adb logcat` 查看。

「复制诊断信息」把当前快照放入系统剪贴板。快照含包名、调用方和虚拟机标识，转发前请核对。其中的 `events` 是最近 64 条错误、超时、断连、占用变化和接入管理操作。日志和快照都不含配对码、口令和口令摘要。

### 管理提供服务的应用

“待允许”的应用只在管理页展示声明的服务。Runtime 不启动、不绑定这些服务，智能体看不到也不能调用它们。**名称和说明由开发者填写。** 请核对包名、签名证书的 SHA-256 指纹及能力列表，确认愿意把数据交给这个应用。

**服务能看到智能体发给它的内容。** 点「允许」后，这个包名和签名证书对应的应用可以提供包内所有服务。若确认前应用被替换或卸载，当前决定会失效，请刷新后重新核对。

可以同时勾选智能体，默认全不选。选中的智能体可以使用该应用当前全部可用的服务，以后可以在「智能体接入」逐项修改。已勾选的服务用同一证书更新后，新增的能力也能直接使用，无需再次确认。

| 操作或变化 | 结果 |
|---|---|
| 停用 | 立即拒绝新调用，停止订阅，未发出的请求和事件作废。已发出的调用可以完成，独占资源仍须确认释放 |
| 重新启用 | 恢复原来的勾选。需要重新订阅，停用期间的请求不会补做 |
| 卸载 | 保留允许或停用记录及勾选。用原包名、原证书装回后恢复原状态 |
| 移除记录 | 清除允许记录和所有智能体对该应用的勾选，释放它占用的 `serviceId`。符合自动启用条件的应用仍可自动启用，智能体需要重新勾选 |
| 更换签名证书（含密钥轮换） | 原勾选作废。重新允许同包名的新签名后可接替原服务，无需先移除旧记录 |

**“短标识仅限可信签名的应用”** 表示 `serviceId` 不带点，且应用未使用 Runtime 的签名或配置的可信证书。第三方请用域名倒写，如 `com.example.notes`。允许应用不能解除该限制。撤销签名信任会释放该证书的短标识，不会转移智能体授权。

**“标识已被占用”** 表示已有服务先启用了同一 `serviceId`。原服务不受影响，停用或卸载也不会让出这个标识。换包名后即使用同一证书，也不能继承原来的勾选。若确实要换用另一个包，先移除原应用的记录，再为新服务重新勾选智能体。只改显示名称不影响勾选。

应用已允许但智能体勾选保存失败时，可在「智能体接入」补选。停用提示保存失败时，请重试并确认保存成功。Runtime 最多记录 128 个包、512 个 `serviceId`。达到上限时，先移除不再使用的记录。允许记录损坏或版本无法识别时，Runtime 暂停自动启用，请逐个核对应用后重新允许。

### 接入管理

**应用申请使用服务**

与 Runtime 不同签名的应用首次用 `client-sdk` 连接时，「概览」和「接入」页会出现它的申请，5 分钟内有效。点「处理申请」，核对应用名、包名和签名证书指纹，勾选可以使用的服务，再点「允许」或「拒绝」。应用名由开发者填写，包名和证书由系统核实，因此没有配对码。

允许后，它与手动添加的受信应用是同一种记录，下面关于受信应用的规则都适用。**这个应用里运行的任何程序都能使用所选服务**。拒绝、撤销或移出名单后，应用不会自动再次申请。名单里已有同包名、不同证书的应用时，要先移出旧记录才能处理。

**添加受信应用**（仅调试版，用于应用申请之前或应用里的 Agent）

1. 在「智能体接入」点「添加受信应用」，按名称或包名搜索当前用户已安装、有桌面入口的应用。共享 UID 或多签名应用不在候选中。
2. 核对应用名、包名和签名证书 SHA-256 指纹。请通过可信渠道核对指纹。使用公开测试密钥签名的包可以被冒充，界面会提示风险。
3. 勾选允许使用的服务（默认全不选），点「设为受信」。**这个应用里运行的任何程序都能免配对使用所选服务**，没有诊断权限。首次连接不产生申请，正在等待的 Agent 下次查询时也会自动连接。

同一应用的各个程序和口令共用一条记录、一个新的 `callerId` 和 4 个连接名额。已有配对授权、待处理申请和可归属的撤销记录合为一条，只保留本次选择的服务。若合并了撤销记录，整条记录保持「已撤销」，需点「恢复接入」并核对应用和服务后确认。配对时未能核实应用身份的记录，按本次核实的 UID 归并。

「修改服务」和「撤销接入」影响整个应用。撤销后换口令、重启或重新申请都不会自动恢复。「移出名单」会断开连接并删除该项授权和受信记录，原配对不会恢复。如需普通配对，已有口令的程序应主动重新申请。受信应用最多 32 个，包括已撤销的应用，普通配对历史不会挤掉这些记录。

Runtime 按当前 Android 用户、包名和当前签名证书识别应用。同证书更新或重装可沿用记录，UID 改变也保留撤销状态。换证书后不继承受信，即使签名有轮换历史。要改信新证书，须先移出旧项，再核对新证书添加。提供服务的签名策略与这份名单无关。

**普通配对**

有 Agent 申请接入时，「概览」和「接入」页会出现提醒。处理申请时会显示自报名称、配对码和系统识别的来源应用，默认不勾选任何服务。名称和来源应用仅供参考，应以配对码为准。申请过期后，已打开的对话框不能再确认，也不会改为批准另一个申请。提交决定后，对话框锁定到 Runtime 答复为止。

「智能体接入」列出已允许的 Agent、可用服务和连接状态，也保留最近 64 条尚未恢复的撤销记录。超过上限时，最早的记录不再提供恢复按钮。已允许的 Agent 最多 64 个，满额时要先撤销其他授权才能恢复。重名的 Agent 会附上标识的末 4 位，仍然相同时显示更多位。撤销总是立即生效。如果当时没能写入存储，Runtime 会自动重试，页面在保存成功前一直提示，这段时间不要重启设备。

**授权记录**

界面通过 [IAgentAccess](contract/src/main/aidl/com/kylinos/ai/capability/api/IAgentAccess.aidl) 读取 v3 快照和提交决定，绑定的组件是 `com.kylinos.ai.capability/.android.AgentAccessService`。它与诊断接口分开，每次调用都检查 `MANAGE_AGENTS`，不能从套接字调用。智能体授权和撤销记录保存在 Runtime 的私有目录，重启和更新后仍然有效。恢复只在保存成功后生效。Runtime 只读取 v4 格式的 `agents.json`。文件损坏或版本不符时，Runtime 不授予访问权限，也不覆盖原文件。快照里的 `unsaved` 表示有撤销还没有写入存储。详见[管理接口和存储规则](docs/design/runtime-service.md#192-管理接口)。

### 诊断接口

界面显式绑定 `com.kylinos.ai.capability/.android.RuntimeDiagnosticsService`，**不使用 `BIND_AUTO_CREATE`**。Runtime 初始化核心后自行在进程内绑定这个组件。组件和每次 Binder 调用均检查诊断权限。读取不发起业务连接、不刷新目录、不探测健康，也不会启动未运行的 Runtime。未安装、未运行、断连、无权限和版本不兼容分别提示，窗口可见时自动重试。

独立的 [IRuntimeDiagnostics](contract/src/main/aidl/com/kylinos/ai/capability/api/IRuntimeDiagnostics.aidl) 提供 `getSnapshot(1)`，返回 JSON 字符串，不支持的版本返回 `null`。版本 1 要求 `schemaVersion` 和 `instanceId`，允许增加可选字段，读取端忽略未知字段。破坏性变更需新增版本并保留原版本实现。缺少诊断组件时，管理页提示不兼容，不回退到业务接口。

快照中的 `services`、`issues`、`calls`、`connections`、`systemUi`、`guests` 和 `events` 分别从内存读取。各项监控数据的来源和限制见[运行观测](docs/design/runtime-service.md#18-运行观测)。各部分可能相差一个状态变化。数组超出 Binder 预算时按整条省略，用同名加 `Omitted` 的字段给出省略数。接口不包含请求和结果正文、会话内容、幂等键或异常堆栈。此接口只用于 Android Binder，不改变 Guest 线协议。

`getLog(after)` 返回序号大于 `after` 的日志，从 `0` 开始读。返回的 JSON 含 `instanceId`、`more` 和 `entries`，每条日志有 `sequence`、`time`、`kind` 和 `fields`。`more` 为 `true` 时，用最后一条的 `sequence` 接着读。`instanceId` 变了表示 Runtime 已重启，序号重新计算，要从 `0` 读起。序号不连续表示中间的日志已被覆盖。日志遵守与快照相同的权限和内容限制。没有这个方法的旧 Runtime 返回 `null`。

## 排查问题

先看 Runtime 的诊断信息，其中列出了已发现的 Service、被拒绝的 Service 及原因，以及最近的事件：

```sh
adb shell dumpsys activity service com.kylinos.ai.capability/.android.RuntimeService
```

| 现象 | 检查 |
|---|---|
| Service 没有出现在 `discover` 里 | 先在「Runtime 管理」检查应用是否待允许、已停用或提示“标识已被占用”，再核对智能体勾选。诊断信息中的 `isolated` 还会列出描述符错误、Runtime 或应用的 SDK 太旧、缺少 `BIND_CAPABILITY_SERVICE` 权限等原因 |
| 刚装好就调用，返回 `CAPABILITY_UNAVAILABLE` | 能力列表还没更新。等收到目录变更通知，或执行 `runtime-cli discover --refresh` 后再试 |
| 应用一直没有连上 | 在「Runtime 管理」里检查有没有它的申请。看 `onAccessPending` 和 `onRefused` 收到了哪个，按[授权状态](docs/reference/service-api.md#应用的授权状态)处理。使用共享 UID 或多个签名证书的应用无法接入 |
| `runtime-cli` 退出码为 2 | 检查 `host-gateway` 或 `guest-bridge` 是否在运行，以及 `RUNTIME_ENDPOINT` 是否正确 |
| Agent 一直连不上 Runtime | 确认 Runtime 正在运行，而且是开放了 `guest_gateway_socket` 的调试版 |
| Agent 提示系统策略禁止连接 | SELinux 拒绝了应用之间的连接，`adb shell dmesg` 里有 `denied { connectto }`。需要在系统策略里放行 |
| Agent 提示口令不被接受 | 口令文件是从另一个应用复制来的。删除后重新申请 |
| Agent 已被允许，工具列表却没有更新 | 有些 Agent 只在新对话里读取工具列表，新开一个对话再试 |
| 一直返回 `RESOURCE_UNCONFIRMED` | 诊断信息中会列出占用界面的 Service。它的进程仍在运行但没有响应时，结束该进程或重启设备 |

## 构建与测试

```sh
./gradlew assembleDebug testDebugUnitTest     # Android 部分
(cd guest && cargo test)                      # 虚拟机部分
```

构建产物可以放到其他磁盘：Gradle 加 `-PbuildRoot=<目录>`，Rust 设置 `CARGO_TARGET_DIR`。此时前文命令中的产物路径也要相应修改。

### 检查接口有没有被改坏

已发布的接口只能增加，不能删改。下面的命令把当前代码与各模块 `api/` 目录里的快照比较，CI 也会执行：

```sh
./gradlew checkApi :contract:checkAidl
```

| 检查 | 快照 | 有意改动后怎么更新 |
|---|---|---|
| SDK 的公开接口 | `<模块>/api/<模块>.api` | `./gradlew updateApi` |
| Binder 接口，只允许在末尾追加 | `contract/api/aidl/` | 发布新版本时执行 `./gradlew :contract:updateAidl` |
| 权限名、错误码等固定取值，由 `:contract` 的单元测试检查 | `contract/api/names.txt` | `UPDATE_NAMES=1 ./gradlew :contract:testDebugUnitTest` |

1.0 正式版发布后，更新快照时只应出现新增的行。`runtime-service/src/test/resources/stored/` 保存各版本写下的授权、准入和占用记录，用来检查新 Runtime 还能读取它们。记录格式变化时增加目录，不要改已有的文件。

### 验证 SDK 离线包

准备 JDK 17、Android SDK 35 和 build-tools 34。示例工程自带 Gradle 8.11.1 Wrapper：

```sh
./gradlew sdkZip notesZip
scripts/test-sdk.sh build/distributions/agent-runtime-sdk-1.0.0-alpha.2.zip
```

脚本把同目录的两个 ZIP 解压到临时目录，检查许可证和 POM，只从解压的仓库解析三个构件，编译示例 APK 并运行单测。Gradle、插件和第三方依赖已缓存时，可在脚本命令末尾加 `--offline`。

### 设备测试

> [!WARNING]
> 设备测试会清除 Runtime 和测试 Service 的数据，请使用专用模拟器。

```sh
python3 scripts/device_tests.py --reboot      # 功能测试，包含一次重启
python3 scripts/device_tests.py --measure     # 性能测量
python3 scripts/device_tests.py --filter DiagnosticsTest  # 被动观察、权限和真实调用快照
```

脚本使用 `PATH` 中的 `adb`，有多台设备时用 `ANDROID_SERIAL` 指定。

### 虚拟机端到端测试

需要支持 `adb root` 的设备。`vm` 方式在 Android 内用 QEMU 软件模拟一台 Linux 虚拟机，不使用 AVF。

```sh
scripts/guest_vm/prepare.sh                   # 只在首次使用 vm 方式前执行
python3 scripts/guest_tests.py                # unix、loopback、vm 三种传输方式
```

### AVF 测试

需要支持 AVF 的设备，其他设备会自动跳过。先用 NDK 构建载荷：

```sh
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$NDK/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android34-clang
rustup target add aarch64-linux-android
(cd guest && cargo build --release --target aarch64-linux-android -p avf-payload)
mkdir -p out/avf/arm64-v8a && cp guest/target/aarch64-linux-android/release/libavf_payload.so out/avf/arm64-v8a/
ORG_GRADLE_PROJECT_avfPayloadDir=$PWD/out/avf python3 scripts/device_tests.py --filter AvfTest
```

### 验证情况

原有模拟器验证见[验证报告](docs/reports/2026-12-22-emulator.md)。麒麟100 真机已验证只读快照、独立升级界面和 Runtime 恢复运行后的自动重连。1.0.0-alpha.2 的功能测试也在麒麟100 上跑过（2026-12-31）：57 项通过，AVF 和动态信任 2 项因缺少载荷或参数跳过。该固件的前台自启限制见[部署](#部署)。

## 项目结构

| 目录 | 内容 |
|---|---|
| `contract/` | 各方共用的接口、数据格式和协议 |
| `service-sdk/` | 开发 Service 用的 SDK |
| `client-sdk/` | Android 应用调用能力用的 SDK |
| `examples/notes/` | 可单独构建的记事本示例，使用离线 Maven 包 |
| `runtime-service/` | Runtime 本体 |
| `runtime-console/` | 独立的「Runtime 管理」应用，仅依赖共享契约 |
| `guest/crates/` | 虚拟机和其他应用里的 Agent 使用的 Rust 程序：`guest-bridge`、`runtime-cli`、`runtime-mcp`、`runtime-client`，以及开发用的 `host-gateway` |
| `testing/` | 测试 Service 和设备测试 |
| `scripts/` | 设备测试和虚拟机测试脚本 |
| `docs/` | 模块边界、Service 开发指南和接口参考、设计文档、验证报告和 Freehands 接入说明 |

`runtime-service` 只能依赖 `contract`，不能依赖任何 Service 或 SDK。`./gradlew :runtime-service:checkRuntimeDependencies` 会检查这一点。

更多资料：

- [模块边界](docs/design/modules.md)
- [设计文档](docs/design/runtime-service.md)
- [Service 开发指南](docs/guides/develop-service.md)
- [Service 接口参考](docs/reference/service-api.md)
- [Service 开发自查表](docs/reference/service-checklist.md)
- [Freehands 接入与使用](docs/guides/freehands.md)
- [协议文档](contract/wire/README.md)
- [验证报告](docs/reports/2026-12-22-emulator.md)

## 参与开发

从 `main` 新建分支，通过 PR 合并。提交前请运行：

```sh
./gradlew assembleDebug testDebugUnitTest checkApi :contract:checkAidl :runtime-service:checkRuntimeDependencies
(cd guest && cargo fmt --check && cargo clippy --workspace --all-targets -- -D warnings && cargo test)
```

- 修改接口或协议时，同步更新 `contract/wire/` 下的文档和样例，Kotlin 和 Rust 的测试都会读取这些样例。
- 修改测试 Service 的能力时，用 `UPDATE_DESCRIPTORS=1 ./gradlew :testing:fixture-service:testAlphaDebugUnitTest` 重新生成描述符。

## 许可证

Copyright 2026 RuisongZhou

本项目采用 [Apache-2.0](LICENSE) 许可证。Gradle Wrapper 的来源和许可证见[第三方声明](THIRD_PARTY_NOTICES)。
