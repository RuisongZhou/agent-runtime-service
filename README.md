# AgentRuntimeService

麒麟100 宿主上的能力管理与调用平台。各 Service 安装即注册，Android 应用和虚拟机里的 Harness 用同一套接口发现和调用能力。

设计见 [docs/AgentRuntimeService设计.md](docs/AgentRuntimeService设计.md)。

## 模块

| 目录 | 内容 | 依赖 |
|---|---|---|
| `contract/` | 统一 Service 接口（AIDL）、对上接口、封套、版本规则、描述符约定 | 无 |
| `service-sdk/` | 供 Service 开发者选用的 SDK | `contract` |
| `client-sdk/` | Android 侧 Runtime Client SDK | `contract` |
| `runtime-service/` | AgentRuntimeService APK | `contract` |
| `guest/` | 虚拟机侧 Runtime Client、Guest Bridge、CLI、MCP 适配（Rust） | 对上接口的封套约定 |
| `testing/` | 测试 Service 与设备测试 | 各 SDK |

## 构建

需要 JDK 17、Android SDK（platform 36、build-tools 36）和 stable Rust。

```sh
./gradlew assembleDebug testDebugUnitTest
(cd guest && cargo test)
```
