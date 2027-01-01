# 管理接口

「Runtime 管理」通过两个 Binder 接口与 Runtime 通信：一个提交授权决定，一个只读取诊断信息。两者都不对普通应用开放，所需权限见[部署](../guides/deploy.md#权限与签名)。

## 授权管理接口

界面绑定组件 `com.kylinos.ai.capability/.android.AgentAccessService`，通过 [IAgentAccess](../../contract/src/main/aidl/com/kylinos/ai/capability/api/IAgentAccess.aidl) 读取快照和提交决定。它与诊断接口分开，每次调用都检查 `MANAGE_AGENTS`，不能从套接字调用。授权和撤销记录保存在 Runtime 的私有目录，重启和更新后仍然有效，存储规则见[设计文档 §19.3](../design/runtime-service.md#193-允许记录与服务归属)。

### 读取快照

`getSnapshot()` 返回管理快照。长度不超过 65,536 个 UTF-16 代码单元时，直接返回完整 JSON。超过时返回含随机令牌 `snapshotToken` 和总长度 `length` 的 JSON 对象，管理页通过 `String snapshotPart(String token, int offset)` 分段读取。每次读取都检查 `MANAGE_AGENTS` 权限，令牌仅用于区分快照。

- 从 `offset = 0` 开始，后续偏移量等于已收到的 UTF-16 代码单元数。每段长 65,536，末段取剩余部分。管理页只拼接同一令牌的内容，收齐并核对总长度后才解析。
- Runtime 在内存中最多同时保留 4 份大快照，单份上限为 8,388,608 个 UTF-16 代码单元，合计上限为 16,777,216。各份独立保存，读取末段后立即释放，未读完的从创建起 15 秒后失效。达到上限时拒绝新的大快照，已有读取不受影响。
- 超限、读取失败、令牌失效或偏移量越界时返回空串。管理页遇到空串、长度异常或连接中断时丢弃本次结果，下次刷新从 `getSnapshot()` 重新开始。权限不足仍抛出 `SecurityException`。

管理页只接受 `schemaVersion` 为数字 `3` 的完整快照。版本缺失、类型错误或版本不匹配时，管理页丢弃快照，不展示其中的接入信息，也不允许提交决定。请[同步更新 Runtime 和管理应用](../guides/runtime-console.md#安装和更新)。

`requests[]` 和 `agents[]` 里的 `uid` 为 `-1` 时表示虚拟机，它在宿主上没有 UID。`unsaved` 为 `true` 表示有撤销已经生效，但还没有写入存储。与 Service 准入有关的字段如下：

| 字段 | 含义 |
|---|---|
| `serviceRevision` | 字符串。打开确认页时记下，提交 `decideService` 或 `editAgent` 时原样传回，不能用后台刷新后的值替换 |
| `serviceError` | 无错误时为空。`full` 表示记录已满，`failed` 表示保存失败，`corrupt` 表示记录损坏或版本不明 |
| `serviceApps[]` | 每个应用含 `packageName`、整数 `uid`（已卸载为 `-1`）、`certificate`、`name`、`state`、布尔值 `automatic` 和 `services`。状态分别为 `pending`、`enabled`、`disabled`、`missing` |
| `serviceApps[].services[]` | 静态声明，含 `id`、`name`、可选的 `description`、字符串数组 `capabilities` 和布尔值 `occupied`。占用提示只针对相应 Service |
| `appRequests[]` | 等待处理的应用申请，含 `id`、`name`、`uid`、`packageName` 和 `certificate`，没有配对码。允许时用 `editAgent` 的 `trust`，拒绝时用 `deny`，配对码传空串。 |
| `supportsPicker` | 能否在应用申请之前手动添加受信应用。正式版 Runtime 看不到尚未连接的应用，因此为 `false` |
| 顶层 `services[]` | 只列已启用、可路由的 Service，每项另带 `packageName` 和 `certificate`，供智能体授权时核对 |

### 提交决定

```aidl
String decideService(String revision, String action, String packageName, int uid, String certificate, in String[] agentIds);
String editAgent(String revision, String action, String id, String code, int uid, String certificate, in String[] serviceIds);
```

- `decideService` 的 `action` 为 `allow`、`disable`、`enable` 或 `remove`。仅 `allow` 可以传入要追加勾选的 `agentIds`，其余传空数组。
- `editAgent` 的 `action` 为 `allow`、`change` 或 `trust`，`id` 依次为申请编号、智能体编号或应用包名。仅 `allow` 传配对码 `code`，仅 `trust` 传应用的 `uid` 和 `certificate`。不用的字符串传空串，UID 传 `-1`。`serviceIds` 为勾选的服务。
- 拒绝申请用 `deny`，撤销和恢复接入用 `revoke` 和 `restore`，移出受信名单用 `removeTrust`。
- 接口里还保留着旧方法 `allow`、`change` 和 `trust`，一律返回 `gone`，请改用 `editAgent`。
- 返回值有 `done`（成功）、`gone`（决定已失效）、`failed`（保存失败）、`full`（已达上限）、`invalid`（选择无效）、`occupied`（标识已被占用）和 `partial`（应用已允许，智能体勾选未保存）。

提交时 Runtime 会重新核对 `revision` 和应用身份，规则见[设计文档 §19.2](../design/runtime-service.md#192-管理接口)。返回 `gone` 时先刷新快照，再由用户重新核对。

## 诊断接口

界面显式绑定 `com.kylinos.ai.capability/.android.RuntimeDiagnosticsService`，**不使用 `BIND_AUTO_CREATE`**。Runtime 初始化核心后自行在进程内绑定这个组件。组件和每次 Binder 调用均检查诊断权限。读取不发起业务连接、不刷新目录、不探测健康，也不会启动未运行的 Runtime。未安装、未运行、断连、无权限和版本不兼容分别提示，窗口可见时自动重试。

独立的 [IRuntimeDiagnostics](../../contract/src/main/aidl/com/kylinos/ai/capability/api/IRuntimeDiagnostics.aidl) 提供 `getSnapshot(1)`，返回 JSON 字符串，不支持的版本返回 `null`。版本 1 要求 `schemaVersion` 和 `instanceId`，允许增加可选字段，读取端忽略未知字段。破坏性变更需新增版本并保留原版本实现。缺少诊断组件时，管理页提示不兼容，不回退到业务接口。

快照中的 `services`、`issues`、`calls`、`connections`、`systemUi`、`guests` 和 `events` 分别从内存读取。各项监控数据的来源和限制见[运行观测](../design/runtime-service.md#18-运行观测)。各部分可能相差一个状态变化。数组超出 Binder 预算时按整条省略，用同名加 `Omitted` 的字段给出省略数。接口不包含请求和结果正文、会话内容、幂等键或异常堆栈。此接口只用于 Android Binder，不改变 Guest 线协议。

`getLog(after)` 返回序号大于 `after` 的日志，从 `0` 开始读。返回的 JSON 含 `instanceId`、`more` 和 `entries`，每条日志有 `sequence`、`time`、`kind` 和 `fields`。`more` 为 `true` 时，用最后一条的 `sequence` 接着读。`instanceId` 变了表示 Runtime 已重启，序号重新计算，要从 `0` 读起。序号不连续表示中间的日志已被覆盖。日志遵守与快照相同的权限和内容限制。没有这个方法的旧 Runtime 返回 `null`。
