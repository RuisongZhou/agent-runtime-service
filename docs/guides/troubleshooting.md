# 排查问题

开发 Service 时接入失败，先查[安装和试调](develop-service.md#安装和试调)里的表。Freehands 的问题见[它的说明](https://github.com/RuisongZhou/Freehands/blob/main/docs/runtime.md#常见问题)。

其他情况先看 Runtime 的诊断信息，其中列出了已发现的 Service、被拒绝的 Service 及原因，以及最近的事件：

```sh
adb shell dumpsys activity service com.kylinos.ai.capability/.android.RuntimeService
```

| 现象 | 检查 |
|---|---|
| Service 没有出现在 `discover` 里 | 先在「Runtime 管理」检查应用是否待允许、已停用或提示“标识已被占用”，再核对智能体勾选。诊断信息中的 `isolated` 还会列出描述符错误、Runtime 或应用的 SDK 太旧、缺少 `BIND_CAPABILITY_SERVICE` 权限等原因 |
| 刚装好就调用，返回 `CAPABILITY_UNAVAILABLE` | 能力列表还没更新。等收到目录变更通知，或执行 `runtime-cli discover --refresh` 后再试 |
| 应用一直没有连上 | 在「Runtime 管理」里检查有没有它的申请。看 `onAccessPending` 和 `onRefused` 收到了哪个，按[授权状态](call-from-android.md#授权状态)处理。使用共享 UID 或多个签名证书的应用无法接入 |
| `runtime-cli` 退出码为 2 | 检查 `host-gateway` 或 `guest-bridge` 是否在运行，以及 `RUNTIME_ENDPOINT` 是否正确 |
| 虚拟机里返回 `ACCESS_PENDING` | 用户还没有允许这台虚拟机。用 `runtime-cli info` 查看配对码，在「Runtime 管理」里处理申请 |
| 虚拟机连不上 Runtime，`guest-bridge` 日志是 `Connection refused` | Runtime 没有运行，或者没有监听 [`guest_address`](deploy.md#经-tcp-连接) |
| 日志是 `there is no default gateway yet` | 虚拟机没有启用网络，或者还没有取得地址 |
| 日志是 `could not prove that it is the Runtime` | 其他应用占用了端口。用 `adb shell ss -ltnp` 找出它（需要 root），停用后 Runtime 会自动恢复监听 |
| 日志是 `the Runtime no longer knows this machine` | Runtime 的数据被清除过。删除虚拟机里的口令文件，重启 `guest-bridge` 后重新申请 |
| 虚拟机唤醒后，休眠前的调用返回 `CONNECTION_LOST` | 正常。休眠超过 15 秒就按离线处理，见[虚拟机里的 Agent](connect-agent.md#虚拟机里的-agent) |
| 其他应用里的 Agent 一直连不上 Runtime | 确认 Runtime 正在运行，而且是开放了 `guest_gateway_socket` 的调试版 |
| Agent 提示系统策略禁止连接 | SELinux 拒绝了应用之间的连接，`adb shell dmesg` 里有 `denied { connectto }`。需要在系统策略里放行 |
| `IGuestChannels.attach` 抛出 `DeadObjectException` | 从 Android 17 起，SELinux 不允许另一个应用使用这条 vsock，`adb shell dmesg` 里有 `tclass=vsock_socket`。改为[由应用转发](deploy.md#经-vsock-连接) |
| Agent 提示口令不被接受 | 口令文件是从另一个应用复制来的。删除后重新申请 |
| Agent 已被允许，工具列表却没有更新 | 有些 Agent 只在新对话里读取工具列表，新开一个对话再试 |
| 一直返回 `RESOURCE_UNCONFIRMED` | 诊断信息中会列出占用界面的 Service。它的进程仍在运行但没有响应时，结束该进程或重启设备 |
