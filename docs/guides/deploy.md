# 部署

本文说明怎么把 Runtime 装到设备上、各个角色需要什么权限和签名，以及怎么接入虚拟机。「Runtime 管理」应用的安装见[它的说明](runtime-console.md#安装和更新)。

## 安装方式

Runtime 按系统应用设计，预装到系统镜像后 `android:persistent` 才会生效。普通安装也能使用。收到开机广播 `BOOT_COMPLETED` 或自身覆盖更新广播 `MY_PACKAGE_REPLACED` 时，Runtime 会请求启动前台服务。首次安装不触发更新广播。强停、后台启动限制和厂商广播策略都可能阻止恢复。

可用 `adb shell dumpsys activity services com.kylinos.ai.capability` 核实 `isForeground=true`，结合 `adb shell dumpsys activity broadcasts` 和 logcat 检查是否投递。「Runtime 管理」不会代为启动 Runtime。

正式构建的 APK 没有签名，需要用你自己的证书签名：

```sh
./gradlew :runtime-service:assembleRelease
```

## 权限与签名

| 角色 | 要求 |
|---|---|
| Service | 组件须声明 `com.kylinos.ai.capability.permission.BIND_CAPABILITY_SERVICE`。除自动启用的应用外，由用户在「Runtime 管理」中按包名和签名证书允许 |
| 调用能力的 Android 应用（同签名或系统特权） | 权限 `com.kylinos.ai.capability.permission.ACCESS_RUNTIME`，可使用全部已启用的服务 |
| 调用能力的其他 Android 应用 | 不需要权限和签名，由用户在「Runtime 管理」里[逐个允许](runtime-console.md#应用申请使用服务)，只能使用勾选的服务。部署时可把 [`config.xml`](../../runtime-service/src/main/res/values/config.xml) 的 `app_access` 设为 `false` 关闭 |
| 「Runtime 管理」 | 权限 `com.kylinos.ai.capability.permission.DIAGNOSTICS`，需要同签名或系统特权授权；接入管理另需 `com.kylinos.ai.capability.permission.MANAGE_AGENTS`，只授予同签名应用 |
| 虚拟机里的 Agent | 经 TCP 连接时不需要权限和签名，由用户在「Runtime 管理」里[逐台允许](connect-agent.md#虚拟机里的-agent) |
| 管理虚拟机的系统组件，仅 vsock 方式需要 | 权限 `com.kylinos.ai.capability.permission.MANAGE_GUESTS`，需要签名相同或为系统特权应用 |
| 其他应用里的 Agent | 不需要权限和签名，由用户在「Runtime 管理」里[逐个允许](connect-agent.md#其他应用里的-agent) |

与 Runtime 同签名、签名在固定信任列表中或获得调试版动态信任的 Service 自动启用。自动启用仍受用户停用决定和 `serviceId` 归属限制，也不会自动给智能体勾选服务。正式版的固定列表默认为空。若部署时需要固定信任其他发布者，把签名证书的 SHA-256 写入 [`config.xml`](../../runtime-service/src/main/res/values/config.xml) 的静态列表，然后重新构建 Runtime。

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

## 接入虚拟机

虚拟机里的 `guest-bridge` 主动连接宿主，有两种方式：

| 方式 | 由谁监听 | 由谁确认虚拟机的身份 |
|---|---|---|
| TCP，默认 | Runtime | 用户逐台允许 |
| vsock | 管理虚拟机的系统组件 | 这个组件 |

不管哪种方式，Runtime 都不创建、唤醒或停止虚拟机。

### 经 TCP 连接

Runtime 监听 [`config.xml`](../../runtime-service/src/main/res/values/config.xml) 的 `guest_address`，默认是 `11.99.3.2:7100`，也就是 AVF 分给虚拟机的网络里宿主的地址。设备使用其他地址时修改它，然后重新构建 Runtime。设为空就关闭这个入口。标准 AVF 随机选择这个网段，设备重启后就会变，要先由设备厂商把它固定下来，或者改用 vsock。

- 不需要其他系统组件。SELinux 为 Enforcing 时，普通应用也可以监听 TCP 端口，不需要修改系统策略。
- 只接受来自虚拟机网络的连接。宿主上的应用连接后会被立即断开。
- 宿主的这个地址只在虚拟机运行时存在。Runtime 在启动时就占住端口，不等虚拟机启动。
- 其他应用抢先占用端口时，Runtime 记录 `guest_port` 错误，每 5 秒重试一次。Bridge 会发现对方不是 Runtime，不发送请求和口令，见[协议文档](../../contract/wire/README.md#经-tcp-连接的虚拟机)。

### 经 vsock 连接

普通应用不能使用 vsock，所以由管理虚拟机的系统组件监听，Bridge 用 `--connect vsock:2:7100` 连接它。这个组件再通过 [`IGuestChannels.attach(guestId, channel)`](../../contract/src/main/aidl/com/kylinos/ai/capability/api/IGuestChannels.aidl) 交给 Runtime，并担保虚拟机的身份：同一台虚拟机每次都用相同的 `guestId`。交出后关闭自己的描述符，虚拟机运行期间保持绑定。改由宿主连接虚拟机时，Bridge 用 `--accept vsock:any:7100`。Microdroid 不允许载荷主动连接 vsock，只能用这种方式。

从 Android 17 起，SELinux 的默认策略不允许普通应用把 vsock 交给另一个应用，`attach` 会抛出 `DeadObjectException`。此时由管理虚拟机的应用保留 vsock，用 `ParcelFileDescriptor.createReliableSocketPair()` 建立一对本地套接字，把其中一端交给 `attach`，并在另一端与 vsock 之间双向转发字节。写法见 [`AvfTest`](../../testing/device-tests/src/androidTest/kotlin/com/kylinos/ai/capability/devicetests/AvfTest.kt)。

### 共享公共目录

虚拟机用 virtiofs 共享 Android 的公共目录时，标签要与目录名相同，例如 `Download`，并共享整个目录。这样 Agent 可以直接使用其中的原文件，不用下载，`runtime-mcp` 会自动识别，不需要配置。

### Microdroid 和没有可写目录的虚拟机

在禁止启动子进程的 Microdroid 载荷中，可把 `runtime-mcp` 作为 Rust 库链接进载荷。每个会话用一个独立线程运行 `runtime_mcp::serve(input, output, endpoint, context, timeout, files)`，传入两条单向管道的读端和写端、Bridge 地址、含会话和项目 ID 的 `Context`、调用超时及存放文件的目录。没有可写目录时 `files` 传 `None`，Agent 只能得到文件信息，得不到文件。请求和响应均为每行一条 JSON-RPC 消息，与命令行的标准输入输出共用实现。关闭输入结束会话，已派发的请求仍可完成。

没有可写目录时，Linux 和 Android 客体中的 Bridge 可用 `unix-abstract:agent-runtime` 监听本机客户端。抽象套接字没有文件权限保护，仅用于同一信任域内的进程。

### 开发用的 host-gateway

`host-gateway` 只用于开发，用法见[快速上手](../../README.md#快速上手)。它依赖的本地套接字在正式版中是关闭的，由 `guest_gateway_socket` 控制。同一个套接字也供其他应用里的 Agent 接入：root 和系统进程可以作为虚拟机网关，普通应用凭配对授权或受信记录接入。
