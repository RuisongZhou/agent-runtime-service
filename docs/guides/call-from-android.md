# 在 Android 应用里调用能力

应用引入 `client-sdk` 后，就能经 Runtime 调用设备上各个 Service 的能力。它们与 Agent 使用的是同一套能力，不用另写接口。

## 引入 SDK

按[添加依赖](develop-service.md#添加依赖)引入 `com.kylinos.ai.capability:client-sdk:1.0.0-alpha.2`。同一个应用可以同时使用 `client-sdk` 和 `service-sdk`。

## 获得授权

与 Runtime 同签名的应用和系统特权应用自动获得 `ACCESS_RUNTIME` 权限，可以直接使用全部已启用的服务。其他应用要经用户允许：

1. 第一次连接时，SDK 自动提交申请并回调 `onAccessPending`。这时应提示用户打开「Runtime 管理」处理。
2. 用户核对应用、勾选服务并允许后，SDK 自动连上，不用重启应用。
3. 用户拒绝或撤销后，应用会收到 `onRefused`。此时不要自动重新申请，放一个按钮，等用户点击后再调用 `requestAccess()`。如果是撤销，用户还要先在「Runtime 管理」里恢复接入。

```kotlin
val client = RuntimeClient(context, "记事本", object : RuntimeClient.Listener {
    override fun onConnected(welcome: Welcome) = show("可以使用")
    override fun onAccessPending() = show("请打开「Runtime 管理」，允许本应用使用记事")
    override fun onRefused(error: Exception) = show("无法使用：${error.message}")
})
```

这些回调不一定在主线程上，更新界面前要切换线程。整个进程共用一个客户端就够了，用完调用 `client.close()`。

### 授权状态

| 发生的事 | 应用收到 | 怎么恢复 |
|---|---|---|
| 用户拒绝，或 5 分钟内没有处理 | `onRefused` | 用户要求时调用 `requestAccess()` |
| 用户撤销接入 | 正在执行的调用完成后断开，然后 `onRefused` | 用户先在「Runtime 管理」点「恢复接入」，应用再调用 `requestAccess()` 或重新创建客户端 |
| 用户移出名单 | 同上 | 调用 `requestAccess()` |
| 用户改了勾选的服务 | `onCatalogChanged`，取消的服务返回 `CAPABILITY_UNAVAILABLE` | 由用户重新勾选 |
| 用同一证书更新，或重启 | 自动重连 | 不需要处理 |
| 换了签名证书 | 视为另一个应用，重新申请 | 用户先移出旧记录，再允许 |

每个应用 10 分钟内最多申请 6 次。授权属于整个应用，应用里运行的 Agent 与它共用一条授权和 4 个连接名额。使用共享 UID 或多个签名证书的应用无法接入，Runtime 只接受与它在同一 Android 用户下的应用。

## 发起调用

创建客户端后可以马上调用，还没连上 Runtime 时，SDK 会在时限内自动等待：

```kotlin
val pending = client.call(
    serviceId = "com.example.notes",
    capabilityId = "search",
    version = "1.0",
    payload = buildJsonObject { put("query", "牛奶") },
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

四种状态的含义、重试规则和错误码见[返回结果与错误码](../reference/results-and-errors.md)。

- **连接**：断开后会自动重连，期间的新请求在时限内等待，已经发出的不会重发。用户还没有允许或已经拒绝时，请求立即失败，返回 `ACCESS_PENDING` 或 `PERMISSION_DENIED`。
- **超时**：`call` 不会阻塞当前线程，默认等 10 秒，用 `timeout` 修改，最长 10 分钟。更久的工作应由 Service 做成 `job`。
- **取消**：`client.cancel(pending.requestId, callContext)`，`CallContext` 要与原调用相同。是否真的停下，以原调用的最终结果为准。
- **订阅**：用 `client.listen(response.subscriptionRef!!, listener)` 接收事件。Runtime 重启后需要重新订阅。
- **Agent 会话**：应用代表某个 Agent 调用时，传入 `context = CallContext(sessionId = "agent-1")`，不同 Agent 用不同的 `sessionId`。普通应用不用传。

### 收发文件

参数标有 `x-file` 时，值填文件名，文件放在 `files` 里：

```kotlin
val pending = client.call(
    serviceId = "com.example.notes",
    capabilityId = "import",
    version = "1.0",
    payload = buildJsonObject { put("document", "报告.docx") },
    files = listOf(CallFile(File(cacheDir, "报告.docx"))),
)
```

用户选择的文件用 `CallFile(name, contentResolver.openFileDescriptor(uri, "r")!!)`，必须以只读方式打开。SDK 发送后会关闭它，重试时要重新创建。

Service 返回的文件在 `response.files` 里，在后台线程读取：

```kotlin
val file = response.files.single()
client.openFile(file).use { it.copyTo(output) }
```

文件只能由收到结果的客户端打开，10 分钟没有使用或连接断开后失效，需要保留时先存一份。`file.writable` 为 `true` 时可以直接修改原文件，用 `client.openFileDescriptor(file)` 取得描述符，按指定位置读写，用完关闭。

### 写入数据

`safe` 能力每次调用都要带幂等键。结果不明时用同一个键重试，不会重复写入：

```kotlin
fun add(text: String, key: String) = client.call(
    serviceId = "com.example.notes",
    capabilityId = "add",
    version = "1.0",
    payload = buildJsonObject { put("text", text) },
    idempotencyKey = key,
).result.thenAccept { response ->
    when (response.status) {
        CallStatus.OK -> show("已保存")
        CallStatus.UNKNOWN -> show("不确定是否已保存，请用同一个键重试")
        else -> show("没有保存：${response.error?.message}")
    }
}
```
