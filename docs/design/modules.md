# 模块边界

本文说明每个模块做什么、收什么、交出什么，以及哪些事不归它管。

```mermaid
flowchart LR
  subgraph VM[虚拟机]
    Agent[Agent] -->|MCP| Mcp[runtime-mcp]
    Script[脚本] -->|命令行| Cli[runtime-cli]
    Mcp -->|帧协议| Bridge[guest-bridge]
    Cli -->|帧协议| Bridge
  end
  subgraph Host[Android 宿主]
    Runtime[runtime-service]
    App["Android APP（含其他 Service）"] -->|client-sdk| Runtime
    Other["其他应用里的 Agent<br>runtime-mcp --pair"] -->|帧协议| Runtime
    Console[runtime-console] -->|管理接口| Runtime
    Runtime -->|ICapabilityService| Service[各 Service]
  end
  Bridge ==>|"帧协议，经 TCP"| Runtime
```

单独运行的模块：

| 模块 | 职责 | 输入 | 输出 |
|---|---|---|---|
| `runtime-mcp` | 在 MCP 和 Runtime 协议之间翻译 | Agent 发来的 MCP 消息 | 发给 Runtime 的请求，还给 Agent 的 MCP 结果和文件路径 |
| `runtime-cli` | 让脚本不经过 MCP 也能调用能力 | 命令行参数 | 每行一个 JSON，以及退出码 |
| `guest-bridge` | 维持虚拟机到宿主的连接，供虚拟机里的程序共用 | 本地程序的请求 | 同样的请求，经 TCP 发往宿主 |
| `runtime-service` | 发现 Service，检查权限，转发请求和结果 | 各类调用方的请求 | 对 Service 的调用，还给调用方的结果 |
| Service | 执行业务，保存业务数据 | Runtime 转来的调用 | 业务结果 |
| `runtime-console` | 供用户查看状态、处理授权 | 用户操作和 Runtime 的状态 | 允许、拒绝、撤销等决定 |

编译进其他程序的库：

| 库 | 给谁用 | 做什么 |
|---|---|---|
| `client-sdk` | Android 应用 | 连接 Runtime，等待授权，断线重连，连接期间让请求等待，处理超时，收发文件。Service 用它调用其他 Service 时，传递超时和取消 |
| `service-sdk` | Service | 确认请求来自 Runtime，检查参数，收发文件，管理线程和界面占用，统计没做完的工作 |
| `runtime-client` | Rust 程序 | 收发帧，匹配请求和响应，分块上传和下载文件。它不会自动重连，由使用它的程序决定 |
| `contract` | 以上各方 | 共用的 AIDL、数据格式和错误码 |

选择用哪项能力的是 Agent 自己的 LLM。上面的模块都不理解能力说明，只负责传递和转发，也都不会自动重发请求。

## Android 接口

Runtime 的包名是 `com.kylinos.ai.capability`，管理端是 `com.kylinos.ai.capability.console`。下表中的包名和 Action 均省略 `com.kylinos.ai.capability` 前缀。

| 接入方 | 代码入口 | 绑定接口 |
|---|---|---|
| 服务提供方 | `.service.CapabilityService`、`.service.CapabilityCall` | Runtime 通过 `.action.CAPABILITY_SERVICE` 发现服务，使用 `.spi.ICapabilityService` 和 `.spi.ICapabilityCallback` 调用并接收结果 |
| Android 调用方 | `.client.RuntimeClient` | SDK 通过 `.api.IRuntime` 调用。持有 `ACCESS_RUNTIME` 权限时使用 `.action.RUNTIME`，否则使用 `.action.APP_RUNTIME` |
| 管理端 | `.console.ConsoleActivity` | 通过 `.api.IAgentAccess` 管理接入，须与 Runtime 同签名 |

公共类型在 `.contract` 包中。依赖配置和清单声明见 [Service 开发指南](../guides/develop-service.md#添加依赖)。

## 一次调用怎么走

以虚拟机里的 Agent 搜索记忆为例：

1. Agent 调用 MCP 工具 `memory__fact_search`，参数是 `{"query":"偏好","limit":3}`。
2. `runtime-mcp` 查到它对应 `memory` 的 `fact.search` 1.0，改写成一个 Runtime 请求。
3. `guest-bridge` 记下请求来自哪个程序，经 TCP 发给宿主。
4. `runtime-service` 确认调用方有权使用，按需启动记忆 Service，再把请求转给它。
5. Service 检查参数，执行搜索，返回结果。

结果沿原路返回。业务参数和结果都原样传递，中间的模块不会改动。只有文件例外：`runtime-mcp` 上传文件后把参数里的路径换成文件名，再把结果里的文件换成本地路径，见[设计文档 §14.4](runtime-service.md#144-文件传递)。

## runtime-mcp 和 guest-bridge

这两个最容易混淆。`runtime-mcp` 负责翻译，`guest-bridge` 负责连接，前者是后者的客户端。

`runtime-mcp` 由 Agent 启动，每个会话一个，通过标准输入输出通信，不监听端口。它要知道有哪些能力，才能生成工具列表。工具只是数据，新增 Service 时不用改它的代码。调用方有权使用的 Service 都会列出来，目前不能只列其中一个。

`guest-bridge` 随虚拟机启动，整个虚拟机一个。它不懂 MCP，也不知道有哪些能力，只管让多个程序共用一条连接，断线或虚拟机休眠后重连。断线时还没有结果的请求，它会逐一答复是“未执行”还是“结果未知”。它不核实本地程序的身份，能连上它的程序，就能使用这台虚拟机可用的全部能力。

如果 Agent 运行在其他 Android 应用里，就不需要 `guest-bridge`，用 `runtime-mcp --pair` 直接连接 Runtime。

目前有一个限制：虚拟机里的 `runtime-mcp` 如果启动时连不上宿主，恢复后不会通知 Agent，需要 Agent 重新读取工具列表。`--pair` 会在后台重试，没有这个问题。

## Runtime 和 Service

Runtime 决定谁能使用哪个 Service，Service 决定对方能访问哪些数据、做哪些操作。

不同调用方从不同入口进来，身份由系统或可信组件确认，请求内容改变不了它：

| 调用方 | 怎样确认身份 | 可以使用 |
|---|---|---|
| 同签名或系统特权应用 | `ACCESS_RUNTIME` 权限 | 所有已启用的 Service |
| 其他 Android 应用 | 系统提供的 UID、包名和签名证书 | 用户勾选的 Service |
| 经 TCP 连接的虚拟机 | 口令，由用户核对配对码 | 用户勾选的 Service |
| 由系统组件经 vsock 接入的虚拟机 | 由这个组件担保 | 所有已启用的 Service |
| 其他应用里的 Agent，目前只在调试版开放 | 口令和 UID，由用户核对配对码；或已添加为受信应用 | 用户勾选的 Service |

在 Runtime 看来，一台虚拟机就是一个调用方。里面的 Agent 靠 `sessionId` 区分，但它由调用方自己填写，不能当作安全边界。

Runtime 会处理并发限制、超时、取消和界面占用，并保存授权记录。它在有调用时连接 Service，空闲后断开，并显示运行情况，但不停止 Service，也不冻结或结束它的进程。Service 的工作何时开始和结束、进程退出后如何恢复，由 Service 自己负责。它不检查业务参数，不按幂等键去重，也不保存业务数据，这些都由 Service 负责。`service-sdk` 会替 Service 检查参数，不用 SDK 时要自己做。

`runtime-console` 只用来提交用户的决定，授权记录保存在 Runtime 里。关闭它不影响已有的授权和调用。

## 虚拟机的连接由谁建立

`guest-bridge` 主动连接 Runtime，因为只有虚拟机知道自己何时启动和唤醒。Runtime 只监听，不启动、唤醒或停止虚拟机，15 秒没有收到心跳就认为虚拟机离线。

默认经 TCP 连接，Runtime 自己监听，不依赖其他组件，身份由用户确认。系统镜像里有管理虚拟机的组件时，也可以由它经 vsock 接收连接，再通过 `IGuestChannels.attach` 交给 Runtime，并担保这台虚拟机的身份。这个组件不在本仓库里，`host-gateway` 是它在开发环境里的替代品，需要 root 和调试版 Runtime，不能用于正式环境。两种方式的要求见[部署](../guides/deploy.md#接入虚拟机)。

## 新增程序放在哪里

| 想做的事 | 做法 |
|---|---|
| 给 Agent 增加能力 | 写一个 Service，不用改 Runtime、`guest-bridge` 或 `runtime-mcp` |
| 让支持 MCP 的 Agent 使用能力 | 直接配置 `runtime-mcp` |
| 虚拟机里的程序直接调用能力 | 用 `runtime-client` 或 `runtime-cli` 连接 `guest-bridge` |
| Android 应用调用能力 | 使用 `client-sdk` |
| 一个 Service 使用另一个 Service | 在 Service 里使用 `client-sdk`，见[开发指南](../guides/develop-service.md#在-service-里调用其他-service) |
| 提供名称固定的 MCP 工具，例如只提供记忆功能 | 自己写一个 MCP 程序，放在 `runtime-mcp` 的位置，下游仍然连接 `guest-bridge` |

最后一种不需要接入 LLM。在代码里写明每个工具对应哪项能力，例如 `search_memory` 对应 `memory` 的 `fact.search` 1.0，再按对应关系转发即可。换用另一个 Service 时，只有能力标识和参数格式都相同，对应关系才继续有效。

## 依赖关系

`runtime-service`、`runtime-console`、`client-sdk` 和 `service-sdk` 都只依赖 `contract`，彼此不依赖。Service 一般只用 `service-sdk`，需要调用其他 Service 时才加上 `client-sdk`，因为它会让应用申请调用 Runtime 的权限。

外部 Service 可用[离线 Maven 包或源码组合构建](../guides/develop-service.md#添加依赖)。两个 SDK 都通过 `api` 传递同一份 `contract`。构建 APK 不需要平台实现或其他 Service；运行时调用能力仍需要设备上有 Runtime、提供该能力的 Service 和相应授权。

三个构件共用根构建脚本的 `sdkVersion`。按 SDK 的公开 API 变更发版：不兼容改动升主版本，兼容新增升次版本，修复升补丁版本。Runtime APK 单独发版，不要求与 SDK 同版。双方能否通信由 `InterfaceVersions` 里的接口版本决定，不比较构件版本，规则见[设计文档 §4.4](runtime-service.md#44-版本规则)。

`contract` 的一部分内容只供 Runtime 和 SDK 使用，标有 `@InternalCapabilityApi`。本仓库的模块在根构建脚本里统一允许使用，外部应用直接使用会编译失败。

Rust 程序不引用 Kotlin 代码，两边按同一份[协议文档](../../contract/wire/README.md)实现，并共用 `contract/wire/fixtures/` 里的样例做测试，避免协议走样。设计上的理由见[设计文档](runtime-service.md)。
