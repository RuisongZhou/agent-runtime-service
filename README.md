# Runtime

[![CI](https://github.com/RuisongZhou/agent-runtime-service/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/RuisongZhou/agent-runtime-service/actions/workflows/ci.yml)

Runtime 是 Android 上的能力调用平台，为麒麟100 开发。它让 AI Agent 用同一套接口发现和调用手机上的各种能力，例如搜索记忆、操作界面、拍照。

- **能力提供方**写一个 Android Service，附上一份 JSON 说明。安装后 Runtime 就能发现它。其他开发者可以用自己的证书签名，用户在「Runtime 管理」里允许后即可启用，无需修改或重装平台。
- **能力调用方**可以是 Android 应用、虚拟机里的 Agent，也可以是其他应用里的 Agent。与平台不同签名的应用和其中的 Agent 须经用户允许。平台负责查找、转发、超时、取消和事件推送。

平台不认识任何具体 Service，也不保存业务数据。

**目录**：[文档](#文档) · [工作原理](#工作原理) · [快速上手](#快速上手) · [项目结构](#项目结构) · [参与开发](#参与开发)

## 文档

| 你想做的事 | 看这里 |
|---|---|
| 先跑起来看看 | [快速上手](#快速上手) |
| 提供能力 | [Service 开发指南](docs/guides/develop-service.md)，可以从[示例记事本](examples/notes/README.md)改起 |
| 在 Android 应用里调用能力 | [在 Android 应用里调用能力](docs/guides/call-from-android.md) |
| 让 Agent 使用能力 | [让 Agent 使用能力](docs/guides/connect-agent.md) |
| 让 Agent 操作手机界面 | [操作手机界面](docs/guides/connect-agent.md#操作手机界面)，由独立应用 Freehands 提供 |
| 装到设备上，配置签名和权限 | [部署](docs/guides/deploy.md) |
| 查看状态，管理授权 | [Runtime 管理](docs/guides/runtime-console.md) |
| 解决问题 | [排查问题](docs/guides/troubleshooting.md)、[返回结果与错误码](docs/reference/results-and-errors.md) |
| 了解设计 | [模块边界](docs/design/modules.md)、[设计文档](docs/design/runtime-service.md) |

参考资料、协议和测试报告见[全部文档](docs/README.md)。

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
  Bridge -->|TCP，用户允许后| Runtime
  Other["其他应用里的 Agent<br>runtime-mcp --pair"] -->|用户允许后| Runtime
```

| 名词 | 含义 |
|---|---|
| Runtime | 本仓库的能力调用平台，入口组件为 `RuntimeService` |
| Service | 提供能力的 Android Service 组件，写在各自的 APK 里 |
| 能力（capability） | Service 提供的一项功能，用 `serviceId` + `capabilityId` + 版本定位，例如 `com.example.notes` 的 `search` 1.0 |
| 描述符 | APK 里的 `service.json`，说明有哪些能力、参数格式和能否重试 |

Service 平时不运行。第一次被调用时，Runtime 才启动并绑定它。图中其他程序的职责见[模块边界](docs/design/modules.md)。

**版本兼容只看 SDK。** 用 SDK 1.x 构建的应用，可以在 1.0 起的所有 Runtime 上使用。目前的 `1.0.0-alpha.2` 是预发布版本，接口还可能变化，见[升级 SDK](docs/guides/develop-service.md#升级-sdk)。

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

换成真实的 Agent 试一试，见[让 Agent 使用能力](docs/guides/connect-agent.md)。要在手机上查看状态和处理授权，安装[「Runtime 管理」](docs/guides/runtime-console.md)。

用完后停止转接：

```sh
adb shell pkill host-gateway
adb forward --remove tcp:7100
```

## 项目结构

| 目录 | 内容 |
|---|---|
| `contract/` | 各方共用的接口、数据格式和协议 |
| `service-sdk/` | 开发 Service 用的 SDK |
| `client-sdk/` | Android 应用调用能力用的 SDK |
| `examples/notes/` | 可单独构建的记事本示例，使用离线 Maven 包 |
| `runtime-service/` | Runtime 本体 |
| `runtime-console/` | 独立的「Runtime 管理」应用 |
| `guest/crates/` | 虚拟机和其他应用里的 Agent 使用的 Rust 程序：`guest-bridge`、`runtime-cli`、`runtime-mcp`、`runtime-client`，以及开发用的 `host-gateway` |
| `testing/` | 测试 Service 和设备测试 |
| `scripts/` | 设备测试和虚拟机测试脚本 |
| `docs/` | [文档](docs/README.md) |

## 参与开发

从 `main` 新建分支，通过 PR 合并。构建、测试、接口检查和文档的要求见 [CONTRIBUTING.md](CONTRIBUTING.md)。

## 许可证

Copyright 2026 RuisongZhou

本项目采用 [Apache-2.0](LICENSE) 许可证。Gradle Wrapper 的来源和许可证见[第三方声明](THIRD_PARTY_NOTICES)。
