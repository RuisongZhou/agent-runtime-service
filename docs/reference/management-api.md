# 管理接口

「Runtime 管理」通过两个 Binder 接口与 Runtime 通信：一个提交授权决定，一个只读取诊断信息。两者都不对普通应用开放，所需权限见[部署](../guides/deploy.md#权限与签名)。

## 授权管理接口

界面通过 [IAgentAccess](../../contract/src/main/aidl/com/kylinos/ai/capability/api/IAgentAccess.aidl) 读取 v3 快照和提交决定，绑定的组件是 `com.kylinos.ai.capability/.android.AgentAccessService`。它与诊断接口分开，每次调用都检查 `MANAGE_AGENTS`，不能从套接字调用。智能体授权和撤销记录保存在 Runtime 的私有目录，重启和更新后仍然有效。恢复只在保存成功后生效。Runtime 只读取 v4 格式的 `agents.json`。文件损坏或版本不符时，Runtime 不授予访问权限，也不覆盖原文件。快照里的 `unsaved` 表示有撤销还没有写入存储。详见[管理接口和存储规则](../design/runtime-service.md#192-管理接口)。

## 诊断接口

界面显式绑定 `com.kylinos.ai.capability/.android.RuntimeDiagnosticsService`，**不使用 `BIND_AUTO_CREATE`**。Runtime 初始化核心后自行在进程内绑定这个组件。组件和每次 Binder 调用均检查诊断权限。读取不发起业务连接、不刷新目录、不探测健康，也不会启动未运行的 Runtime。未安装、未运行、断连、无权限和版本不兼容分别提示，窗口可见时自动重试。

独立的 [IRuntimeDiagnostics](../../contract/src/main/aidl/com/kylinos/ai/capability/api/IRuntimeDiagnostics.aidl) 提供 `getSnapshot(1)`，返回 JSON 字符串，不支持的版本返回 `null`。版本 1 要求 `schemaVersion` 和 `instanceId`，允许增加可选字段，读取端忽略未知字段。破坏性变更需新增版本并保留原版本实现。缺少诊断组件时，管理页提示不兼容，不回退到业务接口。

快照中的 `services`、`issues`、`calls`、`connections`、`systemUi`、`guests` 和 `events` 分别从内存读取。各项监控数据的来源和限制见[运行观测](../design/runtime-service.md#18-运行观测)。各部分可能相差一个状态变化。数组超出 Binder 预算时按整条省略，用同名加 `Omitted` 的字段给出省略数。接口不包含请求和结果正文、会话内容、幂等键或异常堆栈。此接口只用于 Android Binder，不改变 Guest 线协议。

`getLog(after)` 返回序号大于 `after` 的日志，从 `0` 开始读。返回的 JSON 含 `instanceId`、`more` 和 `entries`，每条日志有 `sequence`、`time`、`kind` 和 `fields`。`more` 为 `true` 时，用最后一条的 `sequence` 接着读。`instanceId` 变了表示 Runtime 已重启，序号重新计算，要从 `0` 读起。序号不连续表示中间的日志已被覆盖。日志遵守与快照相同的权限和内容限制。没有这个方法的旧 Runtime 返回 `null`。
