# 在 Android 应用里调用能力

应用引入 `client-sdk` 后，就能经 Runtime 调用设备上各个 Service 的能力。它们与 Agent 使用的是同一套能力，不用另写接口。

## 引入 SDK

按[添加依赖](develop-service.md#添加依赖)引入 `com.kylinos.ai.capability:client-sdk:1.0.0-alpha.2`。同一个应用可以同时使用 `client-sdk` 和 `service-sdk`。

## 获得授权

与 Runtime 同签名的应用和系统特权应用可以直接连接。**其他应用首次连接时会自动提交申请**，用户在「Runtime 管理」里核对应用、勾选服务并允许后，SDK 自动连接。等待、拒绝和撤销的处理见[应用怎么获得授权](develop-service.md#应用怎么获得授权)。

## 发起调用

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

四种状态的含义和重试规则见[返回结果与错误码](../reference/results-and-errors.md)。

- **连接**：断开后会自动重连，期间的新请求在时限内等待，已经发出的不会重发。用户还没有允许或已经拒绝时，请求立即失败，返回 `ACCESS_PENDING` 或 `PERMISSION_DENIED`。用完调用 `client.close()`。
- **超时**：默认 10 秒，最长 10 分钟。更久的工作应由 Service 做成 `job`。
- **取消**：`client.cancel(pending.requestId, callContext)`，`CallContext` 要与原调用相同。是否真的停下，以原调用的最终结果为准。
- **订阅**：用 `client.listen(response.subscriptionRef!!, listener)` 接收事件。Runtime 重启后需要重新订阅。
