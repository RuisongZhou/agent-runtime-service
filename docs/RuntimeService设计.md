# 麒麟100 · RuntimeService 设计

第一部分说明需求、架构、接口和运行语义，已确认的设计决策汇总在 §9。第二部分说明在 Android 与 AVF 上的实现方式、验证方法和待实机确认的事项，随第一部分的结论调整。

# 第一部分 · 设计方案

## 1. 需求与目标

麒麟100 的 Harness 运行在 AVF 虚拟机中，需要使用 Android 宿主上的记忆、搜索、界面操作和系统应用等能力。这些能力由不同的 Service 提供，种类会持续增加。RuntimeService 是宿主上的系统级能力管理与调用平台，为 Harness 和 Android 应用提供统一的发现与调用入口。

- **统一入口**。Guest 和 Android 本机调用方通过同一平台发现和调用能力。请求、结果、进度、取消和事件都由 RuntimeService 转发。
- **动态扩展**。新增、移除或兼容升级 Service 时，RuntimeService 无需修改代码、重新编译、重装或手动重启。没有任何 Service 时平台也能正常启动，发现结果为空集合。
- **平台无业务状态**。平台持有目录、连接和在途调用，并在本地记录共享资源占用，供重启后核对。业务数据、任务和实际执行状态归各 Service 管理。
- **确定性操作下沉**。依赖宿主接口的连续操作尽量在 Android 侧完成。Harness 负责跨 Service 的选择和编排。
- **覆盖不同交互形态**。同一框架支持即时调用、长任务、持续会话、事件订阅和批量处理。

本文的范围是能力的发现与调用。Agent 会话由 Harness 管理，虚拟机的启动、停止和保活由系统管理，用户通过 App 向 Agent 提交任务的链路另行设计。平台只提供 Harness 操作 Android 所需的脚手架能力，模型推理和 Token 输出暂不经过平台。PhoneUseService 的内部设计另文说明。

## 2. 总体架构

### 2.1 分层与调用关系

~~~mermaid
flowchart LR
  subgraph Guest[AVF 虚拟机]
    H[Harness] --> F[CLI / SDK / MCP]
    F --> C[Runtime Client]
    C --> B[Guest Bridge]
  end
  subgraph Host[Android 宿主]
    A["Android APP（含其他 Service）/ 系统组件"] <-->|调用与事件| R[RuntimeService]
    D[已安装 Service 的能力声明] -->|安装后发现| R
    R <-->|ICapabilityService| M[MemoryService]
    R <-->|ICapabilityService| S[FusionSearch]
    R <-->|ICapabilityService| U[PhoneUseService]
    R <-->|ICapabilityService| N[相机 / 相册 / 日历 / 浏览器等]
    R <-->|ICapabilityService| O[后续新增的 Service]
  end
  B <-->|跨虚拟机调用与事件| R
~~~

Guest Bridge 内置在虚拟机镜像中，是 Guest 访问宿主的唯一出口。所有 Service 实现同一套接口，由 RuntimeService 直接绑定和调用。

### 2.2 职责与状态归属

| 组件 | 职责 | 持有的状态 |
|---|---|---|
| Harness | 管理 Agent 会话，规划和决策，选择能力与参数，编排跨 Service 流程，根据结果决定继续、修复或停止 | 会话、任务计划和检查点 |
| Guest Bridge | 为虚拟机内的 CLI、SDK 和 MCP 统一连接宿主，复用连接，转发请求和通知 | 可重建的连接，以及在途请求和订阅的归属 |
| RuntimeService | 准入、发现、路由、转发、限流、超时、取消、共享资源协调和运行观测 | 可重建的目录、连接和在途调用，以及 Service 准入、标识归属、智能体授权和资源占用记录 |
| MemoryService | 对话记忆的记录、检索和恢复 | 记忆记录与索引 |
| FusionSearch | 设备多源搜索和内容同步 | 同步进度与业务索引 |
| PhoneUseService | 提供界面操作能力，声明资源需求并报告占用状态 | 业务会话与实际执行状态 |

代码中各模块的输入、输出和不负责的事项见[模块边界](模块边界.md)。

### 2.3 边界原则

1. **平台只认识统一契约**。RuntimeService 不包含任何具体 Service 的业务类型、接口或固定名单。首批 Service 与后续新增的 Service 走同一条接入路径。
2. **决策在 Harness，执行在 Service**。目标选择、业务判断和跨 Service 流程由 Harness 掌握，平台不编排业务。
3. **业务状态归 Service**。任务编号、幂等判重、数据恢复和业务权限由各 Service 自己管理。
4. **控制与数据分离**。RuntimeService 在已有连接上统一转发调用、回执和事件。大文件通过受控引用传递。
5. **共享资源统一协调**。平台负责分配和回收占用。Service 负责使旧操作权失效，确保旧任务无法凭原占用继续操作。
6. **每个请求都有明确结局**。只要连接仍在，平台对收到的每个请求只答复一次，拒绝也要答复。请求结束后立即归还它占用的名额。规则见 §7.2。

## 3. 能力模型

一个 Service 聚合一组共享数据、权限、资源或生命周期的 Capability。Capability 是调用方可以发现和调用的最小单位，具有稳定的输入、输出和独立的执行边界，内部步骤可以共享进程、线程池和状态。

| 操作特征 | 放置位置 |
|---|---|
| 依赖 Android 接口或宿主数据，可由代码确定完成 | 宿主 Service |
| 需要连续多步执行，逐步调用会产生多次跨虚拟机往返 | 宿主 Service 的组合能力 |
| 需要模型参与，但输入输出契约稳定 | 宿主 Service，内部可调用模型 |
| 纯本地计算或 Linux 工具 | Guest |
| 目标选择、业务决策和跨 Service 流程 | Harness |

例如，批量导入能力可以在宿主内完成校验、写入和结果汇总。部分条目失败时，Service 返回逐项结果，Harness 据此决定如何处理失败项。

## 4. Service 扩展机制

### 4.1 接入方式

Runtime 从已安装的 APK 发现 Service。安装包需要满足两项要求。

- **提供能力声明**。随 APK 发布 JSON 描述符和 JSON Schema，声明 Service 及能力标识、版本、输入输出、执行模式、共享资源需求、重试规则和取消支持。
- **实现统一 Service 接口**。所有 Service 实现 §5.2 的基础接口。使用共享资源的 Service 还需支持占用核对与释放通知。

平台从 APK 读取能力声明，Service 无需先启动或调用注册接口。只有通过校验、获准启用且拥有相应 `serviceId` 的 Service 才进入调用目录。平台重启后根据安装情况和本地记录重建目录。共享资源占用按 §14.3 核对。

### 4.2 从安装到可用

~~~mermaid
sequenceDiagram
  participant S as 新 Service（以 OCR 为例）
  participant R as RuntimeService
  participant H as Harness
  participant U as 用户（Runtime 管理）
  R->>R: 从已安装的 APK 读取并校验声明
  opt 需要用户允许
    R-->>U: 展示应用、签名和能力
    U->>R: 允许该应用提供服务
  end
  R->>R: 核对身份和标识归属，启用后更新目录
  R-->>H: 通知目录变化
  H->>R: discover
  R-->>H: OCR 能力与输入输出格式
  H->>R: call(ocr, text.recognize)
  R->>S: 按需绑定，核对实际能力
  R->>S: invoke
  S-->>R: 识别结果
  R-->>H: 返回结果
~~~

客户端不支持通知时，在重连、主动刷新或能力不可用时重新发现。

### 4.3 变化时的行为

| 变化 | 平台行为 |
|---|---|
| 首次安装 | 与 Runtime 同签名或符合 §19 配置信任条件的应用自动启用。其他应用列为“待允许”，Runtime 不启动、不绑定其 Service，智能体也看不到 |
| 允许 | 按包名和当前签名证书允许该应用中的全部 Service。可同时给选中的智能体勾选该包内全部可用 Service，默认不选任何智能体 |
| 同包同证书更新或改显示名 | 沿用允许或停用状态及原勾选。已启用的 Service 新增能力随目录刷新直接可用 |
| 停用与重新启用 | 停用后不再派发新调用，已派发的可以完成。重新启用后保留原勾选，订阅须重建 |
| 卸载与重装 | 卸载后移出目录，保留准入决定、标识归属和勾选。同包同证书装回后恢复原状态 |
| 更换签名证书（含密钥轮换） | 原勾选作废，重新待允许。用户允许后，同包名的新证书可接替旧标识，无需先移除旧记录 |
| 改包名 | 视为另一个应用，即使用同一证书也不能继承原应用的标识和勾选 |
| 移除记录 | 清除该应用的允许记录及所有智能体对它的勾选，释放标识 |
| Service 异常退出 | 保留目录条目，重新绑定时复核契约。涉及独占资源时按 §14.3 核对，其他资源的调用照常处理 |
| 声明错误、标识已被占用或没有共同的接口版本 | 说明原因，拒绝启用相应 Service，已有服务不受影响 |
| 某项能力用到了当前 Runtime 不认识的取值 | 只停用这一项能力并说明原因，同一 Service 的其他能力照常使用 |

### 4.4 版本规则

**承诺。** 用 SDK 1.x 构建的应用，可以在 1.0 起的所有 Runtime 上使用，开发者只需要关心 SDK 版本。Runtime 更新后，旧应用不用重新构建。本节规则从 1.0 正式版起生效，此前的测试版之间互不兼容。

Runtime、Service 和调用方各自更新，不比较发布版本号，只看双方支持的**接口版本**。接口版本是从 1 开始的整数，有两套，分别管理：

| 接口 | 使用双方 | 对方支持的范围从哪里得知 |
|---|---|---|
| 服务接口（SPI） | Runtime 和 Service | `service-sdk` 写入应用 Manifest，Runtime 不启动 Service 即可读取 |
| 客户端协议 | Runtime 和应用、Guest Bridge、接入程序 | 客户端建立连接时在 `hello` 中列出 |

**协商。** 双方各支持一个连续的范围，使用共同支持的最高版本。

| 情况 | 结果 |
|---|---|
| SDK 比 Runtime 新，范围有交集 | 使用 Runtime 支持的最高版本，原有功能照常使用 |
| SDK 比 Runtime 旧 | 使用 SDK 支持的最高版本，Runtime 按旧版本提供服务 |
| SDK 的最低版本高于 Runtime 的最高版本 | 拒绝并返回 `RUNTIME_OUTDATED`，提示更新 Runtime |
| SDK 的最高版本低于 Runtime 的最低版本，或没有声明版本 | 拒绝。Service 标为 `SERVICE_OUTDATED`，客户端收到 `UNSUPPORTED_PROTOCOL`。Runtime 一直支持版本 1，因此正式版 SDK 不会遇到 |

**版本范围的变化**

1. Runtime 的最低版本始终是 1，不停止支持已发布的接口版本。
2. SDK 1.x 的最低版本始终是 1。只有升级 SDK 主版本时才能提高。
3. 新增内容需要对方配合时，最高版本加 1。只修复问题、不改接口的版本保持不变。
4. Runtime 先发布支持新版本的更新，SDK 再发布使用它的功能。

**接口只加不改**

- AIDL 的方法和 Parcelable 字段只在末尾追加，不删除、不改类型、不调整顺序。调用对方可能没有的方法前，先检查协商出的版本。
- Action、权限、组件名、元数据名、错误码和 JSON 字段的名称与含义保持不变。`status` 不再增加新值，新的失败原因用新错误码表示。
- 大小上限只能放宽，且只对协商到新版本的一方生效。
- `contractDigest` 的计算方法不变。Service 用自带的 SDK 计算，Runtime 用自己的实现核对，算法不同会使能力停用。

**新功能不能悄悄失效**

- **调用方**：SDK 在新功能的入口检查协商出的版本。不支持时，这次调用返回 `RUNTIME_OUTDATED` 和 `not_started`，其他调用不受影响。
- **Service**：Runtime 绑定后通过 `setRuntimeCallbacks` 告知协商出的版本，SDK 据此决定能否使用新功能。
- **描述符**：旧 Runtime 忽略不认识的字段。因此可以忽略的内容用新字段表示，不能忽略的内容用已有字段的新取值表示。旧 Runtime 遇到不认识的取值时只停用那一项能力。应用的 SDK 比 Runtime 新时，原因标为 `RUNTIME_OUTDATED`，否则按描述符错误处理。

**发布前的检查**

- **接口快照**：保存已发布的 AIDL、协议样例和 SDK 公开接口，CI 发现删改即失败。
- **新旧组合**：保留每个正式版的 Runtime、测试 Service 和测试应用，与新版交叉测试。至少覆盖“新 SDK 配 1.0 Runtime”和“1.0 SDK 配新 Runtime”。
- **升级**：新 Runtime 能读取 1.0 起保存的授权、准入和占用记录，用户不需要重新授权。

单项能力的版本由 Service 自行管理，见 §11.2。

### 4.5 Service 设计约束

开发步骤和接口写法见 [Service 开发指南](Service开发指南.md)。新 Service 在设计时逐条确认下列约束，评审时按编号核对。“必须”是接入条件，“应当”允许例外，但要写明理由。标有 SDK 的部分已由 Service SDK 实现，直接实现 `ICapabilityService` 时须自行完成。每条约束对应的故障现象和测试方法见 [Service 开发自查表](Service开发自查表.md)，末列为其条目编号。

**声明与受理**

| 编号 | 约束 | 原因 | 自查 |
|---|---|---|---|
| C1 | 必须如实声明 `retryPolicy`、`cancellable` 和 `exclusiveResource`。 | 平台只按声明处理。未声明 `cancellable: true` 时，对在途调用的取消在派发后不会送达。任务和订阅的取消不受此项限制 | 2、9、24 |
| C2 | 必须在 `invoke` 返回前登记调用，再交给工作线程。取消走独立线程，不排在业务任务之后。（SDK） | 平台保证先送达调用、再送达它的取消。登记晚了，取消会找不到目标 | 1 |
| C3 | 必须限制并发和排队数量，放不下时立即返回 `SERVICE_BUSY` 和 `not_started`。（SDK 默认 8 个工作线程、32 个排队位置） | 平台不替 Service 排队，也不重放请求 | 23 |

**执行与取消**

| 编号 | 约束 | 原因 | 自查 |
|---|---|---|---|
| C4 | 必须在开始执行时和每次产生副作用前，检查是否已取消、是否已过截止时间。用 `onCancel` 注册的动作必须快速返回。 | 调用可能在 Service 内排队。SDK 收到取消时设置标记并执行 `onCancel` 动作，注册时已取消的会立即执行。SDK 不检查截止时间，已取消的调用仍会进入 `onInvoke` | 2、12 |
| C5 | 受理时检查过的条件，如业务权限、前台应用和对象版本，必须在执行和提交前复核是否变化过。 | 条件可能失效后又恢复，只看当前值发现不了 | 3、4、5 |
| C6 | 声明了独占资源的能力，必须在 `lease.use` 内执行每一步资源操作，并在退出 `use` 之后再释放占用或答复调用。报告占用释放前，确保旧任务不能继续操作。 | 超时、断连和取消受理都不代表操作已停止，见 §7.3。释放和答复会等待正在执行的 `use`，在 `use` 内调用会使线程自锁 | 24 |

**答复与重试**

| 编号 | 约束 | 原因 | 自查 |
|---|---|---|---|
| C7 | 每次调用必须答复一次，且只答复一次，包括被取消和出现异常的调用。（SDK 保证不重复答复，`onInvoke` 抛出异常时代为答复） | 没有答复的调用会一直占用名额，到截止时间才以 `unknown` 结束 | 23 |
| C8 | 必须如实报告执行影响。只有确认没有副作用才报 `not_started`，做了一部分报 `partial`，已经做完但无法正常答复（如结果过大）报 `executed`，不确定就省略。 | 调用方据此决定能否重做 | 10 |
| C9 | `safe` 能力必须把幂等键和业务结果放在同一事务中保存，并按调用方判重。 | 回执可能丢失，调用方会用原键重提 | 9 |
| C10 | 长任务必须先持久化，再答复 `accepted`。任务和业务会话结束时必须向 SDK 报告，不使用 SDK 时在 `getHealth` 中如实填写 `activeWork`。 | 答复之后进程随时可能退出。平台依据报告判断能否断开连接，见 §7.5。漏报结束会让进程多保留一段时间，漏报开始会让任务中途被冻结 | 11 |

**断开、撤权与长期工作**

| 编号 | 约束 | 原因 | 自查 |
|---|---|---|---|
| C11 | 不得依赖平台通知来结束工作。长任务必须有最长运行时间，涉及隐私或界面操作的，应当让用户能直接停止。 | 调用方断开或被撤权时，平台不会取消已派发的调用，也不会通知 Service 停止长任务 | 14 |
| C12 | 订阅结束、建立失败或对方离开时，必须停止数据源。应当提供读取当前状态的能力。 | 事件可能丢失，断开后也不会补发 | 6、7、8 |
| C13 | 必须按 `callerId` 校验任务、会话、订阅和引用的归属。`sessionId` 和 `projectId` 以及来源显示信息不能作为权限依据。 | 名称会变，也可能重名。智能体恢复接入或重新配对后 `callerId` 会变化 | 13 |

**进程、存储与资源**

| 编号 | 约束 | 原因 | 自查 |
|---|---|---|---|
| C14 | 必须能在进程随时被杀后恢复。重要状态写入磁盘，多步操作可以继续或撤回，写入失败如实返回。 | 平台空闲后会断开连接，系统会停止后台应用。下次调用时重新绑定 | 17、18、19、21 |
| C15 | `describe`、`getHealth` 和 `getResourceHolds` 必须只读内存。初始化应当快速完成，失败后自动重试。 | 首次绑定和这些方法都有时限，超时后该 Service 会被视为不可用 | 20、22 |
| C16 | 同一对象最多登记一个重试或唤醒，触发时先确认还有工作。请求结束后立即释放队列位置、计时器和回调。 | 残留的重试和名额会在满负荷时挤掉正常请求 | 23、30 |

**业务授权**

| 编号 | 约束 | 原因 | 自查 |
|---|---|---|---|
| C17 | Service 必须按调用方校验可访问的对象和允许的操作，不能凭接入授权放开全部业务权限。 | Runtime 只决定智能体能用哪些 Service，业务权限由 Service 管理，见 §19 | 3、13 |

## 5. 接口设计

### 5.1 对上接口：客户端到平台

| 接口 | 用途 | 主要输入 | 主要输出 |
|---|---|---|---|
| discover | 查询可用能力 | 过滤条件，摘要或详情 | 能力列表、版本、输入输出格式、目录版本 |
| call | 调用一项能力 | Service、能力、能力版本、业务参数、可选幂等键 | 业务结果、JobRef 或其他引用 |
| getHealth | 查询 Service 状态 | Service | 绑定与连接状态、业务健康 |
| cancel | 取消在途调用或任务 | targetRequestId 或 jobRef，二选一 | 取消是否受理 |

任务查询、关闭会话和退订等操作由 Service 声明为普通能力，通过 call 访问，对上接口保持四项不变。

Agent 和 Android 应用使用同一套能力，Service 不为两者分别实现 SPI。会操作界面的功能都应做成能力，经 Runtime 调用，否则会绕过 §7.3 的占用协调。

### 5.2 对下接口：平台到 Service

| 接口 | 用途 |
|---|---|
| describe | 返回当前实际能力，供绑定时与静态声明核对 |
| invoke | 执行一次调用，通过回调报告进度、完成或错误 |
| cancel | 取消在途调用或 Service 管理的任务 |
| getHealth | 报告 ready、busy、not_ready 或 failed，以及尚未做完的工作数量 |

使用共享资源的 Service 在完成或失败结果中报告占用状态。结果返回之后才发生的释放，通过 §12.4 的 `onResourceReleased(holdId)` 通知，并通过 `getResourceHolds` 提供当前占用快照。管理接口只对 Runtime 开放。业务事件和占用通知均可在一次调用结束后到达，生命周期独立于该调用的终态回调。

### 5.3 消息内容

Runtime 从宿主确认调用主体并向 Service 注入 `callerId`。Harness 提供 `sessionId` 和可选的 `projectId`，用于关联会话和项目。Android 本机调用可不带 Harness 上下文。平台检查通用字段、编码和大小，透传业务正文。Service 按能力 Schema 校验业务参数及权限。

### 5.4 调用结果

| 状态 | 含义 | 调用方的处理 |
|---|---|---|
| ok | 本次调用已完成 | 使用结果或返回的引用 |
| accepted | Service 已受理长任务 | 凭 JobRef 查询或取消，受理回执不代表任务完成 |
| error | 未派发或 Service 明确报告失败 | 结合错误码与可选的 error.execution 判断已产生的影响 |
| unknown | 请求已派发，但没有收到确定结果 | 按能力声明的重试规则处理 |

仅 `error` 状态可带 `error.execution`。`not_started` 表示确认未执行，`partial` 表示部分执行，`executed` 表示已执行并产生影响。省略时执行影响未知。`unknown` 表示缺少权威回执。即使失败已确认，也不能推断操作没有发生。

每项能力声明重试规则，Harness 按下表处理结果或执行影响未知的情况。

| 重试规则 | 适用能力 | 结果未知时的处理 |
|---|---|---|
| 只读 | 查询、搜索、读取快照 | 直接重试 |
| 可安全重试 | Service 按公共字段 idempotencyKey 判重的操作 | 新建 requestId，复用原键及原业务参数 |
| 不可重试 | 点击、输入、发送等重复执行会产生新影响的操作 | 先查询任务或现场，确认未执行后再发起，无法确认时交给用户 |

未声明重试规则的能力按不可重试处理。平台不自动重放请求。能力要求用户确认时，Harness 按该能力的契约处理。取消受理与任务最终状态分别报告，取消前已完成的动作可能保留。对支持幂等受理的任务，即使首次回执丢失，也能按 §12.1 取回原任务。

## 6. 交互模式与消息传递

### 6.1 五种交互模式

| 模式 | 适用场景 | 传递方式 |
|---|---|---|
| Unary | 读写记忆、搜索、打开页面 | 一次请求，一次最终结果，可带有限进度 |
| Job | 重建索引、批量导入、拍摄取结果 | 返回 JobRef，后续查询或取消 |
| Session | 界面操作、浏览器标签页 | 返回会话引用，后续调用复用同一上下文 |
| Subscription | 导航状态、日历变更 | 返回订阅引用，平台通过现有连接转发事件 |
| Batch | 一次提交多项同类输入 | 返回逐项状态，可与 Job 组合 |

模式可以组合，例如在 Session 中启动 Job 或订阅事件。跨 Service 的批量流程由 Harness 组织。这里的 Session 指 Service 为一组连续操作保留的业务上下文，与 Harness 管理的 Agent 会话相互独立。

### 6.2 独占操作与事件

下图以两个使用 `system.ui` 的 Service 为例。平台依据资源声明和占用状态判断是否派发。

~~~mermaid
sequenceDiagram
  participant A as Agent 甲
  participant B as Agent 乙
  participant R as RuntimeService
  participant S as Service 甲
  participant T as Service 乙
  A->>R: 打开业务会话
  R->>S: invoke，分配 h1
  S-->>R: SessionRef，h1 reserved
  R-->>A: 会话已打开
  B->>R: 请求使用同一资源
  R-->>B: RESOURCE_BUSY，未派发
  A->>R: 会话内执行一次动作
  R->>S: invoke，分配 h2
  S-->>R: 完成，h2 released
  R-->>A: ok
  Note over R: h1 仍保留，h2 已回收
  A->>R: 关闭业务会话
  R->>S: invoke，指定 SessionRef
  S-->>R: onResourceReleased(h1)
  S-->>R: 关闭完成
  R-->>A: ok
  B->>R: 再次申请资源
  R->>T: invoke，分配 h3
  T-->>R: accepted，JobRef，h3 active
  R-->>B: JobRef
  T-->>R: 任务结束，onResourceReleased(h3)
~~~

图中 h1 在会话打开后仍保留，平台收到对应释放通知后才回收。即使关闭调用的回执先到，平台也不能据此推断 h1 已释放。

业务事件由 Service 经 RuntimeService 转发给在线订阅者。Harness 离线时平台不保存事件，也不启动虚拟机。恢复后 Harness 重新订阅并读取当前状态。占用释放属于控制通知，即使 Harness 已离线，平台也要处理。

### 6.3 引用

跨调用使用的对象以引用表示，由创建它的 Service 管理归属、有效期和回收。引用本身不代表访问权限，使用时由资源所有方校验。

| 引用 | 指向 |
|---|---|
| SessionRef | Service 持有的业务上下文 |
| JobRef | Service 管理的长任务 |
| ResourceRef | 照片、截图、文件等宿主资源 |
| SubscriptionRef | 事件订阅 |

照片拍摄后交给 OCR 时，Harness 只传递 ResourceRef，两个 Service 在宿主内完成读取，图片不进入虚拟机。

## 7. 运行语义

### 7.1 连接与健康

连接状态与业务健康分开表示。连接正常只说明可以通信，Service 仍可能处于忙碌或未就绪。连接或绑定重建后，旧连接上的迟到结果不能影响新请求。

### 7.2 调度、超时与取消

平台不维护业务队列。目录刷新、首次绑定和取得转发线程允许短暂等待，均计入调用截止时间。业务排队、优先级和执行并发由 Service 决定。截止时间只约束本次调用，已受理的长任务按业务规则继续。

**一次调用的流程**

~~~mermaid
flowchart TD
  A[收到请求<br/>记下当时的授权] --> B{连接队列<br/>放得下吗}
  B -->|否| X[立即答复 RESOURCE_EXHAUSTED<br/>not_started]
  B -->|是| C[按到达顺序处理<br/>目录未就绪时原位等待]
  C --> D{截止时间和<br/>在途名额}
  D -->|不满足| Y[答复错误<br/>not_started]
  D -->|满足| E[登记调用<br/>从此可以取消]
  E --> F[核对目录、授权、<br/>参数和资源<br/>按需绑定 Service]
  F -->|不满足| Y
  F --> G{派发前复核<br/>未结束、未超时<br/>授权和绑定未变}
  G -->|不满足| Y
  G -->|满足| H[登记占用并派发]
  H --> I[收到终态、超时<br/>或 Service 断开]
  I --> J[答复一次并归还名额]
~~~

1. **按到达顺序处理**。同一连接上成功入队的请求按到达顺序处理。前面的请求在等目录刷新或重启恢复时，后面的请求留在它之后，不会越过。因此调用和紧跟其后的取消都入队时，取消一定在该调用之后处理。格式无效或入队被拒的请求直接答复，不参与排序。这一顺序只到登记和派发流程开始为止，不同调用之间的执行和完成顺序不作保证。
2. **登记后才可取消**。调用登记时占用在途名额，结束时归还。取消按目标当时所处的阶段处理，见下表。
3. **等待之后重新核对**。请求记下到达时的授权，在处理、绑定完成和派发时核对。授权中途被撤销后即使重新允许，原请求也不会执行。
4. **已结束的调用不再派发**。等待绑定时被取消、超时或断开的调用不会再派发，等待名额不足时先回收它们占用的位置。已经开始的目录解析或绑定可能继续完成，绑定结果可供后续调用使用。
5. **拒绝也要答复**。未读请求或线程池达到上限时，请求不入队，直接答复，因此可能早于先到请求的答复。在途调用、控制操作和绑定等待的上限在请求轮到处理后检查。两种情况都返回 `RESOURCE_EXHAUSTED` 和 `not_started`，不保留名额，也不影响同一连接上已经排队的其他请求。健康查询遇到绑定等待已满是例外，见 §13.4。

**请求提前结束时的处理**

| 发生的情况 | 尚未派发 | 已经派发 |
|---|---|---|
| 调用方取消 | 平台撤销调用，返回 `CANCELLED` 和 `not_started`，取消受理为 true | 能力声明可取消时转发给 Service，由 Service 确认是否受理。否则不受理，原因为 `NOT_CANCELLABLE` |
| 到达截止时间 | 返回 `DEADLINE_EXCEEDED` 和 `not_started` | 返回 `unknown`。能力声明可取消时尽力通知 Service 停止，有占用时另行核对 |
| 调用方断开 | 撤销调用，不再答复 | 不取消。Service 继续执行，平台据其回执更新占用。该连接的订阅由平台通知 Service 停止 |
| 授权被撤销 | 已登记的返回 `PERMISSION_DENIED`，还在连接队列中的返回 `CAPABILITY_UNAVAILABLE`，均为 `not_started` | 可以完成并答复。订阅立即停止，不通知 Service 停止长任务 |
| Service 断开 | 等待绑定的调用返回 `SERVICE_UNAVAILABLE` 和 `not_started`。安装包已变化时重新查找一次目标 | 未收到终态时返回 `unknown` |

还在连接队列中的请求轮到处理时才检查截止时间，因此超时答复可能略晚。

取消请求本身得到处理时，答复的 `status` 为 `ok`，是否受理见 `result.cancelAccepted`，未受理的原因见 `result.reason`。目标已经结束、从未登记、不属于同一连接、会话和项目，或调用方无权取消时，原因均为 `NOT_IN_FLIGHT`。取消受理只表示停止请求已被接受，最终结果仍以原调用的答复为准。

**平台与 Service 的约定**

| 平台保证 | 平台不保证 |
|---|---|
| 同一次调用先送达 `invoke`，再送达它的 `cancel` | 不同调用按发起顺序执行 |
| 派发前核对授权、截止时间和占用 | 派发后授权和业务条件保持不变 |
| 每个请求最多向调用方答复一次，迟到的回执只用于更新占用，并尽力取消它建立的订阅 | 调用方一定收到答复 |
| 不自动重放请求 | 调用方不会重试 |
| 共享的线程池和全局名额未用满时，单个 Service 故障或变慢不影响其他 Service 的调用 | 断开或撤权后替 Service 停止已派发的工作 |

Service 一侧相应的要求见 §4.5。

### 7.3 共享资源的分配与回收

平台目前只协调 `system.ui`。会切换前台、弹出界面或执行自动输入的能力须声明该资源。后台检索、记忆读写和 OCR 无需申请。协调范围限于经平台调用且如实声明资源需求的能力。

平台按 `callerId + sessionId` 识别持有者。每个独立占用都有一个 `holdId`。平台区分已保留的占用与正在执行的动作，同一时刻只允许一个 Service、一个持有者、一个活动动作。

| 收到的请求 | 平台和 Service 的处理 |
|---|---|
| 空闲资源上的第一个动作 | Runtime 原子检查并登记占用后派发。Service 复核自身状态。 |
| 其他 Agent 请求已占用的资源 | Runtime 立即返回 `RESOURCE_BUSY`，不派发、不排队、不抢占。 |
| 同一 Agent 已保留资源，当前无动作 | 可在原会话中继续，每项新占用使用独立的 holdId。占用解除前，调用其他 Service 的独占能力返回 `RESOURCE_BUSY`。 |
| 同一 Agent 正在执行冲突动作 | Runtime 返回 `RESOURCE_BUSY`。取消、停止和释放仍可送达。 |
| 通过平台检查但目标 Service 忙碌 | Service 返回 `SERVICE_BUSY`，确认未执行并释放本次占用。 |

Service 在终态回执中报告本次占用状态，平台先更新占用再转发结果。会话内完成一个动作只释放该动作的占用。会话、任务等在回执之后结束时，Service 另行通知释放。

**旧操作权失效。** Service 在报告释放前须确保相关操作已经停止，旧任务即使从阻塞中恢复也无法再凭原占用使用资源。Runtime 只有在确认旧操作已停止且不会恢复，或已确认原操作权可靠失效后，才能将资源分配给其他持有者。断连、超时、取消受理或隔离 Service 均不足以证明资源已释放。Service 进程已退出时，按 §14.3 的条件解除占用。核对规则见 §14.3。

用户交互由各 Service 和调用方按能力契约处理。Runtime 转发业务结果并更新占用，不记录全局用户接管状态。

用户操作优先于自动操作。执行自动点击或输入的 Service 在每一步之前确认前台应用和目标控件符合预期，发现用户介入时停止操作并释放占用，返回 `USER_INTERRUPTED` 和执行影响。Harness 重新读取界面后再决定重试或询问用户，不自动继续。

### 7.4 故障与恢复

| 故障 | 平台 | Service | Harness |
|---|---|---|---|
| Service 退出或升级 | 隔离旧回调，核对相关占用。状态未确认时暂停冲突请求 | 核实实际占用，阻止失效任务继续使用资源 | 按重试规则处理结果未知的调用 |
| 平台重启 | 重建目录，按 §14.3 核对占用。无关能力照常接入 | 保留已受理任务，报告实际占用 | 重新发现，凭 JobRef 或原幂等键找回支持恢复的任务 |
| 虚拟机停止或 Harness 断开 | 回收连接和订阅，保留尚未确认释放的占用 | 管理业务任务和会话，实际停止使用资源后报告释放 | 从检查点继续，重新订阅并读取当前状态 |

### 7.5 Service 的运行与连接

Service 的运行由它自己负责，平台只管理自己与 Service 的连接，并提供监控。

| 角色 | 负责 |
|---|---|
| Service | 自己的工作何时开始和结束，后台工作如何保证完成，进程退出后如何恢复 |
| 平台 | 有请求时连接，无人使用且 Service 没有未做完的工作时断开。显示运行情况，见 §18。不停止、不挂起 Service，也不结束它的进程 |
| Android | 进程的启动、冻结和回收。应用的界面往往与 Service 在同一进程 |

断开连接只能由平台完成。绑定由平台建立，存在期间 Android 会一直保留 Service，Service 自己无法解除。如果平台不断开，被调用过一次的 Service 就会一直占用内存。

| 阶段 | 平台的处理 | Service 进程 |
|---|---|---|
| 未使用 | 不绑定 | 可能不存在，也可能被 Android 缓存或冻结 |
| 收到调用、任务取消或健康查询 | 绑定并核对，然后派发 | 由 Android 启动或解冻 |
| 使用中 | 保持绑定 | 绑定期间不会作为空闲进程冻结 |
| 空闲达到规定时间 | 断开连接，即解除绑定 | 是否冻结、回收由 Android 决定 |

**使用中的判断。** 下列任一情况成立即为使用中：

1. 平台有该 Service 的在途调用、订阅，或尚未释放、尚未确认的占用。
2. Service 报告还有未做完的工作，包括调用方已超时但仍在执行的调用、已受理的任务和未结束的业务会话。

第二类情况只有 Service 知道。平台在断开前通过 `getHealth` 查询 `activeWork`，不为 0 就保持绑定，经过一个空闲时间后再问。平台不要求 Service 在工作结束时发通知，因为通知可能丢失，平台重启后也不再记得有哪些任务，而查询得到的总是当前情况。没有得到答复时保持绑定。

**工作的登记。** Service SDK 在答复 `accepted` 或返回业务会话时登记，在 Service 报告结束时注销。每项登记都有期限，任务默认 1 小时，业务会话取其有效期且不超过 1 小时，到期自动注销。因此漏报结束只会推迟断开，不会让 Service 永远保持绑定。运行时间更长的任务须声明最长运行时间。

**空闲断开不是故障。** 平台不为此记录失败原因，也不影响后续调用。下一次调用重新绑定，调用方只会感到多了启动时间。断开与新调用同时发生时，以新调用为准，不能派发到已解除的绑定上。

**平台不保证的情况。** 平台重启后不会主动绑定仍有任务的 Service，任务可能随进程冻结，到下次调用时继续。Service 进程被杀后，未完成的任务由 Service 在下次启动时恢复。必须不间断运行的工作由 Service 自行使用 Android 的前台服务或作业调度。

**调用方等待连接。** Android 客户端 SDK 正在连接平台时，请求在自身时限内等待，连上后按发起顺序发送。没有等到连接时返回 `CONNECTION_LOST` 和 `not_started`。平台已拒绝接入，或正在等待用户允许时，请求立即失败，不占用时限等待用户操作。因此 Service 调用其他 Service 时不需要自己等待连接，也不需要为此保持进程常驻。

**Service 调用其他 Service。** Service 为了答复一次调用而调用其他 Service 时，把收到的调用交给客户端 SDK。下文称收到的调用为外层，新发起的调用为内层。SDK 传递三项内容：

- **时限**。内层最多使用外层的剩余时间，并从中留出十分之一、最多 500 ms，供 Service 答复外层。没有剩余时间时不发送，返回 `DEADLINE_EXCEEDED` 和 `not_started`。
- **取消**。外层被取消时，SDK 取消内层。外层在发起前已被取消时不发送，返回 `CANCELLED` 和 `not_started`。外层收到取消、内层停止执行，仍分别以两项能力声明的 `cancellable` 为准。
- **上下文**。内层沿用外层的 `sessionId` 和 `projectId`。

这些由 SDK 完成，不经过平台。平台无法判断一个请求是为哪次调用发起的，必须由 Service 指明，指明后在 SDK 内即可处理，不需要增加接口。平台把两者视为独立的调用，内层的调用方是 Service 自己，授权和幂等判重也按它计算。平台不检测循环调用，但内层不会超过最初的时限，循环因此会按时结束。答复外层之后仍要继续的工作不属于外层，应使用独立的时限。

## 8. 典型 Service 接入

MemoryService、FusionSearch 和 PhoneUseService 用于首批验证框架，分别覆盖数据读写、搜索与索引、独占操作和持续交互。其余为后续候选。

| Service | 主要能力 | 交互模式 | 设计要点 |
|---|---|---|---|
| MemoryService | 记忆读写、检索、重建索引 | Unary、Job | 保留自己的存储和业务接口 |
| FusionSearch | 设备内容搜索、索引更新 | Unary、Job | 数据源与同步进度自行管理 |
| PhoneUseService | 界面操作 | Session、Unary | 使用共享资源时按 §7.3 声明和释放占用 |
| 浏览器 | 打开链接、导航、标签页状态 | Session、Unary、Subscription | 可控程度取决于浏览器开放接口 |
| 相机 | 打开相机、拍摄取结果 | Unary、Job | 预览和拍摄在原生界面完成 |
| 相册 | 选图、导入 | Unary、Batch | 结果以 ResourceRef 返回 |
| 设置 | 打开设置页、修改允许的设置 | Unary | 受保护的设置交由用户操作 |
| 备忘录 | 读取、修改 | Unary | 写入携带预期版本，冲突时返回当前版本 |
| 日历 | 查询、创建、修改、变更通知 | Unary、Job、Subscription | 需要系统确认时转到原生界面 |
| 应用功能（规划） | 查询功能、查看用法、执行 | Unary | 按智能体和目标应用授权，见 §8.2 |

### 8.1 相机

- **camera.open** 打开 Android 原生相机，成功表示启动请求已交给系统，随即释放界面占用，不返回照片。
- **camera.capture** 请求用户在原生相机中拍摄，完成后返回照片的 ResourceRef，用户取消时返回取消结果。拍摄期间保持界面占用。
- 预览画面始终留在原生相机界面，不经 Service、平台或虚拟机转发。

### 8.2 应用功能（规划，尚未实现）

调用路径为“智能体 → Runtime → 应用功能 Service → 系统 AppFunctions → 第三方应用”。应用功能 Service 持有系统调用权限。自研 Service 仍通过 §5.2 的 SPI（AIDL）接入。Harness 优先用 AppFunctions，只有确认应用未接入时才由已获授权的 PhoneUseService 操作界面，不能借此绕过拒绝或重做结果未知的操作。查询为空、包不可见、功能停用或登记延迟都不能证明应用未接入。

**固定能力。** 应用功能 Service 只声明三项能力，分别查询有哪些功能、查看指定功能的参数和用法、执行指定功能。应用装卸只改变查询结果，Runtime 目录不变，两端都无需更新。逐项展开成工具需要 Runtime 支持动态能力，工具列表也会过长。

**授权与确认**

- 首次收到某个 `callerId` 的调用时，Service 将该智能体记为待授权。用户在 Service 自带的设置页按 `callerId` 勾选应用，默认全关，新装应用也不勾选。“Runtime 管理”只提供跳转入口。同一受信应用内共用 `callerId` 的智能体共用勾选项，分开授权须有各自的 `callerId`。重新配对或恢复接入按 §19 处理。
- 授权记录包括 `callerId`、目标应用的包名和签名证书、获准的功能及其定义。卸载后清除该应用的授权。升级新增的功能，以及标识相同但参数或操作含义变化的功能，都要先标为待确认，不随原授权放开。
- 查询和查看用法只返回已授权应用中已获准的功能，直接指定功能也要检查授权。发送、删除、支付等敏感操作由 Service 向用户逐次确认目标和参数，执行能力按 §7.3 声明 `system.ui`。交给系统执行前按 C4、C5 复核 Service 内的授权、应用身份、版本、功能定义和本次确认的内容。Runtime 撤权对已派发调用的影响见 §19。
- 执行能力声明 `unsafe`。派发后超时不能推断未执行，按 §5.4 处理结果未知的情况，写操作不自动重试。

**发现与登记。** 每次查询都以系统当前登记为准。查询和执行前核对安装状态、签名和版本，漏收广播时也按下表处理。安装广播和功能变化通知只触发复查，不能从安装包自行解析功能列表来绕过系统登记。接口版本见 §15.1。以下时间均为暂定值，实测后再定。

| 情况 | Service 的处理 |
|---|---|
| 收到安装广播 | 按 §15.1 检查服务声明，匹配的应用先标为“登记中”。复查间隔从 0.5 秒、1 秒、2 秒逐步延长。约 1 分钟仍未查到，标为“登记未完成”，下次打开设置页或智能体查询时再查 |
| 应用版本变化 | 标为“更新中”，暂停该应用的新调用。清单刷新后按授权恢复。功能未变时可能看不出刷新，最长等约 1 分钟，届时按系统当前登记恢复。仍无登记则标为“登记未完成”。登记可能仍是旧版时，不能只凭功能标识执行。定义或风险无法核实的功能保持待确认，核实并获准后才能执行 |
| 查询已授权且正在重新登记的应用 | 在调用截止时间内最多等 1～2 秒，仍未就绪就返回“正在登记，稍后再试”，不能报成“没有这个功能” |

## 9. 已确认的设计决策

| 问题 | 结论 | 正文 |
|---|---|---|
| Agent 会话由谁管理 | Harness | §1、§5.3 |
| 虚拟机由谁托管 | 系统，平台只感知连接的建立和断开 | §1、§16 |
| 用户如何提交任务 | 用户通过 App 向 Agent 提交，链路另行设计 | §1 |
| Service 如何接入 | 安装后读取声明，自动启用或经用户允许后按需绑定 | §4.1、§4.3、§11.1 |
| 谁管理 Service 的运行 | Service 自己负责。平台只管理与它的连接并提供监控，进程的冻结和回收由 Android 决定 | §7.5、§13.2、§18 |
| 发现 Service 运行异常时平台做什么 | 只在管理页提示，不自动停止、断开或重启 Service | §18 |
| Service 之间的调用如何传递时限和取消 | 客户端 SDK 按外层调用处理，平台视为两次独立调用 | §7.5 |
| 如何判断 Service 空闲 | 平台核对调用、订阅和占用，再向 Service 查询未做完的工作 | §7.5、§12.4 |
| serviceId 冲突时谁能提供服务 | 首个启用者保留标识。智能体的勾选同时绑定标识和当时的包名、签名证书 | §11.2、§19 |
| Guest Bridge 是否必选 | 必选，内置在虚拟机镜像中 | §2.1、§16 |
| 本机与 Guest 如何调用 | Runtime 统一代理调用和事件，平台不维护业务队列 | §2、§7.2、§16 |
| 谁协调共享资源 | Runtime 按持有者协调 system.ui，Service 复核忙碌状态并报告释放 | §6.2、§7.3、§14 |
| 哪些能力须声明 system.ui | 凡是会弹出前台界面或自动输入的能力 | §7.3 |
| 谁负责旧操作权失效 | Service 保证旧任务无法继续使用资源。平台确认释放或可靠失效后才能重新分配 | §7.3、§14.2 |
| 用户交互由谁处理 | Service 和调用方依照能力契约处理，平台转发结果 | §7.3、§11.3 |
| 故障后如何恢复占用 | 优先核对本地记录涉及的 Service。核对超时后隔离故障能力，未确认的资源继续拒绝冲突请求 | §7.4、§14.3 |
| 如何识别占用 | callerId 与 sessionId 标识持有者，holdId 标识每项占用，动作串行 | §12.1、§14.2 |
| 接入契约 | JSON 描述符、JSON Schema 和 AIDL。invoke、cancel 入口快速返回 | §11、§12.4 |
| 如何处理失败和恢复任务 | 仅 error 可带执行影响。支持幂等受理的任务凭原键恢复 | §5.4、§12.1 |
| 模型 Token 是否经过平台 | 暂不经过，平台只提供脚手架能力 | §1 |
| 结果未知时能否重试 | 每项能力声明只读、可安全重试或不可重试 | §5.4 |
| 同一连接上的请求按什么顺序处理 | 按到达顺序处理到登记为止，等待目录时也不越位，不保证执行和完成顺序 | §7.2、§13.4 |
| 平台满负荷时如何处理请求 | 立即答复 `RESOURCE_EXHAUSTED`，不排队、不静默丢弃，不影响已排队的请求 | §7.2、§13.4 |
| 断开或撤权后，已派发的工作由谁停止 | Service。平台停止订阅，不取消已派发的调用和长任务 | §4.5、§7.2 |
| 新 Service 须满足哪些约束 | C1 至 C17，评审时按编号核对 | §4.5 |
| 谁决定智能体能做什么 | Runtime 控制可用的 Service，各 Service 控制可访问的对象和允许的操作 | §4.5、§19 |
| Agent 和应用是否共用接口 | 共用能力定义，都经 Runtime 调用 | §5.1 |
| 不同签名的应用如何调用能力 | 经 Binder 提交申请，由用户按包名、签名证书和 Service 授权，与受信应用共用记录 | §19.4 |
| 第三方应用的功能如何提供给智能体（规划） | 应用功能 Service 统一转接 AppFunctions，Runtime 目录只列该 Service 的三项固定能力 | §8.2、§15.1 |
| Harness 未运行时的事件 | 平台不保存，也不启动虚拟机，恢复后重新订阅并读取当前状态 | §6.2 |

# 第二部分 · 实现方案

## 10. 模块与依赖

- **Contract** 发布对上调用接口、统一 Service 接口 ICapabilityService（AIDL，下文简称 SPI）、回调、封套、版本规则和描述符约定。Contract 独立发布，无 Runtime 或业务依赖。
- **Service SDK → Contract**。SDK 提供描述符生成与校验、SPI 桩及回调封装，供 Service 开发者选用。
- **各 Service → Contract**。Service 在自己的 APK 中实现 ICapabilityService，业务源码留在 APK 内部。
- **Runtime Client SDK → Contract 的对上接口与通用数据约定**。通用 CLI、MCP 和 Bridge 通过该 SDK 接入。客户端通过发现结果理解能力与 Schema，可独立更新业务包装。
- **RuntimeService → Contract**。RuntimeService 的编译依赖中没有任何 Service 的业务模块、AIDL、SDK 或数据结构，目录无需硬编码包名。

新 Service 直接实现 ICapabilityService。MemoryService、FusionSearch 等已有业务接口的 Service，可以在自己的 APK 内增加一层适配代码，把 ICapabilityService 请求转换为原有调用，原接口保持不变。适配代码属于该 Service，不单独部署。

## 11. Android 发现、准入与绑定

### 11.1 发现与按需绑定

1. 每个 Service 在 Manifest 中导出实现 SPI 的 Android Service 组件，使用 Contract 定义的统一 Action，并通过组件元数据指向同一 APK 内的静态 JSON 描述符资源。支持的接口版本范围由 `service-sdk` 写入应用级元数据，不需要开发者填写。描述符包括 serviceId、显示信息、serviceVersion、能力摘要、各 capabilityId 的版本、编码、Schema 引用、可组合模式、共享资源需求、重试规则、交互要求及取消支持。能力详情和 JSON Schema 作为同 APK 的资源随版本发布，引用仅可在该包内解析。
2. Runtime 在 Manifest 的 `queries` 中声明该 Action，用 PackageManager 查询当前用户范围内的 Service。所有组件都须声明 `com.kylinos.ai.capability.permission.BIND_CAPABILITY_SERVICE`。包名、UID 和当前签名证书从系统取得，不能由描述符指定。
3. Runtime 直接读取 APK 内的元数据、描述符和 Schema，按不可信输入检查大小、格式和包内引用。冷发现、列表和静态详情均不启动 Service 进程。待允许的声明可供管理页核对，不能用于调用、健康查询或占用核对。
4. `call` 或需要实时状态的 `getHealth` 只选择已启用的条目。每次显式绑定前，重新核对组件身份、准入状态和标识归属。对按勾选授权的智能体，还要比对勾选时的包名和签名证书。绑定后复核包版本和签名，再读取 `describe`，确认 serviceId 及所需能力版本和静态契约一致。查询与绑定之间包发生变化时重新发现并校验，通过后才转发。静态声明和运行态契约冲突时停止路由，标记异常并在刷新时重新评估。重启后的占用核对见 §14.3。

### 11.2 版本字段与异常处置

| 版本 | 用途与兼容规则 |
|---|---|
| serviceVersion | 记录 Service 发布版本，供目录变更、诊断与审计使用 |
| 服务接口版本 | 对下 AIDL 版本，按 §4.4 协商。元数据 `com.kylinos.ai.capability.interface.min` 和 `com.kylinos.ai.capability.interface.max` 声明范围。不使用 SDK 的 Service 须自行声明 |
| capabilityVersion | 按 serviceId、capabilityId 单独发布。兼容范围内允许新增可选字段，破坏性变更发布新主版本 |
| protocolVersion | 对上调用封套版本，按 §4.4 协商，与服务接口版本相互独立 |
| descriptorVersion | 描述符格式版本，可省略，省略时为 `1.0`。主版本不是 1 时拒绝 |

- `serviceId` 归第一个符合命名要求并启用它的 Service。Runtime 以系统提供的包名和当前签名证书确定归属。后来声明同一标识的其他应用即使已获允许，也不能启用这项 Service，管理页显示“标识已被占用”。原服务继续工作。第三方使用域名倒写，如 `com.example.ocr`。不含点的短名仅供与 Runtime 同签名或证书已配置为可信的应用使用，检查在分配标识前完成。用户允许不能跳过检查；撤销签名信任时释放相应短名。
- 停用或卸载不释放标识。不同包名的应用须等原记录移除后才能取得标识。同包换证书按 §4.3 处理。两种情况下均须重新勾选，不能按相同的 `serviceId` 继承智能体授权。
- 单个描述符内的能力重复 ID 与版本、非法字段或 Schema 引用按描述符校验失败处理。
- 描述符缺失、超限、解析异常、权限失配及没有共同的接口版本时隔离相应 Service。先核对接口版本，再读取描述符。
- 能力的 `mode`、`combines`、`session`、`retryPolicy`、`interaction`、`encoding` 或 `exclusiveResource` 出现未知取值时，只隔离该能力。其他字段错误仍按描述符校验失败处理。
- `DescriptorBuilder.validate` 比 Runtime 严格，遇到未知字段或取值时直接报错，让开发者在单元测试中发现拼写错误。
- 接口版本兼容但所请求能力版本不可用时返回 UNSUPPORTED_CAPABILITY_VERSION。组件暂时不可绑定或业务未就绪时返回 SERVICE_UNAVAILABLE 或 Service 的健康状态。

### 11.3 能力描述符示例

以下是相机 Service 随 APK 发布的一项能力。`id` 和 `version` 分别映射到请求的 `capabilityId` 和 `capabilityVersion`。输入输出引用解析为包内 JSON Schema，调用方可通过 discover 获取详情。

~~~json
{
  "serviceId": "camera",
  "serviceVersion": "1.0.0",
  "name": "相机",
  "capabilities": [{
    "id": "capture",
    "version": "1.0",
    "name": "拍摄照片",
    "description": "请求用户在原生相机中拍摄，完成后提供照片引用。",
    "encoding": "application/json",
    "inputSchema": "schemas/capture-input.json",
    "outputSchema": "schemas/capture-output.json",
    "mode": "job",
    "session": "none",
    "retryPolicy": "unsafe",
    "cancellable": true,
    "interaction": "user",
    "exclusiveResource": "system.ui"
  }]
}
~~~

`mode` 表示主要交互模式，取 `unary`、`job`、`session`、`subscription` 或 `batch`。`session` 表示对已有业务会话的要求，取 `none`、`optional` 或 `required`。组合模式及其结果结构由能力详情明确声明。`interaction` 取 `none` 或 `user`，省略时为 `none`。`user` 表示由用户在界面中完成操作，例如拍摄和选图，供 Harness 安排交互流程。Runtime 按资源声明进行仲裁。`exclusiveResource` 省略时不申请共享资源，停止和关闭类能力应省略。目前只支持 `system.ui`，遇到未知资源声明时按 §11.2 隔离该能力。

## 12. 封套与 AIDL 约定

### 12.1 字段规则

| 字段 | 生成方和规则 |
|---|---|
| requestId、protocolVersion、deadline | 客户端为每次请求分配新编号，使用协商的协议版本及 RFC 3339 截止时间。 |
| callerId | Runtime 根据宿主用户与已验证的调用主体注入。重连后同一主体可重新识别，调用方不能通过请求覆盖。 |
| sessionId、projectId | 受控 Harness 为每个 Agent 提供独立会话标识。无项目时可省略 projectId。本机调用可无二者。 |
| serviceId、capabilityId、capabilityVersion | call 指向已发现的目标能力及版本。 |
| idempotencyKey | 公共可选字段。声明 `safe` 的能力必填，由调用方在首次提交前生成并保存。Runtime 原样转发。 |
| payload、result | 业务正文含 encoding 和 data，基线为 UTF-8 JSON。AIDL 使用有界字节序列。示例直接展示解码后的 data。 |
| targetRequestId、jobRef | cancel 使用新的 requestId，并且只指定一个目标。在途请求使用 targetRequestId，业务任务使用包含 serviceId 和 jobId 的 jobRef。 |
| holdId | Runtime 为一次独立占用生成的唯一标识，随 SPI 调用传入。仅用于平台和 Service 之间的占用管理。 |

**Service 看到的调用来源。** Runtime 在建立连接时确定来源，每次调用通过 `InvokeRequest` 末尾的可选信息明文传给 Service，SDK 在 `CapabilityCall` 暴露同名属性。调用请求不能覆盖这些字段，业务正文不变。只用 `callerId` 判断归属和权限。应用自己提供的显示名可能重复或更改。需要显示历史来源时，按调用保存当时的值。

| 连接 | callerName | callerPackageName | callerNameSelfReported |
|---|---|---|---|
| 受信应用 | 当前安装应用的显示名 | 通过 UID、包名和签名核实的包名 | false |
| 普通配对 | 用户批准配对时看到的智能体自报名 | 本次连接能核实的包名，即使名称是自报的也可提供 | 有名称时为 true |
| 本机 Android | Binder UID 对应的唯一可核实应用的显示名 | 同一应用的包名。共享 UID 或身份不明时名称和包名都留空 | false |
| 虚拟机 Guest | 空 | 空 | false |

名称按配对规则清洗，最多 48 个字符。名称或包名缺失时对应字段为 `null`，不拿包名、连接名或其他来源的名称填补。`false` 不表示显示名经过认证。重新连接会重新读取应用显示名。

**重试和任务恢复。** `retryPolicy` 取 `read_only`、`safe` 或 `unsafe`，缺省按 `unsafe` 处理。Service 在调用主体、项目和目标能力范围内判重。相同键和相同业务参数返回原结果或原 JobRef。相同键但业务参数不同返回 `IDEMPOTENCY_CONFLICT`。同键并发提交只允许一次创建。缺少必需键时在执行前返回 `INVALID_REQUEST`。

支持幂等受理的 Service 将任务和幂等关系在同一事务中提交后才返回 `accepted`。回执丢失时，Harness 使用新 requestId、原键和原参数重提，Service 复核权限后返回原任务。能力详情公布判重有效期及结果保留期。超出可恢复期限后先核实原任务，不能假定原操作未发生。平台不保存幂等表。

能力详情同时公布进度、错误详情、消息与并发上限、关闭能力及恢复方式。

### 12.2 请求与回执示例

~~~json
{
  "requestId": "req-101",
  "protocolVersion": "1",
  "sessionId": "session-21",
  "projectId": "project-7",
  "deadline": "2026-12-22T02:00:05Z",
  "serviceId": "ocr",
  "capabilityId": "text.recognize",
  "capabilityVersion": "1.0",
  "payload": {"encoding":"application/json","data":{"imageRef":"ref-31"}}
}
~~~

~~~json
[
  {"requestId":"req-100","status":"ok","result":{"catalogRevision":"r7","services":[{"serviceId":"ocr","serviceVersion":"2.3.1","capabilities":[{"capabilityId":"text.recognize","capabilityVersion":"1.0","mode":"unary","encoding":"application/json","cancellable":true,"retryPolicy":"read_only"}]}]}},
  {"requestId":"req-101","status":"ok","result":{"encoding":"application/json","data":{"text":"示例文字"}}},
  {"requestId":"req-102","status":"accepted","jobRef":{"serviceId":"memory","jobId":"job-82","queryCapability":"index.getJob"}},
  {"requestId":"req-103","status":"ok","result":{"bindingState":"bound","connectionState":"connected","serviceHealth":"busy"}},
  {"requestId":"req-104","status":"unknown","error":{"code":"DEADLINE_EXCEEDED","message":"派发后未取得确定回执"}},
  {"requestId":"req-105","status":"ok","result":{"cancelAccepted":true}}
]
~~~

以下两次失败分别发生在平台派发前和批量导入过程中。后者附带逐项结果，便于调用方核对已完成的条目。

~~~json
[
  {"requestId":"req-106","status":"error","error":{"code":"RESOURCE_BUSY","execution":"not_started"}},
  {"requestId":"req-107","status":"error","error":{"code":"IMPORT_FAILED","execution":"partial"},"result":{"encoding":"application/json","data":{"items":[{"id":"a","status":"ok"},{"id":"b","status":"error"}]}}}
]
~~~

### 12.3 SPI 回调与错误映射

- invoke 接收通用请求封套、宿主确认的调用方身份和已选的能力版本。接口版本在绑定时通过 setRuntimeCallbacks 告知。
- 回调区分 onProgress、onComplete 与 onError，携带调用关联 ID，每次 invoke 最多接受一个终态回调。onComplete 可报告同步完成，或返回 JobRef、SessionRef、SubscriptionRef 等引用。
- Runtime 将 SPI 状态和错误映射到对上封套，限制回调频率和消息体积。私有业务 AIDL 留在各 APK 内部。
- 平台确认未派发时返回 `error`，执行影响为 `not_started`。参数错误、协议不兼容、Runtime 版本过低、目标不可用、平台满载、资源冲突、占用待核对分别使用 `INVALID_REQUEST`、`UNSUPPORTED_PROTOCOL`、`RUNTIME_OUTDATED`、`CAPABILITY_UNAVAILABLE`、`RESOURCE_EXHAUSTED`、`RESOURCE_BUSY`、`RESOURCE_UNCONFIRMED`。Service 自身忙碌且未执行时返回 `SERVICE_BUSY`。业务错误和执行影响由 Service 报告，Runtime 按统一契约转发。已派发且无权威回执时返回 `unknown`。
- 取消在途请求时核对主体、会话、项目、目标和当前连接代次。尚未派发时由平台撤销。已派发的调用和任务由 Service 确认。取消与完成并发时，已确定的终态保持不变，取消受理不替代终态或占用释放。

### 12.4 AIDL 调用及管理回调

以下草案按接口分别发布，省略包名、导入和 Parcelable 定义。`describe` 和 `getHealth` 只读取轻量状态。绑定时 Runtime 告知协商出的接口版本，并注册控制回调和事件回调，普通业务通过 `invoke` 和 `cancel` 进入 Service。

~~~java
interface ICapabilityService {
    ServiceDescriptor describe();
    ServiceHealth getHealth();
    oneway void invoke(in InvokeRequest request, ICapabilityCallback callback);
    oneway void cancel(in CancelRequest request, ICancelCallback callback);
    void setRuntimeCallbacks(int interfaceVersion, IRuntimeControlCallback control, IRuntimeEventCallback events);
    ResourceSnapshot getResourceHolds();
}

oneway interface ICapabilityCallback {
    void onProgress(in ProgressEvent event);
    void onComplete(in InvokeResult result);
    void onError(in InvokeError error);
}

oneway interface ICancelCallback {
    void onCancelResult(in CancelResult result);
}

oneway interface IRuntimeControlCallback {
    void onResourceReleased(String holdId);
}

oneway interface IRuntimeEventCallback {
    void onEvent(in ServiceEvent event);
}

parcelable ServiceHealth {
    String status;
    @nullable String detail;
    int activeWork;
}
~~~

- **调用入口**。同一 Binder 对象的 `oneway` 事务按顺序串行处理。`invoke` 入口只做轻量校验、登记和提交，随即返回，由工作线程执行实际任务。登记须在 `invoke` 返回前完成，随后到达的 `cancel` 才能找到目标。`cancel` 定位请求并发送停止信号，不能排在耗时业务之后。需要同步体验时由客户端 SDK 等待回调。
- **占用状态**。对分配了 holdId 的调用，`InvokeResult` 和 `InvokeError` 必须携带 `holdState`，取 `released`、`reserved` 或 `active`，分别表示已释放、为后续操作保留和仍在使用。`onResourceReleased` 只用于终态回调之后发生的释放。
- **未做完的工作**。`activeWork` 是仍需要进程继续运行的调用、任务和业务会话的数量，缺省为 0。它与 `status` 无关，正在执行后台任务的 Service 仍可报告 `ready`。订阅和占用由平台自己核对，不必计入。
- **控制与事件分开**。两个回调使用不同的 Binder 对象，避免业务事件让释放通知排队。两者仍共用进程的 Binder 缓冲区，因此事件须按 §13.3 限量。接收端回调只做快速分发。
- **同步方法**。`describe`、`getHealth`、`setRuntimeCallbacks` 和 `getResourceHolds` 从有界后台线程调用，并设等待上限。Binder 同步调用本身不能中途取消，因此每个 Service 同时最多占用一个线程。超时后将该 Service 标记为不可用，原调用返回前不再发起新的同步调用，其他 Service 不受影响。
- **占用查询**。只读取内存状态，恢复未完成时明确返回未就绪。无资源需求的 Service 返回空快照。

## 13. 目录刷新、代次与调度

### 13.1 目录刷新

Runtime 监听可获得的包安装、替换、卸载和组件启用状态变化，以所在 Android 用户为范围对变更包重查。变更期间暂停对旧条目的新派发。每次发现应用变化时重新校验 APK 描述符、系统身份、准入决定和标识归属，并核对智能体勾选时记录的归属。归属不符的勾选不能生效。Runtime 原子发布目录快照，使旧条目的描述符、Schema、绑定校验及路由缓存失效。快照变化产生 catalogRevision 和目录变更通知。

停用、移除或更换标识所有者时，立即停止相关订阅，丢弃未发出的事件，拒绝新请求和尚未派发的调用。处理和派发时均须核对收到请求时的授权，重新启用不能使旧请求生效。停用前已派发的调用可以完成。连接丢失时按 §13.2 处理。

包事件可能遗漏，因此启动时执行全量扫描，运行中定期复核，并在缓存过期后的重新发现或显式要求刷新时合并重扫。绑定故障也可触发相关包复核。

### 13.2 绑定与连接代次

- Service 绑定采用 unbound、binding、bound。调用方连接采用 connecting、connected、disconnected。每次新建连接或绑定分配进程内的新代次，代次随平台重建，无跨重启凭据语义。
- Service 升级时废弃旧缓存和绑定并增加绑定代次。卸载或在 Android 系统中禁用组件时解除绑定并结束未派发的请求。进程死亡时保留静态条目，将绑定置为 unbound、健康置为未知并增加代次，下一次请求按限流和退避策略重新绑定及校验 describe。未确认释放的资源仍按 §14.3 核对。
- 空闲断开由每个绑定自己的计时器触发，不扫描全部 Service。绑定完成以及每次请求绑定都更新最近使用时间。计时器到期后依次执行：
  1. 距最近使用不足一个空闲时间时，按剩余时间重新计时。
  2. 平台仍有该 Service 的调用、订阅或占用时，视为刚使用过，重新计时。
  3. 记下当前的使用次数，经该 Service 的同步调用通道查询 `getHealth`。
  4. `activeWork` 为 0，且查询期间使用次数没有变化时，在绑定状态的锁内置为 unbound，然后解除绑定。否则重新计时。
- 调用先进入在途表，再请求绑定，因此不会在第 2 步与第 4 步之间漏看。断开时间从最后一次使用算起，通常为一到两个空闲时间。
- 断开后代次失效，状态为 unbound 且没有失败原因，不进入退避，不触发占用核对。
- 尚未派发的旧代次请求结束为确定性错误。已派发且收到权威回执的调用按回执结算，否则报告结果未知。晚到回调按原调用和绑定代次隔离。
- catalogRevision 在同一 Runtime 实例内变化，客户端用连接重建或新实例信号使旧目录失效。

### 13.3 线程与并发

- 入口、连接和 Service 路由分别设置在途上限。平台满载直接拒绝，无业务等待队列。首次绑定、连接和转发线程等待有时间及数量上限。派发前检查剩余 deadline，派发后到期可尽力转发取消，不能据此释放资源。
- 接入线程只处理轻量封装。绑定、转发和阻塞 I/O 交给有界后台线程。业务事件使用独立的有界缓冲和调度配额，控制回调、取消和释放通知优先处理。发送端限制同一 Binder 上的未完成事件数，接收端避免在回调线程执行订阅业务。
- 目录重扫、描述符解析和绑定校验在有界后台资源执行。包事件合并处理，限制描述符大小、Schema 复杂度和读取时间。冷列表只读摘要，详情按需取用。

### 13.4 请求队列、等待与名额

本节说明 §7.2 在 Runtime 中的实现，修改相关代码时须保持这些性质。

**连接队列**

- 每个连接有一个串行队列，运行在共用的调用线程池上。队列中的任务不阻塞，需要等待的请求放入该连接的等待列表，由队列按到达顺序取出。
- 需要等待的情况有三种：Runtime 重启后尚未完成目录和占用的初步恢复、空闲后首个连接触发的目录刷新尚未完成、Service 信任配置正在刷新。
- 收到请求时先取得当时的授权，再入队。授权恢复不会使旧请求重新有效。
- 线程池拒绝时，只拒绝正在加入的任务。确认线程池接受后，才把队列标为运行中，这两步在同一把锁内完成，避免其他线程把任务交给一个不会运行的队列。
- 被拒的请求归还未读名额，并在送来它的线程上直接答复。该线程属于客户端通道，答复失败不能向外抛出。连接已关闭时只归还名额。

**唤醒**

- 每个连接同时最多有一个待触发的唤醒。唤醒触发时先清除登记，再检查是否还有请求在等，没有就结束。
- 是否需要唤醒由专门的标记表示，不从未读计数推断。
- 唤醒遇到线程池已满时，延迟 100 ms 再试，仍受“最多一个”的限制。
- 关闭连接时先标记关闭，再检查等待标记。队列则先写等待标记，再检查连接是否打开。两边因此至少有一方会清空等待列表，不会遗留请求。迟到的唤醒可能空跑一次，没有等待的请求时不再继续重试。

**调用状态**

- 调用分为待派发、已派发和已结束三种状态，在调用自身的锁内转换。取消、超时、断开、撤权和正常完成都通过同一个结束操作，只有第一个生效，由它答复一次、取消已登记的计时器并移出在途表。
- 派发和取消使用同一把锁。取消看到“已派发”时，`invoke` 已经发出。
- 绑定等待者附带“是否仍需要”的判断。等待名额用满时先清除已结束的等待者，仍无空位才拒绝。`jobRef` 的取消始终视为需要，客户端断开后仍会尝试转发，但不保证送达。

**默认上限**

| 项目 | 默认值 | 达到上限时 |
|---|---|---|
| 连接数 | 64 | 拒绝新连接 |
| 每连接尚未处理的请求 | 64，取消另有 16 个 | `RESOURCE_EXHAUSTED` |
| 在途调用 | 全局 256，每连接 32，每 Service 32 | `RESOURCE_EXHAUSTED` |
| 每连接同时进行的发现、健康查询和取消 | 16 | `RESOURCE_EXHAUSTED` |
| 调用线程池 | 8 个线程，128 个等待启动的连接队列 | 需要启动队列的请求返回 `RESOURCE_EXHAUSTED`。队列已在运行或等待启动的连接仍可接收请求 |
| 每 Service 等待绑定的操作，由调用、健康查询、`jobRef` 取消和占用核对共用 | 32 | 调用和取消返回 `RESOURCE_EXHAUSTED`。健康查询返回 `ok`，其中 `serviceHealth` 为 `unknown` |
| 单次绑定 | 5 秒，连续失败后间隔 200 ms 至 10 秒 | `SERVICE_UNAVAILABLE` |
| Service 空闲 | 5 分钟 | 查询 `activeWork` 后解除绑定，见 §13.2 |
| 平台等待单次调用 | 请求的剩余时间，最长 10 分钟 | 按到达截止时间处理。Service 收到的仍是请求原来的截止时间，可能更晚 |

默认值是初始设置，按 §20.3 的测量结果调整。发现、健康查询和取消不占在途调用名额，调用占满名额时仍可处理。它们与调用共用连接队列和调用线程池，入队时同样可能被拒绝。

## 14. 引用、事件转发与共享资源

### 14.1 引用和订阅

| 类型 | 实现要求 |
|---|---|
| SessionRef | 按调用方、项目和能力校验，由拥有者关闭或到期。可恢复性由 Service 声明 |
| JobRef | 包含 serviceId、jobId 和查询能力 queryCapability。Service 校验任务归属，管理结果保留期、取消和恢复 |
| ResourceRef | 可附媒体类型、大小和有效期。资源所有方核验调用方、项目、接收方及允许操作，无需向 Guest 暴露原始 URI 或路径 |
| SubscriptionRef | 包含过滤条件和期限。序号或游标用于识别缺口，仅在 Service 承诺时可按游标续接，否则重新读取业务快照 |
| InteractionRequired | 携带所需用户动作、受控的继续引用与有效期。用户处理后由 Service 重新校验上下文与许可 |

业务事件沿现有 Service 绑定和客户端连接转发。平台按订阅、权限和连接代次过滤。序号出现缺口时，调用方按契约续接或重读快照。接收方过慢时终止该订阅并报告原因，其他调用继续。退订、到期、撤权或断连后释放订阅缓冲。重订阅时重新授权。

### 14.2 占用登记与释放

1. **识别持有者**。受控 Harness 保证不同 Agent 不共用 sessionId。对没有 Agent 会话的本机独占调用，Runtime 按调用方连接分配内部会话标识，断连后新连接不能自动继承旧占用。Service 仍校验业务对象和权限。
2. **原子登记**。在同一临界区检查 `system.ui` 的持有者和活动动作。允许派发时登记资源、持有者、目标 Service、绑定代次和唯一 `holdId`，写入本地占用记录后再派发。每项独立占用使用新编号。确定未派发时撤回登记。取消不申请占用。停止和关闭类能力不声明 `exclusiveResource`，也不得借此执行新动作。
3. **随终态更新**。Runtime 先更新占用，再转发结果。`released` 表示本次占用已释放，`reserved` 表示保留占用但当前没有活动动作，`active` 表示仍在使用。缺少状态时按 `active` 处理并主动核对。调用成功或失败本身不决定是否释放。
4. **后续释放**。终态回执后仍保留的占用，由 Service 在实际释放时逐项调用 `onResourceReleased(holdId)`。Runtime 校验回调来源、当前绑定和记录归属，只删除匹配的占用。重复、过期和未知通知不改变其他记录。迟到的终态回调不能重建已释放的占用。
5. **失效保证**。Service 只有在旧任务无法再凭本次占用使用资源时，才能报告 `released`、发送释放通知或在就绪快照中移除该占用。旧任务恢复执行时仍须遵守这一约束。平台按 §14.3 核对异常占用，具体失效机制由 Service 实现。

### 14.3 重启与重新核对

Runtime 在本地保存一份小型运行记录，内容为当前占用和设备启动标识，不含业务数据。占用在派发前写入，释放后删除。

| 情况 | 处理 |
|---|---|
| Runtime 重启，记录为空 | 直接接受新的独占请求，不绑定任何 Service |
| Runtime 重启，记录中有占用 | 只绑定记录中身份相符、仍获准启用的 Service，注册新回调并调用 `getResourceHolds()` 核对 |
| Service 退出、升级或绑定断开 | 只核对该 Service 名下的占用，旧绑定的迟到回调无效 |
| Service 停用、移除、卸载或更换所有者 | 停止新派发，原占用继续按“恢复分配”核对。停用或释放标识不代表释放资源，不能用接替者的状态解除原占用 |
| 设备重启 | 启动标识不同，清空全部占用 |
| 占用记录缺失或损坏 | 核对所有已启用且声明该资源的 Service，同样受核对上限约束 |

- **核对范围**。占用长期无更新、释放通知缺失或连接状态不确定时，只核对相关记录。核对期间，冲突请求返回 `RESOURCE_UNCONFIRMED` 和 `not_started`。取消、停止及无关资源的调用照常处理。
- **核对依据**。Service 的就绪快照包含当前占用的 resourceId、holdId、callerId、sessionId 和 holdState（`active` 或 `reserved`）。尚不能确认旧任务或外部活动状态时返回未就绪。Runtime 导入就绪快照，合并核对期间收到的有效释放通知，再原子更新占用表。
- **核对超时**。达到时限或重试上限后，隔离故障 Service 的独占能力并记录诊断，保留未确认的占用。再次绑定或收到有效状态更新时重新核对。隔离只阻止新派发，不能撤销已派发的操作。
- **恢复分配**。有效释放回执、释放通知或确认原占用已解除的就绪快照可作为回收依据。Service 无法响应时，以其进程是否退出为准。已卸载且进程已退出时立即解除占用。进程已退出但仍安装时，仅在仍获准启用且归属相符时尝试重新连接并核对，超时未恢复则解除，反复崩溃不重新计时。进程仍在运行时保留占用。解除后原 holdId 失效，Service 重启后不得凭它继续操作。Service 打开的外部页面不作为保留占用的依据。最后一项占用解除后，其他持有者才能取得该资源。

## 15. 系统能力的 Android 实现

### 15.1 接口来源

| Service | Android 接口与限制 |
|---|---|
| 浏览器 | 打开链接可走系统 Intent。会话、标签页、导航和事件依赖浏览器开放接口，UI 操作仅限获准可见范围 |
| 相机 | 原生相机界面与拍摄 Intent。模式、镜头等私有设置依赖相机应用开放接口 |
| 相册 | 用户选图优先系统 Photo Picker，按授权读取或写入 MediaStore，第三方相册私有操作需应用接口 |
| 设置 | 用公开 Settings Intent 打开页面，写入限公开 API、权限及用户确认 |
| 备忘录 | 通过应用开放接口读写，UI 仅适用于已授权的可见操作。写入带 expectedVersion |
| 日历 | 通过 Calendar Provider 的授权接口或系统编辑 Intent，变更详情按授权重新读取 |
| 应用功能（规划） | [AppFunctions](https://developer.android.com/ai/appfunctions) 适用于 Android 16（API 36）及以上，官方概览仍标为实验性预览 |

**应用功能的版本与权限（规划）**

- API 36 起，按 [AppFunctionService](https://developer.android.com/reference/android/app/appfunctions/AppFunctionService#SERVICE_INTERFACE) 的 Action `android.app.appfunctions.AppFunctionService` 和绑定权限 `BIND_APP_FUNCTION_SERVICE` 识别候选服务。声明不能证明功能已登记。
- 系统 [AppFunctionManager](https://developer.android.com/reference/android/app/appfunctions/AppFunctionManager) 从 API 36 提供 `executeAppFunction`，从 API 37 才提供 `searchAppFunctions` 和 `observeAppFunctions`（`AppFunctionObserver`、`AppFunctionObservation`）。API 36 计划通过 [AndroidX 的 AppSearch 查询实现](https://android.googlesource.com/platform/frameworks/support/+/5ea3a810bcc930220d48736513fae71a73fc8cbe/appfunctions/appfunctions/src/main/java/androidx/appfunctions/AppFunctionManager.kt#729) 读取登记，安装广播后定时复查。API 37 起可另行订阅系统变化通知，收到后立即复查。
- AOSP [Android 16 初版](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-16.0.0_r1/core/res/AndroidManifest.xml#8509) 的 `EXECUTE_APP_FUNCTIONS` 为 `internal|privileged`，普通安装无法取得。按特权应用预装时还要配置[特权权限白名单](https://source.android.com/docs/core/permissions/perms-allowlist)。该版[跨应用调用校验](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-16.0.0_r1/services/appfunctions/java/com/android/server/appfunctions/CallerValidatorImpl.java#76)未另查调用方白名单。
- [Android 16 QPR2](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android16-qpr2-release/core/res/AndroidManifest.xml#8761) 启用 `app_function_access_api_enabled` 时，权限级别改为 `normal`。同时启用 `app_function_access_service_enabled` 时，[跨应用执行](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android16-qpr2-release/services/appfunctions/java/com/android/server/appfunctions/CallerValidatorImpl.java#163)还要检查访问授权，受设备白名单和用户决定约束。目标系统按 §21 核实。

### 15.2 相机

- 由宿主前台 Activity 协调原生拍摄 Intent。宿主先创建受控输出 content URI，向获选相机组件授予完成拍摄所需的最小临时权限。后台无法直接启动 Activity 时返回 InteractionRequired，引导用户经宿主可见入口继续。
- Activity 返回成功后，Service 验证输出归属、存在、非空、可读和媒体类型，随后发布 ResourceRef。取消、启动失败或校验失败时撤销临时授权并清理未提交输出。
- 断连后 Service 继续管理由用户操作的拍摄和输出。拍摄结束、取消或过期后，先确认原生界面不再占用资源，再通知 Runtime 释放本次 holdId。`camera.open` 不跟踪相机界面何时关闭，启动成功后即释放。
- 相册或 OCR 读取照片前，资源所有方核对调用方、项目、接收 Service、允许操作与有效期。

## 16. AVF Guest 接入

- **Runtime Client**。CLI、SDK 和 MCP 共用，负责请求封装、协议版本、取消转发、回调分发和错误映射。
- **Guest Bridge**。随虚拟机镜像部署和启动，统一管理跨虚拟机连接、复用和重连，转发调用、回执、业务事件与目录通知。
- **虚拟机生命周期**。由系统管理。Runtime 只根据跨虚拟机连接的建立和断开调整自身状态，不启动、停止或保活虚拟机。
- **目录同步**。Runtime 可向支持通知的连接推送目录变更及 catalogRevision，Bridge 只转发通知，Client 据此失效能力与 Schema 缓存。MCP 支持工具列表变更通知时，适配器转发变更提示，由客户端重新执行 tools/list。链路或客户端不支持推送时，Client 在重连、显式刷新、缓存到期或能力不可用时重新 discover。新增 Service 无需重新编译 Bridge、CLI、Runtime Client、MCP 或 Harness。
- **控制通道**。Binder RPC over vsock 是待验证的跨 VM 传输候选，指用户空间 Binder RPC 会话，底层可使用 virtio-vsock。Android 本机 Binder/AIDL 使用内核 Binder。独立 Host Gateway 和自研 RPC 为备选。
- **数据通道**。大文件按需使用专用通道，调用封装只携带受控引用、大小、访问方式和有效期。virtiofs 的可用性、访问隔离和实际数据路径需目标设备验证。
- **其他应用里的 Agent**。复用 Guest 的帧协议和本地套接字，不经过虚拟机。Agent 提交自己生成的口令，受信应用按当前证书和包名接入，普通应用首次申请时产生待处理申请和随机配对码。用户在管理界面核对配对码并选择 Service 后，授权绑定到口令和内核给出的 UID，自报名称不参与判断。管理接口是单独的 Binder 组件，使用单独的签名级权限。协议见 `contract/wire/README.md` 的「配对」一节。
- **本机接入**。Android 本机的 Agent 能力调用和事件统一经 RuntimeService 代理。平台不向调用方分发下层 Service 的 Binder 接口。

## 17. MemoryService 的记录与索引

MemoryService 的 SQLite 记录层保存业务记录、稳定记录 ID、版本及全局或项目范围等元数据，是持久化和数据恢复依据。AgentMemorySearch 使用 Zvec 执行向量检索，按记录 ID 关联向量和过滤信息。记录提交后由 MemoryService 更新索引。索引缺失、损坏或升级时，可由 SQLite 记录重建。查询结果回查记录层并校验版本和可见范围。索引落后或重建时的健康与查询行为由 MemoryService 契约规定。

## 18. 运行观测

运行事件覆盖目录刷新、条目拒绝、连接、绑定、空闲断开、派发、完成、超时、取消、限流、占用申请、释放与核对，借助 requestId 关联诊断。指标按接口、Service、Capability、协议版本和结果码聚合，关注请求量、绑定等待时间、耗时、活跃连接数、事件积压、资源核对耗时和各类拒绝次数。运行事件用于诊断和指标采集，业务恢复不依赖平台事件，业务审计留在下层。日志省略业务正文、密钥及敏感路径。

**Service 监控。** 诊断快照提供下列内容，由管理页显示。平台只显示和提示，不据此停止、断开或重启 Service。监控只用平台已经掌握的信息，读取快照时不连接 Service，也不向它查询，所以打开管理页不影响 Service 的运行。

| 内容 | 来源 | 限制 |
|---|---|---|
| 最近使用 | 平台最近一次为请求取用绑定的时间 | Runtime 重启或 Service 更新后重新记录 |
| 未做完的工作 | 空闲检查和健康查询得到的 `activeWork`、查询时间，以及连续不为 0 的时长 | 时长从首次查到算到最近一次查到，实际可能更久。Service 一直有人使用时平台不做空闲检查，因此可能没有数据或数据较旧 |
| 进程 | 最近一次连接到的进程是否仍在 | 本次 Runtime 启动后没有连接过时未知 |
| 意外退出 | 最近 1 小时内，进程在连接期间退出的次数 | 断开后被 Android 回收属于正常情况，不计入 |
| 调用方的连接 | 每条连接的调用方、持续时间和在途调用数 | 只列当前连接 |

**日志。** 平台在内存中保留最近 1000 条运行日志，序号在一次运行内逐条加 1。读取端用 `IRuntimeDiagnostics.getLog(after)` 只取新增的部分，管理页据此连续显示。每次调用答复后记一条，含调用方、目标能力、结果和耗时，不含请求和结果正文。派发、开始绑定、开始核对占用和取消答复这几类中间步骤只写入 logcat。管理页发现序号不连续时，标出缺少的条数。Runtime 进程被强行停止时，尚未读取的日志随之丢失。

管理页在两种情况下给出提示：未做完的工作持续超过 30 分钟，可能漏报了结束；1 小时内意外退出达到 3 次。

**Service 作为调用方。** Service 通过客户端 SDK 调用其他 Service 时，对平台来说就是一个调用方，它的连接、进行中的调用和日志都能看到。平台根据 Binder 确认的包名识别应用，再对照目录标出这个应用提供哪些 Service，不采用调用方自报的名称。识别有三处限制：

- 只能确认到应用。同一应用有多个 Service，或由应用界面发起调用时，无法区分具体是哪一个。
- 内层调用和它所属的外层调用分别列出，平台不记录两者的对应关系，原因见 §7.5。
- Service 之间不经过平台的直接连接，平台看不到。

## 19. 准入与安全

### 19.1 提供服务的应用

统一 Action 只提供枚举入口。Runtime 从 Android 系统核实包名和当前签名证书，以两者确定允许范围和标识归属。UID 用于核实本次安装身份，重装后可能改变。签名轮换历史、显示名和描述符都不能证明归属。

- **自动启用。** 与 Runtime 同签名、证书在固定列表 `trusted_service_signers` 中，或符合调试版动态信任配置 `capability_runtime_trusted_signers` 的应用无需首次确认。正式版固定列表默认为空，`dynamic_service_signers` 默认为关闭。上述来源均不能绕过停用决定、标识归属和智能体授权。
- **用户允许。** 「提供服务的应用」展示应用名称、包名、当前签名证书 SHA-256 指纹、各 Service 的名称、说明和能力列表。确认前提示名称和说明由开发者填写，Service 能看到智能体发给它的内容，同签名更新新增的能力会直接可用。停用和移除记录前分别说明 §4.3 中的后果。
- **勾选范围。** 允许应用提供服务和允许智能体使用服务是两项决定。用户可以只允许应用。若同时选择智能体，只追加该包当前可用的 Service，跳过被占用的标识。每项勾选都要记录 `serviceId` 和当时的归属，普通配对、受信应用和可恢复的撤销记录都遵守此规则。

### 19.2 管理接口

管理页显式绑定 `AgentAccessService`，由 `IAgentAccess` 读取快照和提交决定。组件和每次调用都检查签名级权限 `com.kylinos.ai.capability.permission.MANAGE_AGENTS`。套接字和诊断接口不能提交决定。

`getSnapshot()` 读取管理快照。长度不超过 65,536 个 UTF-16 代码单元时，直接返回完整 JSON。超过时返回含随机令牌 `snapshotToken` 和总长度 `length` 的 JSON 对象，管理页通过 `String snapshotPart(String token, int offset)` 分段读取。每次读取都检查 `MANAGE_AGENTS` 权限，令牌仅用于区分快照。

- 从 `offset = 0` 开始，后续偏移量等于已收到的 UTF-16 代码单元数。每段长 65,536，末段取剩余部分。管理页只拼接同一令牌的内容，收齐并核对总长度后才解析。
- Runtime 在内存中最多同时保留 4 份大快照，单份上限为 8,388,608 个 UTF-16 代码单元，合计上限为 16,777,216。各份独立保存，读取末段后立即释放，未读完的从创建起 15 秒后失效。达到上限时拒绝新的大快照，已有读取不受影响。
- 超限、读取失败、令牌失效或偏移量越界时返回空串。管理页遇到空串、长度异常或连接中断时丢弃本次结果，下次刷新从 `getSnapshot()` 重新开始。权限不足仍抛出 `SecurityException`。

完整快照的 `schemaVersion` 为 3。与 Service 准入有关的字段如下。

| 字段 | 含义 |
|---|---|
| `serviceRevision` | 字符串。打开确认页时记下，提交 `decideService` 或 `editAgent` 时原样传回，不能用后台刷新后的值替换 |
| `serviceError` | 无错误时为空。`full` 表示记录已满，`failed` 表示保存失败，`corrupt` 表示记录损坏或版本不明 |
| `serviceApps[]` | 每个应用含 `packageName`、整数 `uid`（已卸载为 `-1`）、`certificate`、`name`、`state`、布尔值 `automatic` 和 `services`。状态分别为 `pending`、`enabled`、`disabled`、`missing` |
| `serviceApps[].services[]` | 静态声明，含 `id`、`name`、可选的 `description`、字符串数组 `capabilities` 和布尔值 `occupied`。占用提示只针对相应 Service |
| `appRequests[]` | 等待处理的应用申请，含 `id`、`name`、`uid`、`packageName` 和 `certificate`，没有配对码。允许时用 `editAgent` 的 `trust`，拒绝时用 `deny`，配对码传空串。 |
| `supportsPicker` | 能否在应用申请之前手动添加受信应用。正式版 Runtime 看不到尚未连接的应用，因此为 `false` |
| 顶层 `services[]` | 只列已启用、可路由的 Service，每项另带 `packageName` 和 `certificate`，供智能体授权时核对 |

~~~aidl
String decideService(String revision, String action, String packageName, int uid, String certificate, in String[] agentIds);
String editAgent(String revision, String action, String id, String code, int uid, String certificate, in String[] serviceIds);
~~~

- `decideService` 的 `action` 为 `allow`、`disable`、`enable` 或 `remove`。仅 `allow` 可以传入要追加勾选的 `agentIds`，其余传空数组。
- `editAgent` 的 `action` 为 `allow`、`change` 或 `trust`，`id` 依次为申请编号、智能体编号或应用包名。仅 `allow` 传配对码 `code`，仅 `trust` 传应用的 `uid` 和 `certificate`。不用的字符串传空串，UID 传 `-1`。`serviceIds` 为勾选的服务。
- 提交时 Runtime 校验 `revision`。允许应用提供服务或将应用设为受信时，还须以 Runtime 自身身份重查包名、UID 和当前签名证书，逐项比对。应用已卸载、被替换或快照已失效时拒绝决定，管理页刷新后由用户重新核对。
- 返回值沿用 `done`（成功）、`gone`（决定已失效）、`failed`（保存失败）、`full`（已达上限）、`invalid`（选择无效），另有 `occupied`（标识已被占用）和 `partial`（应用已允许，智能体勾选未保存）。

### 19.3 允许记录与服务归属

Runtime 在私有目录 `no_backup/services.json` v1 保存应用的准入决定和标识归属。`apps` 中每项记录包名、当前签名证书、准入状态和已占用的 `serviceId` 列表。最多 128 个包、512 个标识，达到上限时提示用户移除不再使用的记录。

记录带 SHA-256 校验，写入临时文件并同步后原子改名。记录损坏或版本不明时，Runtime 暂停自动启用，所有应用退回“待允许”，用户须逐包核对并重新允许。扫描时不会覆盖原文件或清空智能体勾选。用户重新允许应用时，先清除无法核实归属的勾选。恢复状态随记录保存，重启不会重新放行未经确认的应用。

`agents.json` v4 中，有效授权和可恢复的撤销记录以 `serviceId` 查询共享的 `serviceOwners` 表。表中保存勾选时的 `packageName` 和 `certificate`，与授权一起原子写入。只有表中身份、当前标识归属和系统核实的应用身份一致，且服务已启用，勾选才生效。恢复接入也要遵守这一条件。

| 决定 | 写入顺序和失败处理 |
|---|---|
| 允许并勾选 | 先保存应用允许记录，成功后再保存智能体勾选。第一步失败不放行。第二步失败返回 `partial`，保留应用允许，提示到「智能体接入」补选 |
| 移除记录 | 先清除并保存智能体勾选，再删除允许记录并释放标识。第一步未成功不释放，第二步失败时原标识仍保留 |
| 停用 | 保存失败时明确提示未保存，不能将这次操作报告为已保存 |

Runtime 只读取 v4 格式的 `agents.json`。如果记录损坏、版本缺失或版本不符，Runtime 不授予访问权限，不自动启用服务，也不覆盖原文件。

### 19.4 调用方与智能体授权

- Service 组件使用由受信宿主持有的签名级绑定权限，并在 SPI 边界核验约定的 Runtime 调用身份。Service 只接受 Runtime 转发的调用，仍须校验业务对象与操作权限。
- Runtime 对发现、详情、调用和取消分别应用调用方授权，目录和诊断输出按调用方权限过滤。
- Runtime 不维护 Service 内的应用名单和操作权限。以 §8.2 的规划为例，允许使用应用功能 Service 后，仍须单独勾选目标应用。
- **Service 内授权的沿用（规划）。** 重新配对或恢复接入后，新的 `callerId` 默认须重新勾选。只有新旧来源在同一用户下均有经核实且相同的 `callerPackageName`（§12.1）时，才可提示用户核对并确认沿用。包名仅供提示，不能自动授权，也不能凭可能自报的名称沿用。沿用仅涉及用户确认的勾选项，不转移 C13 所列对象。
- Runtime 根据 Android 本机调用身份或宿主管理的 Guest 连接确认 callerId。目前信任受控 Harness 分配的 sessionId。sessionId 与 projectId 只表明上下文，不能单独授予权限。
- 其他应用里的 Agent 由用户按配对或整个应用授权，范围以 Service 为单位，对发现、健康查询、调用和取消同时生效。Runtime 为每次授权生成新的 callerId，不授予诊断权限。撤销或缩小范围后，新请求和尚未发出的事件立即停止，已派发的调用可以完成。之后重新允许，不恢复原来的订阅。请求进入 Runtime 时记下当时的授权代次，处理和派发时核对，停用期间收到的请求不会因为重新允许而执行。决定按顺序执行，前一项在所有连接上生效后才处理下一项。Runtime 只保存口令摘要，记录损坏或版本不明时按未授权处理。
- 只有持有 `MANAGE_AGENTS` 的管理应用能通过 `IAgentAccess.restore` 恢复已撤销的授权。Runtime 按原编号查找撤销记录，沿用已核对的口令摘要、UID、名称和最后勾选的 Service，分配新的 callerId 和每项 Service 的授权代次。旧编号和同一口令的待处理申请同时失效。重新配对获批也会取代撤销记录。首次拒绝不产生可恢复记录。
- 没有 `ACCESS_RUNTIME` 权限的应用绑定独立组件 `AppRuntimeService`，它不要求权限，由 `app_access` 控制，默认开启。Runtime 从 Binder UID 核实包名和当前签名证书，核实方法与受信应用相同，客户端则核对 Runtime 是定义访问权限的包，双方身份都由系统提供，因此不需要口令和配对码，正式版也可以开放。首次连接产生申请，等待期间不保留连接，SDK 每 2 秒查询一次。允许后写入受信记录，与同一应用里经套接字接入的 Agent 共用 callerId 和连接名额。
- 应用申请沿用配对申请的限额和 5 分钟有效期。拒绝、过期和移出名单按包名与证书记录，只有带 `renewAccess` 的连接才能重新申请。已撤销的应用不能重新申请，只能由用户恢复。每个 UID 同时最多 2 个、合计最多 6 个连接请求在处理，避免占满 Binder 线程。
- 撤销后，Runtime 等已派发的调用结束再断开，并通过 `IRuntimeClientCallback.onDisconnected` 通知客户端。
- 调试版 Runtime 只额外声明 MAIN / LAUNCHER 应用查询。管理页从当前用户的桌面应用中选择，显示包名及当前签名证书 SHA-256，确认时按 §19.2 核对身份。管理快照的受信条目使用 `packageName`，已核实身份的普通配对使用 `pairedPackageName`。两类条目均带 `certificate` 和 `trusted`。
- 每次接入从内核 UID 重新查包，限定当前用户、独立应用 UID、唯一包、无共享 UID 声明、反查 UID 一致、只有一张当前签名证书。不使用轮换历史或提供服务的签名配置。shell、身份不明或证书不符时无免配对权限，原入口拒绝的隔离进程仍被拒绝。同包同证书重装沿用受信和撤销状态。不同用户互不继承。
- 添加时以包名和证书归并配对记录，只有配对时未能核实应用身份的记录按当前 UID 归并。清除待处理申请，以新选择替换原服务。任一可归属的配对已撤销时，新记录也保持撤销。普通配对确认时重新核实并保存已知身份，不能另建授权绕过受信名单。同一口令已有明确身份的授权或撤销时，身份不明的新申请不能覆盖它。已知签名的拒绝和撤销记录按摘要、包名和证书区分，另一签名获批不会清除原签名的撤销记录。全部旧 callerId 一同失效，按原有策略停止新调用和订阅。一个受信应用共用一个 callerId。恢复生成新编号，移出后删除该项记录，旧授权不会复活。
- 普通配对的有效授权、撤销历史各限 64 条，原字段合计限 128 KiB。另留 64 KiB 给配对身份信息，64 KiB 给至多 32 条受信记录（含撤销），24 KiB 给摘要、校验和及封装。受信记录没有口令摘要，明确标记 trusted。服务归属规则见 §19.3。
- 撤销立即生效。写入失败时标记 unsaved，在同一把锁内重试当前状态。每项有效受信授权在写入主文件前先为新 callerId 同步写入独立许可文件。撤销时先删除许可并同步目录，再写主文件，无需在空间紧张时新建撤销日志。重启时主文件和许可内容必须同时匹配，缺失或损坏的许可按已撤销处理。恢复仅在写入成功后生效。
- 接入程序只在新建口令时自动申请，已有口令启动时先查询。收到 `revoked` 后每 5 秒发一次带 `checkOnly: true` 的 `pair` 帧。即使摘要已淘汰也不能创建申请。已有授权时在同一连接上继续握手，通知客户端刷新工具。业务调用只用收到它时的连接，断线期间的调用不能转到新连接。显式重申请用 `renew: true`，仍须核对配对码。
- 本地套接字的名称可能被其他应用在 Runtime 未运行时占用，Agent 尚不能验证 Runtime 的身份，因此该入口只在调试版开放。正式版开放前须补充反向验证。
- 该入口依赖应用之间的本地套接字连接。SELinux 处于 Enforcing 时，系统默认策略拒绝这种连接（`connectto`），目前只在 Permissive 设备上验证过。要用于 Enforcing 固件，须由系统策略放行到 Runtime 的连接，或改用系统允许的传输方式。
- 复杂租约、Guest 实例证明、完整身份体系，以及会话和项目范围的校验在功能完成后的安全加固阶段处理。

## 20. 验证方案

### 20.1 功能验证

| 场景 | 验收条件 |
|---|---|
| 版本兼容 | 新 SDK 配旧 Runtime、旧 SDK 配新 Runtime 时原有能力可用。范围没有交集时双方得到稳定的原因。未知取值只停用对应能力 |
| 目录与接口 | 在等价准入条件下，Android 和 Guest 客户端发现并调用同一能力。版本不匹配、目标未知及参数错误有稳定回执 |
| 连接和健康 | 连接已建立时可观察 Service 报告 busy 或 not_ready。断连重建后，旧代次回执无法影响新请求 |
| 调度、超时和取消 | 平台满载立即返回 RESOURCE_EXHAUSTED。业务执行阻塞时仍能收到取消信号。派发前超时与派发后未知可区分，取消受理不替代最终结果。 |
| 长任务与恢复 | Service 持久化任务后丢弃首次 accepted 回执。重启 Runtime，使用新请求编号和原幂等键重提，只产生一个任务并返回原 JobRef。同键不同参数返回冲突。 |
| 组合与数据通道 | 组合能力部分完成时，调用方收到执行影响和业务结果。跨 VM 大文件引用与流量路径在目标设备验证 |
| 记忆索引 | 使用现有数据验证索引可重建，结果按记录版本和访问范围校验 |
| 应用功能授权（规划） | 用不同 `callerId` 验证列表、用法和直接执行均隔离，共用编号时勾选一致。重配或恢复后不自动沿用。目标包名相同但签名不同、确认期间撤销 Service 内授权均拒绝执行。敏感操作逐次确认，写入超时不重发 |

- **请求顺序与取消。** 暂停目录刷新，在同一连接上依次发出调用和取消，恢复后确认调用被撤销且 Service 未收到。在等待期间撤销授权再重新允许，确认原请求被拒绝。
- **满负荷。** 占满调用线程池后发送请求，确认每个请求都收到一次 `RESOURCE_EXHAUSTED`，已排队的请求全部完成，名额恢复后连接可正常使用。建立并关闭多个有等待请求的连接，确认没有残留的定时任务。
- **冷启动等待。** 让 Service 停在绑定阶段，占满等待名额后取消、超时或断开这些调用，确认新调用可以等待，绑定完成后已结束的调用不会派发。
- **空闲断开。** 空闲后解除绑定且没有失败原因，再次调用成功。分别在有在途调用、订阅、占用、已超时仍在执行的调用、未完成的任务和业务会话时确认不断开，结束后确认断开。漏报结束的任务到期后断开。查询 `activeWork` 期间到来的调用必须正常完成。`getHealth` 没有答复时保持绑定。
- **等待连接。** 创建客户端后立即调用，确认连上后按发起顺序完成。平台更新期间发起的调用在重新连接后完成。没有连上时在时限内返回 `not_started`。等待用户允许和被拒绝时立即失败。
- **Service 之间的调用。** 外层超时前，内层先结束，外层能答复失败原因。取消外层后内层停止。内层收到外层的 `sessionId`。外层已取消或没有剩余时间时，内层不执行。
- **监控。** 查看诊断不绑定 Service，也不调用它的 `getHealth`。未做完的工作在查到后显示，结束后清除。连接期间结束进程计为意外退出，断开后结束不计。一个 Service 调用另一个时，管理页能看到它的连接和这次调用，并标出它提供的 Service。快照不含请求和结果正文、会话标识。
- **并发测试方法。** 用闩锁固定先后，不依赖等待时间。撤掉对应修复后测试须失败。
- **跨 Service 独占。** 用两个模拟 Service 验证 §6.2。甲持有 h1 时，乙收到 `RESOURCE_BUSY`，下层调用次数不变。甲执行动作取得 h2，期间并发冲突动作被拒。释放 h2 后甲可以立即继续，乙须等 h1 释放才能进入。仅下层忙碌时返回 `SERVICE_BUSY`，本次占用无残留。
- **旧操作权失效。** 暂停持有资源的模拟任务，让占用核对超时。确认冲突请求返回 `RESOURCE_UNCONFIRMED`，无关查询正常。确认原占用失效后，将资源分配给乙，再恢复旧任务。旧任务不得凭原占用产生新的资源操作，迟到回调不得改变乙的占用。分别覆盖绑定正常但任务阻塞和绑定中断两种情况。
- **回调与重启。** 验证重复、迟到或丢失的释放通知不会误删其他占用，核对期间已释放的占用不会重新出现。取消受理或超时后，尚未确认释放的占用仍然有效。平台重启且记录为空时不绑定无关 Service。有记录时只核对涉及的 Service。记录损坏时执行完整核对。覆盖 Service 卸载、外部 Activity 仍在运行和设备重启场景。
- **调用与事件。** 验证本机和 Guest 均经平台转发，调用方自填身份不能覆盖宿主 callerId。模拟慢订阅者与事件洪峰，确认取消和释放可送达，序号缺口可检测。验证没有 Agent 会话的本机调用与 Agent 占用互斥。
- **重试规则**。在派发后中断连接，分别确认只读能力可直接重试、可安全重试的写入不产生重复记录、不可重试的操作不会被自动再次执行。核对失败回执的三种 execution 值及缺省行为，未说明执行影响时不得当作未执行。
- **交互模式**。在同一 Session 内执行多次调用并关闭。用 Batch 验证逐项回执及部分失败。比较 Job 受理和最终结果。候选 Subscription 可用声明的事件源验证订阅、事件缺口、退订，以及断开后重新订阅并读取当前状态。
- **相机**。接入时验证打开界面仅有启动回执、拍摄成功返回有效 ResourceRef、前台要求、用户拒绝或取消、异常清理，以及相册或 OCR 获准后在 Host 读图。检查预览帧在 Service、Runtime 与 Guest 通道均无转发。

### 20.2 扩展机制验证

1. **零编译依赖**。检查 Runtime 构建依赖图与 APK 中的接口，确认仅有通用 Contract，未链接任何业务模块。检查 Manifest 按统一 Action 查询。记录 Runtime 和通用客户端构建标识，供后续步骤比对。
2. **冷发现与允许**。空目录时 `discover` 返回空集合。用另一把测试密钥签名并安装 OCR。核对管理页声明、证书和默认空选，确认待允许时不启动、不绑定，智能体无法发现、查询健康或直接调用。分别验证只允许应用和同时勾选智能体。包内有多个 Service 时，勾选只覆盖其中可用的服务。首次调用才建立业务绑定。
3. **独立升级**。同包同证书更新 OCR，改变显示名并新增能力。原勾选继续生效，新增能力无需再次确认。移除能力后，用旧缓存调用返回确定性不可用。分别验证目录通知和主动刷新。SPI 主版本不同须说明原因，次版本不同仍可兼容。
4. **停用与重启**。分别在有待派发请求、在途调用、订阅和独占资源时停用。核对 §13.1 的请求和事件处理，资源仍按 §14.3 核对。重启后停用仍有效。重新启用保留勾选，不恢复旧请求和订阅。另测系统禁用组件、漏收包变更事件后全量重扫、重启后重建目录与按需绑定。
5. **归属与重装**。先启用甲，再让乙声明同一标识。确认甲继续可用，乙提示占用。停用或卸载甲不能让乙接替，同证书装回甲恢复原状态。移除甲记录后让乙取得标识，原智能体须重新勾选。另测同包换证书和密钥轮换，须重新允许，可直接接替但不能继承勾选。覆盖普通配对、受信应用、撤销后恢复及自动启用来源。
6. **确认期间发生变化**。打开确认页后更新、替换或卸载应用，检查过期决定被拒绝并刷新。分别改变包名、UID、证书和 `serviceRevision`，再在绑定前替换组件，确认不会向新应用派发原请求。
7. **持久化失败**。在模拟器上分别注入记录截断、校验失败、未知版本、写入失败及两次保存之间的进程退出。核对 §19.3 中的处理，尤其是 `partial`、停用失败提示、移除中断后的归属。验证 128 个包和 512 个标识各自的上限提示。
8. **记录损坏或版本不符**。分别用损坏的文件和校验正确但版本未知的文件启动 Runtime。核对智能体不能使用服务，扫描不会自动启用服务或覆盖原文件。
9. **故障隔离**。并行调用 OCR 与另一个 Service，分别使 OCR 在派发前及派发后不可用。核对确定性错误与结果未知、旧回调隔离、其他 Service 正常响应。验证损坏或超限的描述符、缺少绑定权限和不兼容 SPI 均不进入路由，诊断可定位原因。
10. **应用功能登记（规划）**。保持 Runtime 和应用功能 Service 不变，安装、升级和卸载第三方应用，核对 Runtime 目录不变。模拟漏收广播、延迟登记和升级前后清单相同，验证 §8.2 的等待上限、提示和恢复。新增功能延迟出现、同一标识的功能定义改变均须先确认，空结果不触发界面操作。

### 20.3 性能测量

在目标设备配对测量本机统一代理和 Guest 接入，记录设备、镜像、构建和传输配置，区分冷绑定、首次握手与暖连接复用。测量结果用于确定预算。

| 对象 | 测量内容 |
|---|---|
| 目录 | 空目录与多 Service 冷发现、单包刷新、全量重扫、详情读取的耗时，扫描时启动的 Service 进程数，描述符缓存占用，包变更到宿主目录及 Guest 工具列表可见的时延 |
| 调用 | 首次 describe 校验、短同步调用、异步受理和大数据传输的往返次数，端到端 p50/p95/p99，宿主绑定等待与转发耗时，下层执行耗时，吞吐，CPU/内存 |
| 空闲断开 | 绑定、断开后缓存和进程结束三种状态下的内存占用，进程仍在和冷启动时重新绑定的耗时，用于确定空闲时间 |
| 并发 | 逐步增加并发时的在飞数、限流、背压、尾延迟，取消响应与资源回收时间，单 Service 故障对其他请求的影响 |
| 组合下沉 | 使用相同语义和输入，对比组合下沉与逐步 RPC 的次数和耗时 |
| 事件转发 | 到达时延、缓冲上限、断连回收时间，慢订阅对取消和资源释放通知的影响 |
| 独占操作 | 资源冲突拒绝时延、占用记录写入耗时、重启核对及确认释放到可重新分配的时延 |

业务等待和传输耗时分别记账。

空闲断开在麒麟100 上的首次测量（2026-12-31，测试用 Service，各 15 次，取中位数）：已绑定时调用一次约 2 ms，断开后进程仍在约 37 ms，进程已结束约 200 ms。测试用 Service 几乎没有初始化工作，真实 Service 冷启动会更慢。该设备关闭了进程冻结（`use_freezer=false`），断开后的进程只作为缓存进程等待回收，在被回收之前仍可运行。空闲时间暂定 5 分钟，待真实 Service 接入后按其冷启动耗时和内存占用调整。

## 21. 待实机确认的实现事项

- 验证 Binder RPC over vsock 的可部署性，以及跨 VM 接口复用、身份映射、错误、取消和断连语义，再确定宿主是否独立部署接入组件。
- 在目标 Android 版本和用户范围验证 Action 可见性、签名权限及包事件覆盖。核对 JSON 描述符和 JSON Schema 的 APK 内解析、AIDL 兼容性与现有 Service 改造成本。联调前确定 Schema 方言、Parcelable 定义和完整错误码表。
- 验证幂等任务的原子受理、判重有效期、JobRef 查询与重启恢复。确定各能力的业务保留期和 MCP 工具列表变更支持范围。
- 测量并发、转发、绑定等待、取消与超时开销，确定在途上限、报文和事件缓冲预算。
- 确定占用核对时限和重试上限。验证释放通知与快照并发到达时的一致性，以及进程退出后等待 Service 恢复的时限。
- 相机接入时验证前台启动、原生确认、输出 URI 授权与清理、ResourceRef 最小授权交接，以及相机 Activity 在 Service 退出后的状态核对。
- 应用功能 Service 预装后，核对 §15.1 的权限实际授予情况、所需白名单和用户授权，验证能否发现并执行第三方应用的功能。检查包可见性、安装后能否自动查到登记、API 36 的 AndroidX 查询和 API 37 起的系统变化通知是否可用。实测安装、升级到登记可见的时延，确定 §8.2 的复查间隔和等待上限。
- 验证 virtiofs、统一连接上的事件转发、订阅缺口与续接规则。确定引用有效期、回收规则及 MemoryService 索引滞后期间的读行为。

## 附录 A · 现有架构依据

agent-memory-service 的 android/README.md 将实现表达为“签名 Android Service → Binder 合约 → Rust 核心 → SQLite WAL/Zvec 索引”，并区分服务 APK、管理 APK、测试 APK 和 native 向量路径。android/src/lib.rs 的 Request/Action、服务端 AIDL 的 execute 及 AndroidManifest.xml 的签名权限证明了一个可注册为下层 Service 的实现形态：它有自己的业务操作、字段限制、版本冲突、存储和测试边界。它不定义 RuntimeService 的通用能力模型，也不应被画成平台固定下游。

核对版本为 agent-memory-service Android main@42912f2458c461a7681765cb0affd31f55e7be77；legacy/linux 为历史分支。项目未提供 PNG、drawio 或 Mermaid 架构图源文件，因此本文采用 README 和代码体现的“Service 壳—核心—存储/索引”上下层表达，在平台图中将其抽象为可插拔 Service 实现。

早期架构图参考文件为 docs/RuntimeService架构图.mmd 和 docs/RuntimeService架构图.svg，以 §2.1 内嵌图为准。Guest 传输与大文件数据通道仍需实机验证，本文未执行设备测试。

## 附录 B · 编写依据

- [[麒麟100-系统级Agent和记忆库设计]] §2–3：采用宿主常驻、AVF Guest Bridge、控制面与数据面分离、特权留在宿主的边界；未把其 MemoryService 业务协议提升为平台契约。会话管理和虚拟机托管的归属以本文 §1 为准。
- [[麒麟100-系统级Agent和记忆库设计]] §4.1–4.4：采用单路唤醒、作用域与显式/闲时处理的背景约束；在本文只保留为可选 Service 的例子，不把 AgentMemorySearch/FusionSearch 设为固定依赖。
- 知识库 AIOS架构设计研究.md §2“最小系统对象与职责边界”、§5“用一个故障场景检验设计”：采用区分委托、任务、执行进程的生命周期思路，并将其转化为平台无业务场景的验收矩阵。
- agent-memory-service/android/README.md、android/src/lib.rs、Android AIDL/Manifest、android/test/BinderTest.java：采用其上下层服务壳、Binder、Rust 核心、存储/索引和测试的实际表达，不以其接口反推平台接口。
- arc42 Template Overview：https://arc42.org/overview。采用 Context & Scope、Building Block View、Runtime View、Quality Requirements 的组织启发，本文不声称任何标准认证。
