# AgentRuntimeService

[![CI](https://github.com/RuisongZhou/agent-runtime-service/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/RuisongZhou/agent-runtime-service/actions/workflows/ci.yml)

AgentRuntimeService 是 Android 上的能力调用平台，为麒麟100 开发。它让 AI Agent 用同一套接口发现和调用手机上的各种能力，例如搜索记忆、操作界面、拍照。

- **能力提供方**写一个 Android Service，附上一份 JSON 说明。安装后 Runtime 就能发现它。其他开发者可以用自己的证书签名，用户在「Runtime 管理」里允许后即可启用，无需修改或重装平台。
- **能力调用方**可以是 Android 应用、虚拟机里的 Agent，也可以是其他应用里经用户允许的 Agent。平台负责查找、转发、超时、取消和事件推送。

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
    App[Android 应用] -->|client-sdk| Runtime[AgentRuntimeService]
    Runtime -->|绑定并调用| A[Service A]
    Runtime -->|绑定并调用| B[Service B]
  end
  Bridge -->|vsock| Runtime
  Other["其他应用里的 Agent<br>runtime-mcp --pair"] -->|用户允许后| Runtime
```

| 名词 | 含义 |
|---|---|
| Runtime | 本仓库的 AgentRuntimeService，每台设备只有一个 |
| Service | 提供能力的 Android Service 组件，写在各自的 APK 里 |
| 能力（capability） | Service 提供的一项功能，用 `serviceId` + `capabilityId` + 版本定位，例如 `demo.greeter` 的 `text.greet` 1.0 |
| 描述符 | APK 里的 `service.json`，说明有哪些能力、参数格式和能否重试 |
| Guest Bridge | 虚拟机里的小程序，把虚拟机内的请求转发给宿主 |
| `sessionId` | 标识是哪个 Agent 在调用，由调用方填写，不同 Agent 不能相同 |

Service 平时不运行。第一次被调用时，Runtime 才启动并绑定它。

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
adb shell am start-foreground-service -n dev.moss.runtime/.android.AgentRuntimeService
adb push guest/target/aarch64-unknown-linux-musl/release/host-gateway /data/local/tmp/
adb shell "nohup /data/local/tmp/host-gateway --listen tcp:127.0.0.1:7100 --guest dev >/dev/null 2>&1 &"
adb forward tcp:7100 tcp:7100
```

### 4. 发现并调用能力

```sh
(cd guest && cargo build -p runtime-cli)
export AGENT_RUNTIME_ENDPOINT=tcp:127.0.0.1:7100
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

以一个返回问候语的 Service 为例，`serviceId` 为 `demo.greeter`。发布自己的 Service 时，建议用自己的域名倒序开头，例如 `com.example.ocr`，减少重名的机会。这个前缀不强制。

Service 和 Runtime 各自发版，分别覆盖更新，双方不比较发布版本号。Runtime 检查通信接口 `spiVersion` 的主版本。主版本不同就不启用，并在「Runtime 管理」里说明原因。SPI 的后续扩展只增加可选内容，保持已有含义。

### 1. 添加依赖

SDK 还没有发布到 Maven 仓库。先把本仓库克隆到本地，再在你的工程里引用源码：

```kotlin
// settings.gradle.kts
includeBuild("../agent-runtime-service")

// 应用模块的 build.gradle.kts，minSdk 不低于 34
dependencies {
    implementation("agent-runtime-service:service-sdk")
    testImplementation("junit:junit:4.13.2")
}
```

请使用与本仓库相同的 Android Gradle Plugin 9.5.3。

### 2. 编写描述符

`src/main/assets/agent/service.json`：

```json
{
  "descriptorVersion": "1.0",
  "serviceId": "demo.greeter",
  "serviceVersion": "1.0.0",
  "spiVersion": "1.0",
  "name": "问候",
  "capabilities": [
    {
      "id": "text.greet",
      "version": "1.0",
      "name": "生成问候语",
      "description": "根据名字返回一句问候",
      "encoding": "application/json",
      "inputSchema": "schemas/greet.json",
      "mode": "unary",
      "retryPolicy": "read_only"
    },
    {
      "id": "page.fill",
      "version": "1.0",
      "name": "填写页面",
      "description": "依次填写页面上的字段",
      "encoding": "application/json",
      "inputSchema": "schemas/fill.json",
      "mode": "unary",
      "retryPolicy": "unsafe",
      "cancellable": true,
      "exclusiveResource": "system.ui"
    }
  ]
}
```

`src/main/assets/agent/schemas/greet.json` 用 JSON Schema 描述参数，SDK 会在调用你的代码之前先校验：

```json
{
  "type": "object",
  "required": ["name"],
  "additionalProperties": false,
  "properties": {
    "name": { "type": "string", "minLength": 1, "maxLength": 50 }
  }
}
```

`fill.json` 的写法相同，声明一个字符串数组 `fields`。

能力的字段：

| 字段 | 取值 | 说明 |
|---|---|---|
| `id`、`version` | 如 `text.greet`、`1.0` | 必填。版本为 `主版本.次版本`，不兼容的修改要升主版本 |
| `name`、`description` | 文本 | `name` 必填。Agent 靠它们判断该用哪个能力，请写清楚用途 |
| `encoding` | `application/json` | 必填，目前只支持这一种 |
| `inputSchema`、`outputSchema` | 相对描述符的路径 | `inputSchema` 必填 |
| `mode` | `unary`、`job`、`session`、`subscription`、`batch` | 必填，见[其他调用方式](#5-其他调用方式) |
| `retryPolicy` | `read_only`、`safe`、`unsafe` | 默认 `unsafe`，见[返回结果与重试](#返回结果与重试) |
| `cancellable` | `true`、`false` | 默认 `false` |
| `session` | `none`、`optional`、`required` | 是否需要先打开业务会话，默认 `none` |
| `interaction` | `none`、`user` | 是否需要用户在屏幕上操作，默认 `none` |
| `exclusiveResource` | `system.ui` | 会弹出界面或自动点击时必须声明，见[界面占用](#界面占用) |
| `details` | JSON 对象 | 可选，补充说明，例如数量上限、保留时间 |

### 3. 实现 Service

```kotlin
package com.example.greeter

import dev.moss.runtime.contract.Execution
import dev.moss.runtime.service.AgentCall
import dev.moss.runtime.service.AgentService
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class GreeterService : AgentService() {
    override fun onInvoke(call: AgentCall) {
        when (call.capability.id) {
            "text.greet" -> greet(call)
            "page.fill" -> fill(call)
        }
    }

    private fun greet(call: AgentCall) {
        // 参数已按 greet.json 校验过
        val name = call.payload.jsonObject.getValue("name").jsonPrimitive.content
        call.complete(buildJsonObject { put("text", "你好，$name") })
    }

    private fun fill(call: AgentCall) {
        val fields = call.payload.jsonObject.getValue("fields").jsonArray
        fields.forEachIndexed { index, field ->
            if (call.isCancelled) {
                call.fail("CANCELLED", "已取消", if (index == 0) Execution.NOT_STARTED else Execution.PARTIAL)
                return
            }
            // 每一步界面操作都放在 use 里。占用失效后这里会抛出异常，不会再碰界面
            call.lease!!.use { typeInto(field.jsonPrimitive.content) }
            call.progress(buildJsonObject { put("done", index + 1) })
        }
        // 默认同时释放 system.ui
        call.complete(buildJsonObject { put("filled", fields.size) })
    }

    private fun typeInto(field: String) = Thread.sleep(field.length * 100L)
}
```

每次调用必须用 `complete`、`accept` 或 `fail` 回应一次。`onInvoke` 在工作线程上执行，可以直接做耗时操作。`typeInto` 代表你自己的界面操作代码。

在 `AndroidManifest.xml` 中声明组件：

```xml
<service
    android:name=".GreeterService"
    android:exported="true"
    android:permission="dev.moss.runtime.permission.BIND_AGENT_SERVICE">
    <intent-filter>
        <action android:name="dev.moss.runtime.action.AGENT_SERVICE" />
    </intent-filter>
    <meta-data
        android:name="dev.moss.runtime.descriptor"
        android:value="agent/service.json" />
</service>
```

`action`、`permission` 和 `meta-data` 的 `name` 必须与上面完全一致。

### 4. 校验并安装

描述符写错时，Service 不会出现在能力列表里。加一个单元测试，可以在安装前发现问题：

```kotlin
package com.example.greeter

import dev.moss.runtime.service.DescriptorBuilder
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

class DescriptorTest {
    @Test
    fun descriptorIsValid() {
        val declaration = DescriptorBuilder.validate(File("src/main/assets"), "agent/service.json")
        assertTrue(declaration.isolated.isEmpty())
    }
}
```

用自己的证书签名并安装 APK。所有 Service 都要像示例一样在组件上声明 `dev.moss.runtime.permission.BIND_AGENT_SERVICE`。

1. 打开[「Runtime 管理」](#runtime-管理)，在「提供服务的应用」里找到自己的应用。若已[自动启用](#权限与签名)，直接到第 3 步。
2. 核对包名、签名证书和能力列表，点「允许」。可同时勾选使用这些服务的智能体，默认全不选。详见[管理提供服务的应用](#管理提供服务的应用)。
3. 按[快速上手](#快速上手)连接开发用网关，检查目录并试调。若使用配对的智能体测试，先给它勾选这项服务。

```sh
runtime-cli discover
runtime-cli call demo.greeter text.greet 1.0 '{"name":"小明"}'
# {"requestId":"…","status":"ok","result":{"encoding":"application/json","data":{"text":"你好，小明"}}}
```

### 5. 其他调用方式

| `mode` | 适用场景 | 怎么回应 |
|---|---|---|
| `unary` | 很快有结果 | `call.complete(result)` |
| `batch` | 一次处理多项，逐项返回结果 | `call.complete(result)`，部分失败时用 `call.fail(..., execution = PARTIAL, result = ...)` |
| `job` | 耗时长，先受理再查询结果 | `call.accept(jobId, queryCapability)` |
| `subscription` | 持续推送事件 | `openStream` 后 `call.complete(subscription = ...)` |
| `session` | 需要保持上下文的连续操作 | `call.complete(session = ...)` |

```kotlin
// 长任务：先把任务和幂等键存好，再受理
private fun startExport(call: AgentCall) {
    val jobId = jobs.createOnce(call.callerId, call.idempotencyKey!!)
    call.accept(jobId, queryCapability = "export.get")
}

// 订阅：先返回订阅引用，再推送事件
private fun watchClock(call: AgentCall) {
    val stream = openStream(call, "clock-${call.invocationId}")
    call.complete(subscription = reference(stream, closeCapability = "clock.unwatch"))
    thread {
        while (stream.publish(buildJsonObject { put("now", System.currentTimeMillis()) })) Thread.sleep(1_000)
    }
}
```

`job` 需要另外提供查询能力（示例中的 `export.get`），取消任务时重写 `onCancelJob`。`subscription` 需要提供退订能力（示例中的 `clock.unwatch`），在里面调用 `closeStream`。

完整例子见 [`FixtureService`](testing/fixture-service/src/main/kotlin/dev/moss/fixture/FixtureService.kt)，它覆盖了所有调用方式。不使用 SDK 时可以直接实现 `IAgentService`，参考 [`RawService`](testing/fixture-service/src/main/kotlin/dev/moss/fixture/RawService.kt)。

### 6. 设计约束与上线前自查

设计 Service 前，先看设计文档中的 [Service 设计约束](docs/AgentRuntimeService设计.md#45-service-设计约束)，以及[一次调用的流程](docs/AgentRuntimeService设计.md#72-调度超时与取消)。

有些问题平时测试能通过，只在排队、断开、写盘失败或进程被杀时才出现，例如取消没有生效、重试执行了两遍。上线前请对照 [Service 开发自查表](docs/Service开发自查表.md)逐条检查，每条都写了会出什么问题、怎么做和怎么测。

## 调用能力

### Android 应用

按[添加依赖](#1-添加依赖)的方式引用源码，依赖改为 `agent-runtime-service:client-sdk`。应用须与 Runtime 使用相同签名，或者是获得授权的系统特权应用。

```kotlin
val client = AgentRuntimeClient(context, "my-app")
// get() 会阻塞，不要在主线程调用
thread {
    client.whenConnected().get()
    val pending = client.call(
        serviceId = "demo.greeter",
        capabilityId = "text.greet",
        version = "1.0",
        payload = buildJsonObject { put("name", "小明") },
        context = CallContext(sessionId = "agent-1"),
        timeout = Duration.ofSeconds(5),
    )
    val response = pending.result.get()
    when (response.status) {
        CallStatus.OK -> Log.i("App", "结果：${response.result}")
        CallStatus.ACCEPTED -> Log.i("App", "长任务已受理：${response.jobRef}")
        CallStatus.ERROR -> Log.w("App", "失败：${response.error}")
        CallStatus.UNKNOWN -> Log.w("App", "不确定是否已执行：${response.error}")
    }
}
```

- **连接**：断开后会自动重连，但不会重发请求。用完调用 `client.close()`。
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

新版 `runtime-mcp` 收到撤销答复后，每 5 秒静默检查一次。Runtime 和接入程序正常运行时，恢复后最多等一个检查周期就会开始连接，另计本机握手时间。检查不提交申请，也不保持等待连接。如果旧连接还有已经派发的调用，先等它们结束或超时。应用被系统暂停、Runtime 不可用或连接名额已满时，连上所需的时间会更长。

首次申请就被拒绝的 Agent 没有恢复按钮。旧版 Runtime 已撤销的记录只有口令摘要和状态，无法找回服务清单。这两种情况都要用 `runtime_access` 带 `{"retry": true}` 重新申请并核对配对码。若接入程序启动时口令文件已存在，而 Runtime 中没有相应记录，也需这样主动申请。旧版管理页或旧版 Runtime 不显示恢复按钮。旧版接入程序收到撤销答复后会停止检查，用户恢复接入后，调用一次 `runtime_access` 或重启接入程序即可连接。

| 选项 | 作用 |
|---|---|
| `--pair` | 以应用内 Agent 身份接入本机 Runtime，受信应用也用此参数，默认连接 `unix-abstract:dev.moss.runtime.guest`。口令会发到这个地址，因此这时不读取环境变量 `AGENT_RUNTIME_ENDPOINT`，只能用 `--endpoint` 改 |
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

连接地址依次取 `--endpoint`、环境变量 `AGENT_RUNTIME_ENDPOINT`、`unix:/run/agent-runtime/bridge.sock`。支持 `unix:路径`、`unix-abstract:名称`、`tcp:主机:端口` 和 `vsock:CID:端口`。`runtime-mcp --pair` 例外，它不读取这个环境变量。

### MCP

`runtime-mcp` 把所有能力变成 MCP 工具，供支持 MCP 的 Agent 使用。安装新的 Service 后，工具列表会自动更新。

```json
{
  "mcpServers": {
    "agent-runtime": {
      "command": "/path/to/runtime-mcp",
      "args": ["--session", "agent-1"],
      "env": { "AGENT_RUNTIME_ENDPOINT": "tcp:127.0.0.1:7100" }
    }
  }
}
```

工具名由 `serviceId` 和 `capabilityId` 组成，例如 `demo_greeter__text_greet`。每个 Agent 的 `--session` 必须不同。

对声明为 `safe` 的能力，调用方应在首次调用前保存幂等键，通过 `tools/call` 的 `params._meta["dev.moss.runtime/idempotencyKey"]` 传入。遇到结果不明时，保留原会话、项目、参数和幂等键重试。省略时适配器会生成键并在结果的 `_meta` 中返回，丢失整个响应后调用方就无法取回这个键。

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
| `SERVICE_UNAVAILABLE` | Service 启动失败或没有响应 |
| `SERVICE_BUSY` | Service 正忙，本次没有执行 |
| `RESOURCE_BUSY` | 界面正被其他操作占用 |
| `RESOURCE_UNCONFIRMED` | 正在确认界面是否已空闲，稍后再试 |
| `RESOURCE_EXHAUSTED` | 同时进行的请求太多 |
| `DEADLINE_EXCEEDED` | 超时。`status` 为 `unknown` 时可能已经执行 |
| `SERVICE_DISCONNECTED`、`CONNECTION_LOST` | 执行期间 Service 退出，或与 Runtime 的连接断开 |

Service 也可以返回自己的错误码，平台会原样转发。

## 界面占用

会弹出界面或自动点击的能力必须声明 `"exclusiveResource": "system.ui"`。**同一时间只有一个 Service 能占用界面**，其他界面操作会立即收到 `RESOURCE_BUSY`。平台不排队，由调用方决定是否稍后再试。

- **调用方**：虚拟机内的调用必须带 `sessionId`。
- **Service**：每一步界面操作都放在 `call.lease!!.use { }` 里。占用失效后，这里会抛出 `HoldReleasedException`，旧任务就不会再碰界面。
- **释放**：`complete` 和 `fail` 默认同时释放占用。

需要连续操作多步时，可以保留占用，直到会话关闭：

```kotlin
// 会话：保留 system.ui，直到会话关闭
private fun openPage(call: AgentCall) {
    val lease = call.lease!!
    val session = SessionRef().also {
        it.id = lease.holdId
        it.closeCapability = "page.close"
    }
    call.complete(session = session, hold = HoldState.RESERVED)
}

private fun closePage(call: AgentCall, id: String) {
    holds.find(id)?.takeIf { it.callerId == call.callerId }?.release()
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

[Freehands](https://github.com/RuisongZhou/Freehands) 是一个独立的 Android 应用，它的 Runtime 版提供 `dev.freehands` 服务。获得授权的智能体可以用它读取前台应用的控件，并点击、输入、滚动和打开应用。

1. **接入**：安装与 Runtime 同签名的 Freehands Runtime 版，开启它的无障碍服务，再到「智能体接入」给智能体勾选 Freehands。
2. **使用**：依次调用 `phone.open`、`phone.read`、`phone.act`、`phone.close`。每次操作一步，操作后重新读屏。会话最长 90 秒。
3. **停止**：连按三次音量下键，或点通知里的停止按钮，立即收回界面。

安装步骤、参数、示例和安全说明见 [Freehands 接入与使用](docs/Freehands.md)。

## 部署

### 安装方式

Runtime 按系统应用设计，预装到系统镜像后 `android:persistent` 才会生效。普通安装也能使用。收到开机广播 `BOOT_COMPLETED` 或自身覆盖更新广播 `MY_PACKAGE_REPLACED` 时，Runtime 会请求启动前台服务。首次安装不触发更新广播。强停、后台启动限制和厂商广播策略都可能阻止恢复。

麒麟100 的 GreatWall pd2508 测试固件上，系统日志记录了 `asController` 拦截这两种广播，另有 `com.kylinos.powerful:guard` 强停前台进程。可用 `adb shell dumpsys activity services dev.moss.runtime` 核实 `isForeground=true`，结合 `adb shell dumpsys activity broadcasts` 和 logcat 检查是否投递。「Runtime 管理」不会代为启动 Runtime。

正式构建的 APK 没有签名，需要用你自己的证书签名：

```sh
./gradlew :runtime-service:assembleRelease
```

### 权限与签名

| 角色 | 要求 |
|---|---|
| Service | 组件须声明 `dev.moss.runtime.permission.BIND_AGENT_SERVICE`。除自动启用的应用外，由用户在「Runtime 管理」中按包名和签名证书允许 |
| 调用能力的 Android 应用 | 权限 `dev.moss.runtime.permission.ACCESS_RUNTIME`，需要签名相同或为系统特权应用 |
| 「Runtime 管理」 | 权限 `dev.moss.runtime.permission.DIAGNOSTICS`，需要同签名或系统特权授权；接入管理另需 `dev.moss.runtime.permission.MANAGE_AGENTS`，只授予同签名应用 |
| 管理虚拟机的系统组件 | 权限 `dev.moss.runtime.permission.MANAGE_GUESTS`，需要签名相同或为系统特权应用 |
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

调试版还会读取 `Settings.Global` 中的 `agent_runtime_trusted_signers`。正式版默认关闭 `dynamic_service_signers`，不读取也不监听这一项。只有具备 `WRITE_SECURE_SETTINGS` 权限的 shell 或系统组件才能修改。信任按证书生效，同一证书签名的所有 Service 都会通过签名检查。

先查看已有设置。每次 `put` 都会替换整个动态列表，多个摘要用英文逗号分隔。下面用 `CERT_A` 和 `CERT_B` 表示已核实的证书摘要，每个摘要为 64 位十六进制数，也可用冒号分隔各字节。格式错误的项会被忽略并记入日志。

```sh
adb shell settings get global agent_runtime_trusted_signers
adb shell settings put global agent_runtime_trusted_signers "$CERT_A,$CERT_B"
adb shell settings put global agent_runtime_trusted_signers "$CERT_A"  # 仅撤销 B
adb shell settings delete global agent_runtime_trusted_signers         # 撤销全部动态信任
```

设置变化后 Runtime 自动重扫，无需重装或重启。撤销动态信任只影响依靠这项配置启用的 Service。失去准入资格的 Service 会从目录移除并解绑，新调用被拒绝。已发出且尚未收到答复的调用返回 `SERVICE_DISCONNECTED`，执行结果未知。解绑不会终止对方进程。若它仍可能占用 `system.ui`，Runtime 保留未确认的占用，拒绝冲突请求，直到重新启用后核对占用，或确认进程结束后按原有规则释放。

### 接入虚拟机

管理虚拟机的系统组件负责建立 vsock 连接，再通过 [`IGuestChannels.attach(guestId, channel)`](contract/src/main/aidl/dev/moss/runtime/api/IGuestChannels.aidl) 交给 Runtime。虚拟机运行期间要保持绑定。Runtime 不创建虚拟机，也不自己打开 vsock。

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

更大的数据请传引用，不要放进请求里。完整配置见 [`RuntimeConfig`](runtime-service/src/main/kotlin/dev/moss/runtime/RuntimeConfig.kt) 和 [`ContractLimits`](contract/src/main/kotlin/dev/moss/runtime/contract/ContractNames.kt)。

## Runtime 管理

「Runtime 管理」是独立的 Android 应用，用来查看 Runtime 状态、允许应用提供服务，以及选择哪些智能体可以使用这些服务。

先装 Runtime，再安装它的 APK。两者可分别构建、签名和升级。调试版示例：

```sh
./gradlew :runtime-service:assembleDebug :runtime-console:assembleDebug
adb install -r runtime-service/build/outputs/apk/debug/runtime-service-debug.apk
adb install -r runtime-console/build/outputs/apk/debug/runtime-console-debug.apk
adb shell am start -n dev.moss.runtime.console/.ConsoleActivity
```

只更新界面时，单独构建并覆盖安装 `runtime-console` 即可。用 `-PconsoleVersionCode=7` 指定更高版本码，Runtime 的版本码可独立用 `-PruntimeVersionCode=15` 设置。更新界面会关闭旧窗口，重新打开即可查看进行中的调用。更新 Runtime 本身会结束旧进程，应先等调用完成。正式版用 `:runtime-console:assembleRelease` 构建并按上表签名授权。

窗口可见时每秒读取一次。运行时长从当前核心实例创建算起，前台服务状态单独显示。页面列出已发现的 Service、能力版本、接入失败原因、进行中的调用、`system.ui` 占用及虚拟机通道。健康状态取自当前绑定上最近一次业务客户端的健康查询，断开后清空。尚未检查的服务不会因查看页面而被唤醒。虚拟机连接按 Guest 通道统计，无法据此判断虚拟机是否开机。

「复制诊断信息」把当前快照放入系统剪贴板。快照含包名、调用方和虚拟机标识，转发前请核对。最近事件仅保存在本次进程内，最多 64 条，包含错误、超时、断连、占用变化和接入管理操作。快照不含配对码、口令和口令摘要。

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

**“标识已被占用”** 表示已有服务先启用了同一 `serviceId`。原服务不受影响，停用或卸载也不会让出这个标识。换包名后即使用同一证书，也不能继承原来的勾选。若确实要换用另一个包，先移除原应用的记录，再为新服务重新勾选智能体。只改显示名称不影响勾选。

应用已允许但智能体勾选保存失败时，可在「智能体接入」补选。停用提示保存失败时，请重试并确认保存成功。Runtime 最多记录 128 个包、512 个 `serviceId`。达到上限时，先移除不再使用的记录。允许记录损坏或版本无法识别时，Runtime 暂停自动启用，请逐个核对应用后重新允许。

### 接入管理

**添加受信应用**（仅调试版）

1. 在「智能体接入」点「添加受信应用」，按名称或包名搜索当前用户已安装、有桌面入口的应用。共享 UID 或多签名应用不在候选中。
2. 核对应用名、包名和签名证书 SHA-256 指纹。请通过可信渠道核对指纹。使用公开测试密钥签名的包可以被冒充，界面会提示风险。
3. 勾选允许使用的服务（默认全不选），点「设为受信」。**这个应用里运行的任何程序都能免配对使用所选服务**，没有诊断权限。首次连接不产生申请，正在等待的 Agent 下次查询时也会自动连接。

同一应用的各个程序和口令共用一条记录、一个新的 `callerId` 和 4 个连接名额。已有配对授权、待处理申请和可归属的撤销记录合为一条，只保留本次选择的服务。若合并了撤销记录，整条记录保持「已撤销」，需点「恢复接入」并核对应用和服务后确认。旧记录只有 UID 时按本次核实的 UID 归并。更早版本只留下摘要的历史无法关联应用。

「修改服务」和「撤销接入」影响整个应用。撤销后换口令、重启或重新申请都不会自动恢复。「移出名单」会断开连接并删除该项授权和受信记录，原配对不会恢复。如需普通配对，已有口令的程序应主动重新申请。受信应用最多 32 个，包括已撤销的应用，普通配对历史不会挤掉这些记录。

Runtime 按当前 Android 用户、包名和当前签名证书识别应用。同证书更新或重装可沿用记录，UID 改变也保留撤销状态。换证书后不继承受信，即使签名有轮换历史。要改信新证书，须先移出旧项，再核对新证书添加。提供服务的签名策略与这份名单无关。

**普通配对**

有 Agent 申请接入时，状态卡片下方会出现提醒。处理申请时会显示自报名称、配对码和系统识别的来源应用，默认不勾选任何服务。名称和来源应用仅供参考，应以配对码为准。申请过期后，已打开的对话框不能再确认，也不会改为批准另一个申请。提交决定后，对话框锁定到 Runtime 答复为止。

「智能体接入」列出已允许的 Agent、可用服务和连接状态，也保留最近 64 条尚未恢复的撤销记录。超过上限时，最早的记录不再提供恢复按钮。已允许的 Agent 最多 64 个，满额时要先撤销其他授权才能恢复。重名的 Agent 会附上标识的末 4 位，仍然相同时显示更多位。撤销总是立即生效。如果当时没能写入存储，Runtime 会自动重试，页面在保存成功前一直提示，这段时间不要重启设备。

**版本兼容**

请配套更新 Runtime 和「Runtime 管理」。管理快照为 v3。旧管理页不能提交新的服务授权，新管理页连接旧 Runtime 时只能查看。接入程序仍使用原有的 `pair` 首帧。

首次升级时，Runtime 先登记已启用且与自身同签名的服务。在这些服务中，只有 `serviceId` 唯一的才保留原勾选。升级时未安装或无法确定归属的服务要重新勾选。Runtime 可读取无版本和 v1 至 v3 的智能体记录，保存为 `agents.json` v4 后，旧 Runtime 无法识别，不支持降级。

界面通过 [IAgentAccess](contract/src/main/aidl/dev/moss/runtime/api/IAgentAccess.aidl) 读取快照和提交决定，绑定的组件是 `dev.moss.runtime/.android.AgentAccessService`。它与诊断接口分开，每次调用都检查 `MANAGE_AGENTS`，不能从套接字调用。智能体授权和撤销记录保存在 Runtime 的私有目录，重启和更新后仍然有效。恢复只在保存成功后生效。`agents.json` 损坏或版本无法识别时，按全部未授权处理，需要重新配对。快照里的 `unsaved` 表示有撤销还没有写入存储。详见[管理接口和存储规则](docs/AgentRuntimeService设计.md#192-管理接口)。

### 诊断接口与兼容性

界面显式绑定 `dev.moss.runtime/.android.RuntimeDiagnosticsService`，**不使用 `BIND_AUTO_CREATE`**。Runtime 初始化核心后自行在进程内绑定这个组件。组件和每次 Binder 调用均检查诊断权限。读取不发起业务连接、不刷新目录、不探测健康，也不会启动未运行的 Runtime。未安装、未运行、断连、无权限和版本不兼容分别提示，窗口可见时自动重试。

独立的 [IRuntimeDiagnostics](contract/src/main/aidl/dev/moss/runtime/api/IRuntimeDiagnostics.aidl) 提供 `getSnapshot(1)`，返回 JSON 字符串，不支持的版本返回 `null`。版本 1 要求 `schemaVersion` 和 `instanceId`，允许增加可选字段，读取端忽略未知字段。破坏性变更需新增版本并保留原版本实现。旧 Runtime 缺少该组件时显示不兼容，不回退到业务接口。

快照中的 `services`、`issues`、`calls`、`systemUi`、`guests` 和 `events` 分别从内存读取。各部分可能相差一个状态变化。数组超出 Binder 预算时按整条省略，用同名加 `Omitted` 的字段给出省略数。接口不包含请求和结果正文、会话内容、幂等键或异常堆栈。此接口只用于 Android Binder，不改变 Guest 线协议。

## 排查问题

先看 Runtime 的诊断信息，其中列出了已发现的 Service、被拒绝的 Service 及原因，以及最近的事件：

```sh
adb shell dumpsys activity service dev.moss.runtime/.android.AgentRuntimeService
```

| 现象 | 检查 |
|---|---|
| Service 没有出现在 `discover` 里 | 先在「Runtime 管理」检查应用是否待允许、已停用或提示“标识已被占用”，再核对智能体勾选。诊断信息中的 `isolated` 还会列出描述符错误、SPI 主版本不兼容、缺少 `BIND_AGENT_SERVICE` 权限等原因 |
| 刚装好就调用，返回 `CAPABILITY_UNAVAILABLE` | 能力列表还没更新。等收到目录变更通知，或执行 `runtime-cli discover --refresh` 后再试 |
| 应用连接时报 `SecurityException` | 应用没有获得 `ACCESS_RUNTIME` 权限，检查签名是否与 Runtime 一致 |
| `runtime-cli` 退出码为 2 | 检查 `host-gateway` 或 `guest-bridge` 是否在运行，以及 `AGENT_RUNTIME_ENDPOINT` 是否正确 |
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

原有模拟器验证见[验证报告](docs/验证报告.md)。麒麟100 真机已验证只读快照、独立升级界面和 Runtime 恢复运行后的自动重连。该固件的前台自启限制见[部署](#部署)。

## 项目结构

| 目录 | 内容 |
|---|---|
| `contract/` | 各方共用的接口、数据格式和协议 |
| `service-sdk/` | 开发 Service 用的 SDK |
| `client-sdk/` | Android 应用调用能力用的 SDK |
| `runtime-service/` | Runtime 本体 |
| `runtime-console/` | 独立的「Runtime 管理」应用，仅依赖共享契约 |
| `guest/crates/` | 虚拟机和其他应用里的 Agent 使用的 Rust 程序：`guest-bridge`、`runtime-cli`、`runtime-mcp`、`runtime-client`，以及开发用的 `host-gateway` |
| `testing/` | 测试 Service 和设备测试 |
| `scripts/` | 设备测试和虚拟机测试脚本 |
| `docs/` | 设计文档、架构图、验证报告和 Freehands 接入说明 |

`runtime-service` 只能依赖 `contract`，不能依赖任何 Service 或 SDK。`./gradlew :runtime-service:checkRuntimeDependencies` 会检查这一点。

更多资料：

- [设计文档](docs/AgentRuntimeService设计.md)
- [Service 开发自查表](docs/Service开发自查表.md)
- [Freehands 接入与使用](docs/Freehands.md)
- [协议文档](contract/wire/README.md)
- [验证报告](docs/验证报告.md)

## 参与开发

从 `main` 新建分支，通过 PR 合并。提交前请运行：

```sh
./gradlew assembleDebug testDebugUnitTest :runtime-service:checkRuntimeDependencies
(cd guest && cargo fmt --check && cargo clippy --workspace --all-targets -- -D warnings && cargo test)
```

- 修改接口或协议时，同步更新 `contract/wire/` 下的文档和样例，Kotlin 和 Rust 的测试都会读取这些样例。
- 修改测试 Service 的能力时，用 `UPDATE_DESCRIPTORS=1 ./gradlew :testing:fixture-service:testAlphaDebugUnitTest` 重新生成描述符。

## 许可证

尚未指定许可证。
