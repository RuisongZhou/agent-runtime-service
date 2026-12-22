# AgentRuntimeService

麒麟100 宿主上的能力管理与调用平台。Service 装上即注册，Android 应用和虚拟机里的 Harness 用同一套接口发现和调用能力。平台不认识任何具体 Service，也不保存业务状态。

- 设计：[docs/AgentRuntimeService设计.md](docs/AgentRuntimeService设计.md)
- 验证结果与待确认事项：[docs/验证报告.md](docs/验证报告.md)
- 对上协议：[contract/wire/README.md](contract/wire/README.md)

## 模块

| 目录 | 内容 | 依赖 |
|---|---|---|
| `contract/` | `IAgentService` 等 AIDL、对上接口、封套、版本规则、描述符解析 | 无 |
| `service-sdk/` | Service 基类、占用与事件封装、描述符生成和校验 | `contract` |
| `client-sdk/` | Android 应用使用的 Runtime Client SDK | `contract` |
| `runtime-service/` | AgentRuntimeService APK，宿主上唯一的实例 | 仅 `contract` |
| `guest/crates/runtime-client` | 虚拟机内使用的 Runtime Client SDK（Rust） | `contract/wire` 的协议与样例 |
| `guest/crates/guest-bridge` | Guest Bridge | `runtime-client` |
| `guest/crates/runtime-cli`、`runtime-mcp` | 命令行客户端、MCP 适配 | `runtime-client` |
| `guest/crates/host-gateway` | 把宿主 vsock 转接到 Runtime，供开发环境使用 | `runtime-client` |
| `testing/` | 无业务含义的测试 Service、设备测试 | 各 SDK |

`./gradlew :runtime-service:checkRuntimeDependencies` 会在 Runtime 链接了契约和通用库以外的内容时失败。

虚拟机侧用 Rust 编写，每个程序是约 0.5 MB 的静态二进制，虚拟机镜像不需要 JVM。

## 构建

需要 JDK 17、Android SDK（platform 36、build-tools 36）和 stable Rust。

```sh
export ANDROID_HOME=/path/to/android-sdk
./gradlew assembleDebug testDebugUnitTest

rustup target add aarch64-unknown-linux-musl
cd guest && cargo test && cargo build --release --target aarch64-unknown-linux-musl
```

构建产物可以放到其他磁盘：Gradle 用 `-PbuildRoot=<目录>`，Rust 用 `CARGO_TARGET_DIR`。

## 接入一个 Service

1. 依赖 `service-sdk`，继承 `AgentService` 并实现 `onInvoke`。也可以不用 SDK，直接实现 `IAgentService`，参考 `testing/fixture-service` 的 `RawService`。
2. 在 `assets` 中放描述符和 JSON Schema。`DescriptorBuilder` 可以生成描述符，并在单元测试里按 Runtime 的规则校验。
3. 在 Manifest 中导出组件：

```xml
<service
    android:name=".MyAgentService"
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

Service 必须与 Runtime 同签名，或者签名证书列在 Runtime 的 `trusted_service_signers` 中。没有进入目录时，用 `adb shell dumpsys activity service dev.moss.runtime/.android.AgentRuntimeService` 查看原因。

声明了 `system.ui` 的能力，每一步界面操作都放在 `call.lease.use { }` 里执行。占用释放后旧任务会在这里抛出 `HoldReleasedException`，不会再碰界面。

同一时间只有一个 Service 能占用 `system.ui`。占用期间调用其他 Service 的界面能力会立即返回 `RESOURCE_BUSY`，平台不排队，由调用方决定是否稍后再试。

持有占用的 Service 断开后，平台按它的进程状态处理：

| 情况 | 占用 |
|---|---|
| 已卸载，进程已退出 | 立即解除 |
| 进程已退出，30 秒内没有恢复 | 解除。Service 仍在目录中时，下次调用会重新启动它 |
| 进程仍在运行但没有响应 | 保留，冲突请求返回 `RESOURCE_UNCONFIRMED` |

时限由 `RuntimeConfig.holdReleaseMillis` 设置。

## 调用能力

Android 应用依赖 `client-sdk`：

```kotlin
val client = AgentRuntimeClient(context, "my-app")
client.whenConnected().get()
val answer = client.call("ocr", "text.recognize", "1.0", payload).result.get()
```

虚拟机内：

```sh
guest-bridge --connect vsock:2:7100      # 虚拟机主动连接宿主
guest-bridge --accept vsock:any:7100     # 宿主主动连接虚拟机，AVF 使用这种方式
runtime-cli discover
runtime-cli call ocr text.recognize 1.0 '{"imageRef":"ref-31"}' --session agent-1
runtime-mcp --session agent-1            # MCP stdio 服务
```

结果为 `unknown` 时，SDK、Bridge 和 Runtime 都不会自动重试，由调用方按能力声明的 `retryPolicy` 处理。

## 部署

- Runtime 按系统应用设计，作为系统镜像的一部分时 `android:persistent` 生效。普通安装时由开机广播启动前台服务。
- 管理虚拟机的系统组件持有 `MANAGE_GUESTS` 权限，把已连接的 vsock 和虚拟机标识交给 `IGuestChannels.attach`。Runtime 不创建 vsock，也不管理虚拟机。
- 调试包额外监听一个本地抽象套接字，只接受 root 和 system 进程，供 `host-gateway` 使用。正式包关闭，由 `guest_gateway_socket` 控制。

## 设备测试

脚本使用 `PATH` 中的 `adb` 和 `ANDROID_SERIAL`，会清除设备上测试 Service 和 Runtime 的数据，请使用专用模拟器。

```sh
python3 scripts/device_tests.py --reboot      # 设计 §20.1、§20.2，含一次重启
python3 scripts/device_tests.py --measure     # 设计 §20.3
```

Guest 端到端场景需要可以 `adb root` 的设备。`vm` 传输在 Android 内用 QEMU 软件模拟启动一台独立内核的 Linux 虚拟机，经 virtio-vsock 连接宿主，不使用 AVF。

```sh
scripts/guest_vm/prepare.sh                   # 首次使用 vm 传输前执行
python3 scripts/guest_tests.py                # unix、loopback、vm 各跑一遍
python3 scripts/guest_tests.py --measure
```

AVF 用例在支持 AVF 的设备上启动 Microdroid，需要先用 NDK 构建载荷，再把目录传给 Gradle：

```sh
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$NDK/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android34-clang
(cd guest && cargo build --release --target aarch64-linux-android -p avf-payload)
mkdir -p out/avf/arm64-v8a && cp guest/target/aarch64-linux-android/release/libavf_payload.so out/avf/arm64-v8a/
ORG_GRADLE_PROJECT_avfPayloadDir=$PWD/out/avf python3 scripts/device_tests.py --filter AvfTest
```
