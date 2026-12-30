# Freehands：让智能体操作手机界面

[Freehands](https://github.com/RuisongZhou/Freehands) 是一个独立的 Android 应用，能读取屏幕上的控件，并替用户点击、输入、滚动和打开应用。它的 Runtime 版提供 `dev.freehands` 服务，接入后，获得授权的智能体可以通过 Runtime 操作前台应用。

本文以 Freehands `0.1.0-rc.1` 和 Runtime `0.7.0` 的调用约定为准。文中的 Runtime 包名已更新，工具名和参数仍对应旧版 Freehands。接入本版 Runtime 需要先迁移 SDK 并重新构建 Freehands。

**目录**：[介绍](#介绍) · [接入](#接入) · [使用](#使用) · [停止与安全](#停止与安全) · [排查问题](#排查问题) · [验证情况](#验证情况)

## 介绍

### 两个版本

| | 普通版 | Runtime 版 |
|---|---|---|
| 用途 | 用户自己打字、说话或写命令来操作手机 | 包含普通版的功能，另外供智能体通过 Runtime 调用 |
| 系统 | Android 13 以上 | Android 14 以上 |
| 依赖 Runtime | 否 | 仅智能体调用时需要 |
| 发布文件 | `Freehands-*-standard.apk` | `Freehands-*-runtime.apk` |

两版包名都是 `dev.freehands`，只能装一个。接入 Runtime 要用 Runtime 版。

通过 Runtime 调用时，只需开启 Freehands 的无障碍服务，不需要增强权限、麦克风、实时模型或 API Key。理解任务和决定下一步由智能体负责，Freehands 只执行单步操作。

### 工作方式

```mermaid
flowchart LR
  Agent[智能体] -->|runtime-mcp 或 client-sdk| Runtime[Runtime]
  Runtime -->|绑定并调用| Service["Freehands<br>dev.freehands"]
  Service -->|无障碍服务| App[前台应用]
```

智能体先开启一个会话，独占 `system.ui`，然后反复“读屏、操作一步、再读屏”，最后关闭会话。会话期间，其他需要占用界面的调用会收到 `RESOURCE_BUSY`，规则见 [README 的界面占用](../README.md#界面占用)。

### 能做和不能做的事

- **能做**：读取当前焦点窗口的控件，打开应用，点击，在输入框里输入，上下滚动，返回，回桌面。
- **不提供**：截图、按坐标点击、拖放、执行 shell 命令，以及 Freehands 普通版里的其他命令。不向系统报告控件的应用无法操作。

## 接入

### 1. 安装 Runtime

先按 [README](../README.md#runtime-管理) 安装 Runtime 和「Runtime 管理」，确认 Runtime 正在运行。

### 2. 安装 Freehands 的 Runtime 版

**Freehands 必须与 Runtime 使用同一签名。** Freehands 会自行检查，只在「Runtime 管理」里点「允许」不能代替同签名。先确认设备上 Runtime 的签名，再选一种安装方式。

**自己构建**（推荐，签名最容易保持一致）。准备 JDK 17 以上，以及 Android SDK 的 platform 36 和 37.2，把两个仓库克隆到同一目录，在 Freehands 仓库里执行：

```sh
./gradlew -PagentRuntimeDir=../agent-runtime-service :app:assembleRuntimeDebug
adb install -r app/build/outputs/apk/runtime/debug/app-runtime-debug.apk
```

在同一台电脑上构建的调试版默认使用同一个调试证书，因此与本机构建的调试版 Runtime 签名相同。不加 `-PagentRuntimeDir` 时构建出来的是普通版，不含 `dev.freehands` 服务。

**使用预发行包**。从 [Freehands Releases](https://github.com/RuisongZhou/Freehands/releases) 下载 `-runtime.apk`，用下面的命令比较它和设备上 Runtime 的证书摘要，一致才能使用：

```sh
adb pull "$(adb shell pm path com.kylinos.ai.capability | sed 's/^package://' | tr -d '\r')" runtime-service.apk    # 取出设备上的 Runtime
apksigner verify --print-certs runtime-service.apk
apksigner verify --print-certs Freehands-0.1.0-rc.1-runtime.apk
```

预发行包使用开发测试证书，不是正式签名。如果提示签名不匹配而无法覆盖安装，不要直接卸载旧版，否则会丢失 Freehands 的设置。

### 3. 开启权限

1. 打开 Freehands，按提示在系统设置里开启它的无障碍服务。
2. 允许通知。这样在其他应用里也能从通知栏停止操作。

### 4. 授权给智能体

1. 打开「Runtime 管理」，确认服务列表里有 Freehands。同签名的服务会自动启用，不需要点「允许」。
2. 在「智能体接入」里选择要使用它的智能体，点「修改服务」，勾选 Freehands。安装 Freehands 不会自动给已有的智能体授权。

智能体还没有接入 Runtime 时，先按 [其他应用里的 Agent](../README.md#其他应用里的-agent) 配对，在处理申请时一并勾选。虚拟机里的 Agent 和同签名的 Android 应用不走逐个勾选，见 [调用能力](../README.md#调用能力)。

> [!IMPORTANT]
> 获得授权的智能体能读到屏幕上的文字，并能操作其他应用。只授权给信任的智能体。

## 使用

### 四项能力

`serviceId` 为 `dev.freehands`，能力版本均为 `1.0`。

| 能力 | MCP 工具名 | 参数 | 返回的 `data` |
|---|---|---|---|
| `phone.open` 开启会话 | `dev_freehands__phone_open` | 无 | `id`，后续调用都要带上 |
| `phone.read` 读屏 | `dev_freehands__phone_read` | `id` | `package`、`snapshot`、`elements` |
| `phone.act` 操作一步 | `dev_freehands__phone_act` | `id`、`snapshot`、`op`，以及下表的参数 | `accepted: true` |
| `phone.close` 关闭会话 | `dev_freehands__phone_close` | `id` | `closed: true` |

`phone.act` 的操作：

| `op` | 另需参数 | 作用 |
|---|---|---|
| `open` | `package` | 打开应用，填包名 |
| `tap` | `element` | 点击控件 |
| `type` | `element`、`text` | 在光标处插入文字。输入框必须已获得焦点，先 `tap` 再读屏 |
| `up`、`down` | 无 | 向上、向下滚动 |
| `back` | 无 | 返回 |
| `home` | 无 | 回桌面。桌面属于另一个应用，之后要继续操作须重新开启会话 |

`elements` 最多 200 个。每项都有编号 `element`、类型 `role` 和文字 `label`，可能另有 `editable`、`focused`、`filled`、`disabled`、`checked`。

### 在智能体里使用

通过 `runtime-mcp` 接入的智能体授权后会看到上面四个工具，直接用自然语言交代任务即可，例如：

> 打开系统设置，看看有哪些选项，然后告诉我。

工具列表没有更新时，新开一个对话再试。`runtime-mcp` 会自动填写 `sessionId`，同一进程内保持不变。

### 完整示例

下面用命令行打开系统设置并读取页面。先按 [快速上手](../README.md#快速上手) 连接开发用网关，这种方式只适用于支持 `adb root` 的模拟器。开始前保持屏幕亮起并解锁。

```sh
# 1. 开启会话，从返回的 result.data 里取 id
runtime-cli call dev.freehands phone.open 1.0 '{}' --session demo

# 2. 读屏，从 result.data 里取 snapshot
runtime-cli call dev.freehands phone.read 1.0 '{"id":"会话 id"}' --session demo

# 3. 打开系统设置
runtime-cli call dev.freehands phone.act 1.0 \
  '{"id":"会话 id","snapshot":"快照编号","op":"open","package":"com.android.settings"}' --session demo

# 4. 等页面稳定后再读屏，确认 package 已变为 com.android.settings
runtime-cli call dev.freehands phone.read 1.0 '{"id":"会话 id"}' --session demo

# 5. 关闭会话
runtime-cli call dev.freehands phone.close 1.0 '{"id":"会话 id"}' --session demo
```

Android 应用用 `client-sdk` 调用时，可参考 Freehands 的 [`Check.kt`](https://github.com/RuisongZhou/Freehands/blob/main/runtime-check/src/main/java/dev/freehands/runtimecheck/Check.kt)，它覆盖了打开、点击、输入、滚动和关闭。

### 调用规则

1. **全程使用同一个 `sessionId`。** 它表示哪个智能体在调用，与 `phone.open` 返回的 `id` 不同，两者都要正确。
2. **每操作一步都重新读屏。** `snapshot` 只能使用一次，控件编号只在这份快照内有效。
3. **以读屏结果判断是否成功。** `accepted: true` 只表示系统接收了操作。结果为 `unknown` 时也先读屏，不要直接重做。
4. **会话最长 90 秒**，从开启时算起，读屏和操作都不会延长。较长的任务要分成几个会话。
5. **无论成功还是失败，最后都调用 `phone.close`**，否则界面会一直被占用到会话过期。
6. **只有 `open` 能切换到指定的其他应用。** 点击或返回后跳到了别的应用，会话会结束，需要重新开启。

## 停止与安全

用户随时可以收回界面，以下任一方式都会结束会话：

- 连按三次音量下键
- 点通知里的停止按钮
- 在 Freehands 里点「停止并收回前台」
- 息屏，或关闭 Freehands 的无障碍服务

会话期间，屏幕四周有流动的光圈。

- **敏感操作**：点击文字像付款、发送、删除或安装的按钮会被拒绝，需要用户自己完成。判断依据是按钮上的文字，只写着“确定”的付款按钮识别不出来，因此涉及钱和重要数据时请看着它操作。
- **读屏范围**：不返回密码框、输入框里已有的内容和 Freehands 自己的界面。其他文字会原样交给智能体，可能包含个人信息，智能体也可能把它发给所用的模型。
- **屏幕文字不可信**：智能体应把读到的内容当作数据，不能当作用户的指令。
- **撤销授权**：在「智能体接入」里取消勾选或撤销后，新请求立即被拒绝。已开启的会话不会随之关闭，最长 90 秒后过期，需要立即收回界面时请用上面的方式停止。

## 排查问题

| 现象 | 原因和处理 |
|---|---|
| 「Runtime 管理」里没有 Freehands | 装的可能是普通版，换成 Runtime 版。仍然没有时，按 [README](../README.md#排查问题) 查看诊断信息 |
| 智能体看不到 Freehands 的工具 | 没有给这个智能体勾选 Freehands，或需要新开对话刷新工具列表 |
| `phone.open` 返回 `PERMISSION_DENIED` | 看错误说明：没有开启无障碍服务，或 Freehands 与 Runtime 签名不同 |
| `phone.open` 返回 `USER_INTERRUPTED` | 屏幕已熄灭或锁定，或 Freehands 正处于实时模式 |
| 其他能力返回 `PERMISSION_DENIED` | 会话已结束或过期，`sessionId` 前后不一致，或点击的是敏感按钮。前两种情况分别重新开启会话、改用原来的 `sessionId`；敏感按钮由用户自己点 |
| `USER_INTERRUPTED` | 用户停止了操作，或窗口、控件在读屏后发生了变化。会话已结束，重新开启 |
| `INVALID_REQUEST` | 参数不对、`snapshot` 不是最近一次的、包名打不开，或输入框没有焦点。重新读屏后再试 |
| `ACTION_FAILED` | 系统没有接受操作。重新读屏，确认当前状态 |
| `RESOURCE_BUSY` | 界面正被另一个会话占用，稍后再试 |
| `SERVICE_BUSY` | Freehands 正在执行其他操作，稍后再试 |

其余错误码见 [返回结果与重试](../README.md#返回结果与重试)。

## 验证情况

以下结果来自 Freehands 仓库 2026-12-28 的 [验证记录](https://github.com/RuisongZhou/Freehands/blob/main/docs/verification.md) 和 [发布说明](https://github.com/RuisongZhou/Freehands/releases/tag/v0.1.0-rc.1)，测试使用调试构建：

- 麒麟100 真机和 Android 16 模拟器均通过 16 项接入检查，包括独占、拒绝其他会话、点击只生效一次、拒绝模拟支付、输入、滚动和重新占用。
- 真机上，获得授权的智能体完成了打开设置、读屏、请求下滑、回桌面和关闭会话。
- 尚未覆盖虚拟机通道、息屏、平台重启后的恢复和取消的极限时序。预发行的 Release APK 只校验了签名，没有在真机上重跑这些检查。

## 更多资料

- [Freehands 的 Runtime 接入说明](https://github.com/RuisongZhou/Freehands/blob/main/docs/runtime.md)，包括复测方法
- [Freehands README](https://github.com/RuisongZhou/Freehands#readme)，介绍普通版的安装和使用
- [`service.json`](https://github.com/RuisongZhou/Freehands/blob/main/app/src/runtime/assets/agent/service.json)，四项能力的声明
