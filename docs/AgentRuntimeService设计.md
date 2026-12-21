# 麒麟100 · AgentRuntimeService 平台服务概要设计

## 1. 目标和非目标

### 1.1 目标

AgentRuntimeService 是麒麟100 Android 宿主上的通用 Agent 平台层。它把上层 APP、MCP Client、Guest Bridge 和系统组件接入一组可发现、可授权、可追踪的 Service 与工具能力，并管理调用、资源、生命周期和审计。平台服务不解释某个业务领域的数据含义，也不替下层 Service 持有业务数据库。

| 目标 | 平台交付 | 可对照验收 |
|---|---|---|
| 统一接入 | 受信调用方使用同一注册、发现和调用规则 | APP 与 MCP Client 可发现同一版本的能力，拒绝未注册或版本不兼容的调用 |
| 可控执行 | 调用绑定调用方、用户、任务、能力、租约和执行代次 | 换用户、任务、代次或租约后旧凭据不能继续调用 |
| 插件化扩展 | 下层 Service 自定义业务输入输出，只实现平台规定的生命周期和结果封装 | 新 Service 不修改平台核心即可注册、被发现和调用 |
| 可恢复管理 | 统一记录调用状态、错误和外部副作用确认度 | 重启、断连、取消后能够区分未执行、执行中、已提交和待核对 |
| 平台可观测 | 提供脱离业务正文的状态、错误、审计和性能事件 | 可按调用、能力、版本和结果码统计，不泄露业务内容 |

### 1.2 非目标

- 不定义记忆、搜索、模型、文件、Computer Use 或插件的业务数据模型。
- 不把 AgentMemoryService、FusionSearch、ModelGatewayService 或任何单一实现规定为固定下游。它们只有在遵守本规范并完成注册后才是可选 Service。
- 不替代执行引擎的规划、推理、提示词编排和业务结果生成。
- 不在平台层复制下层 Service 的数据库、索引、模型权重或业务权限。
- 不把 MCP、Binder、vsock 或某种 APP 框架当作唯一业务协议。它们是接入适配方式，平台契约独立于传输。
- 不承诺业务操作的跨 Service 原子事务。平台只管理调用意图、回执和不确定结果。

## 2. 平台定位与分层边界

### 2.1 上下层职责

| 层 | 负责 | 不负责 |
|---|---|---|
| APP / 系统组件 / MCP Client | 提交调用、展示发现结果、提供用户决定、读取平台事件 | 直接绕过平台调用受保护 Service，或把业务内容当平台权限 |
| RuntimeService 平台层 | 注册与发现、身份映射、能力授权、调用路由、工具脚手架、生命周期、结果封装、错误和审计 | 解释业务 payload，保存下层业务事实，替 Service 决定业务状态 |
| Service 实现 | 声明业务能力，校验并处理自己的请求，维护业务状态和业务版本，返回业务结果 | 提升平台权限、跨 Service 读取未授权数据、伪造平台生命周期事件 |
| 工具执行器 / 执行环境 | 按平台下发的工具约束执行具体动作并报告回执 | 自行延长租约、保留平台撤销后的访问 |
| 存储与外部系统 | 由对应 Service 或工具按权限访问 | 获得平台未授予的调用方身份 |

RuntimeService 只理解平台元数据：调用方身份、Service ID、能力名、版本、请求 ID、任务和步骤、租约、代次、授权范围、截止时间、结果类别和错误类别。业务 payload 由声明能力的 Service 解释，平台只负责封装、路由、大小限制和关联。

### 2.2 分层架构与控制面／数据面

~~~mermaid
flowchart LR
  subgraph G[AVF Guest]
    H[Guest Harness]
    A[Guest Adapter<br/>Hook and MCP<br/>Bridge and callbacks]
    H -->|local call| A
  end

  subgraph HOST[Host Android]
    R[Host RuntimeService<br/>single instance]
    M[Platform management<br/>registry discovery identity<br/>permission lease lifecycle audit]
    X[Call execution<br/>routing service calls tools<br/>results and errors]
    S[Pluggable Host Services]
    T[Tools storage external systems]
    R --> M
    R --> X
    M --> X
    X --> S
    X --> T
  end

  A -->|Guest to Host RPC over vsock<br/>target design| R
  M -.->|same Host RuntimeService| R
  X -.->|same Host RuntimeService| R
  S --> T
~~~

图中上层只提交平台请求和业务 payload。控制面处理注册、发现、权限、租约、取消和生命周期，业务数据面把已授权调用送到 Service 或工具执行器。两条面都通过事件与审计输出状态，数据面不允许绕过控制面直接取得能力。Service 自有存储和外部系统属于下层，平台不把它们提升为共享数据库。图的 Mermaid 源文件为 docs/AgentRuntimeService架构图.mmd，已用 Mermaid CLI 渲染为 docs/AgentRuntimeService架构图.svg。

## 3. 向上／向下架构

### 3.1 向上交互面

1. **APP 适配器**：面向本机 Android APP 和系统组件，提供平台控制、能力发现、业务调用、任务查询、取消和用户确认。
2. **MCP 适配器**：面向 MCP Client 或 Guest Bridge，把工具发现、工具调用和生命周期事件映射为平台对象；MCP 的 tool schema 是能力声明的一个呈现，不是业务实现的强制内部结构。
3. **系统控制适配器**：接受系统启动、用户切换、内存压力、网络或虚拟机连接变化，并转换为平台生命周期事件。

### 3.2 平台核心

- **Service Registry** 保存 Service 身份、版本、能力声明、协议适配器、依赖、健康状态和撤销状态。
- **Invocation Controller** 生成调用上下文，检查调用者、能力、目标 Service、任务、租约和代次，负责排队、取消、重试资格和终态。
- **Capability Router** 把已授权的抽象能力映射到 Service 或工具执行器，隔离业务 payload 和平台元数据。
- **Tool Scaffold** 提供请求校验、截止时间、流式事件、结果封装、幂等键、错误映射和取消通知的公共骨架；不提供业务处理。
- **Lifecycle Manager** 管理 Service 注册、启动、绑定、健康、失联、恢复和卸载，处理平台资源而非业务对象。
- **Event/Audit Sink** 记录平台事件、错误类别、状态转换、权限判断和性能指标；业务正文由下层按自己的审计政策管理。

### 3.3 向下实现面

下层 Service 必须声明自己的业务能力、输入输出 schema、兼容版本、权限需求、可取消性、幂等语义和资源依赖。它可以选择独立进程、Android Service、VM 内进程或远端受控适配器。平台只要求它能完成规范握手，接受带调用上下文的请求，报告结果或错误，并在撤销时停止后续动作。

agent-memory-service Android main 展示了一种可适配形态：Android Service 壳经签名 Binder 接收请求，Rust 核心管理存储和检索，SQLite 与索引作为实现内部状态。它不是 RuntimeService 的固定下游，也不能反向定义平台的业务接口。

## 4. 核心平台功能

### 4.1 注册与发现

平台接收 Service 注册声明，验证身份、声明版本、能力 schema、生命周期支持和权限需求，生成注册版本。发现结果只返回调用方有权看到的 Service 和能力。注册更新采用新版本并保留旧版本的在飞调用，撤销后禁止新调用。

### 4.2 能力目录和适配

能力以稳定的 serviceId/capabilityId 标识，业务输入输出由 schema URI 和版本标识。平台支持按能力名、版本约束、调用方权限、运行位置和健康状态选择实现。工具执行器可作为特殊 Service 注册，不能借工具声明绕过权限。

### 4.3 调用编排

平台为每次调用创建 invocationId、taskId、stepId 和递增 attempt。调用控制器负责排队、限流、截止时间、取消、恢复和终态。业务数据面只接收已构造的调用上下文；重复调用是否安全由能力声明的幂等策略决定。

### 4.4 生命周期管理

Service 生命周期分为 registered、available、starting、ready、draining、unavailable、revoked、stopped。平台可启动或绑定 Service，也可因系统压力、用户切换、注册撤销和空闲释放停止它。Service 失联不等于业务调用失败，平台需根据回执和恢复策略进入重试或待核对。

### 4.5 结果、错误和事件

平台统一封装 accepted、running、succeeded、failed、cancelled、expired、unknown 等调用状态。业务成功内容放在 Service 自定义的 result payload；平台只附结果类别、版本、摘要引用和关联标识。错误分为准入、参数、版本、能力、资源、传输、下游业务和结果未知，禁止把所有错误折叠为空结果。

### 4.6 工具脚手架

脚手架生成调用上下文、校验平台字段、安装截止时间和取消令牌、发出进度与结果事件、保存请求关联和幂等键。下层负责业务字段校验和业务事务。平台脚手架不自动重放有副作用操作。

## 5. Service 规范

### 5.1 注册声明

Service 注册至少包含 serviceId、implementationId、protocolVersion、capabilities、capabilityId、inputSchema、outputSchema、requiredPermissions、dataDomains、executionModes、cancellable、idempotency、dependencies、limits、health、owner 和 retention。它们分别描述稳定身份、版本、业务能力及 schema、权限和数据域、执行模式、取消与幂等、依赖限制健康状态、责任主体及保留策略。

平台拒绝重复身份、schema 不可解析、协议不兼容、权限声明与签名不匹配或必需依赖不可满足的注册。

### 5.2 能力与版本

能力版本使用显式兼容规则。调用方传 capabilityId、版本范围和请求 schema 版本，平台选择已注册实现并回传实际版本。破坏输入、输出、权限或生命周期语义的变更必须提高主版本。撤销版本后不接收新调用，但应让已接受的调用进入终态或明确待核对。

### 5.3 权限与调用上下文

平台生成并向下传递不可由上层伪造的 InvocationContext：

~~~json
{
  "invocationId": "opaque",
  "taskId": "opaque",
  "stepId": "opaque",
  "attempt": 1,
  "caller": {"kind": "app|mcp|system", "principalId": "opaque"},
  "userId": "opaque",
  "scopes": ["declared.scope"],
  "deadline": "RFC3339",
  "leaseId": "opaque",
  "epoch": 3,
  "idempotencyKey": "opaque"
}
~~~

caller、userId、scopes、leaseId 和 epoch 由平台签发。Service 只能使用声明的 scope，不能把业务 payload、文件名、模型输出或 MCP tool name 当作授权。跨用户、跨域和跨 Service 操作必须再次经过平台授权。

### 5.4 生命周期和健康

注册后 Service 通过握手确认协议、能力版本、运行位置和可取消性。平台向 Service 发送 start、ready、drain、cancel、stop 和 health 控制事件。Service 必须在 drain 后停止接受新调用，已接受调用逐一报告终态。心跳丢失、进程退出或租约过期触发 unavailable，不直接推断业务失败。

### 5.5 结果和错误

Service 返回 invocationId、status、result、error、effects 和 sequence。status 使用 succeeded、failed、cancelled 或 unknown；result 只由 Service 解释；error.code 稳定并标明是否可重试；effects 表示外部副作用是 confirmed 还是 unknown。发生外部副作用而缺少权威回执时使用 unknown，平台不得凭超时自动重放。事件序号和结果序号单调递增，重复回执按 invocationId、attempt 和序号去重。

## 6. MCP／APP 调用规范

APP 和 MCP Client 都先调用平台发现接口，再提交 call。调用请求包含 serviceId、capabilityId、版本、requestId、可选 taskId、业务 payload、requestedScopes 和 deadline。平台把请求键与调用方绑定，校验版本、payload 大小、能力权限和调用额度，返回 invocationId 与初始状态。调用方通过 get、subscribe 或事件游标获取结果；断线可从游标续读。平台不把业务字段提升为通用查询条件。

APP 适配器提供发现、调用、查询、取消、确认、订阅和结果引用读取，使用 Android 身份与签名权限保护平台控制操作。普通 APP 不能通过传入另一个 serviceId、用户 ID 或项目字符串获得更高权限。用户确认绑定能力、参数摘要、目标对象、调用代次和有效期。

MCP Adapter 把已发现的能力呈现为 tools/resources，并将 MCP 调用映射为平台 call。tool schema 来自注册声明，工具结果带平台调用标识和 Service 自定义结果。Guest Bridge 通过控制面完成握手、能力同步和撤销，通过数据面发送调用；Bridge 重连后必须取得新 lease/epoch。MCP 文本、资源内容和工具输出都是不可信业务数据，不能改变平台权限。

## 7. 调用与生命周期

### 7.1 调用时序

1. 调用方连接平台，完成身份和协议握手。
2. 平台从 Registry 返回可见 Service、能力、版本、权限需求和健康状态。
3. 调用方提交请求，控制器验证准入并持久化 accepted 事件。
4. 平台获得或启动 Service，建立 lease/epoch，将 InvocationContext 与 payload 送入数据面。
5. Service 报告进度、结果或错误；平台记录事件并交付给调用方。
6. 调用方或平台发出取消、超时、撤销或系统停止时，控制器先阻止新派发，再通知 Service 和执行器。
7. 结果、外部副作用确认度和最终状态持久化后释放租约与临时资源。

### 7.2 任务与 Service 生命周期

任务状态由平台拥有：accepted → queued → running → waiting → cancelling → succeeded、failed、cancelled 或 unknown。

Service 状态由 Registry/生命周期管理器拥有：registered → starting → ready → draining → stopped。unavailable 和 revoked 是可从任意运行态进入的控制状态。任务状态和 Service 状态不互相替代：Service 停止可能让任务重试、等待恢复或进入 unknown；任务完成不会自动删除 Service 注册。

平台重启时恢复任务和调用租约，回收旧 epoch。无副作用的、尚未提交的调用可以按能力声明重试；已派发的副作用调用不得仅凭超时重放。用户切换、权限撤销、Service 撤销和系统关机均使相关租约失效。

## 8. 安全、隔离、可观测性与验收

### 8.1 安全与隔离

- 注册身份由签名、包身份或受信系统通道证明，Service 不能自报平台身份。
- 业务 payload 与平台元数据分离，Service 只收到最小 scope、租约和资源引用。
- 每个调用隔离 task、lease、epoch 和结果引用；不同调用方不能仅凭 ID 互读。
- Guest、工具执行器和外部系统使用受限目录、句柄和配额；任务结束撤销。
- 日志以 opaque ID 关联事件，不记录业务正文、密钥、完整路径或媒体内容。
- Service 自有存储、业务保留和业务审计由 Service 负责，平台只规定平台事件的最小留存。

### 8.2 可观测性

平台事件至少包含事件类型、时间、调用/任务/步骤 ID、Service/能力/版本、epoch、结果码、耗时、重试资格和副作用确认度。指标按 Service、能力、版本、结果码和资源池聚合，不把业务正文或高基数请求内容作为标签。需要诊断时通过受限引用关联 Service 的业务日志。

### 8.3 验收矩阵

| 验收面 | 验收操作 | 通过条件 |
|---|---|---|
| 注册发现 | 注册两个版本及一个不兼容声明，按权限发现 | 只返回调用方可见且兼容的版本；不兼容或撤销版本不可新调用 |
| 调用隔离 | 两个调用方使用相同 requestId、跨 task 使用旧 lease/epoch | 调用标识按调用方隔离；旧租约被拒，Service 收不到越权请求 |
| 数据面 | 注册一个业务 schema 自定义的测试 Service，调用、流式事件、结果和业务错误 | 平台不解析业务字段，仍正确关联、分页、封装结果与错误 |
| 控制面 | Service start、ready、drain、stop，调用中取消和健康丢失 | 不接收 drain 后的新调用；取消阻止后续派发；失联进入明确恢复或 unknown |
| 副作用恢复 | Service 在提交外部动作后丢失回执，平台重启 | 不自动重放；状态为 unknown 或待核对，补得权威证据后才能结案 |
| MCP/APP 一致性 | 同一能力分别由 APP 和 MCP Adapter 发现并调用 | 发现、权限、版本和结果语义一致，传输方式不改变授权 |
| 资源与审计 | 超过并发/大小/截止时间，执行 Guest 断连，读取事件游标 | 在准入或运行中返回稳定错误；资源被回收；事件可续读且不含业务正文 |

## 9. AVF 接入设计

本节规定 AVF Guest 如何作为调用方适配层使用唯一的 Host RuntimeService，不在 Guest 内复制平台服务。Guest 不部署 RuntimeService，不承担 Service 注册、发现、权限、生命周期或业务执行。Guest 只为虚拟机内 Harness 提供 hook、MCP 适配、调用桥接、结果/错误/取消回传和必要的连接状态处理。

### 9.1 部署与职责边界

麒麟100总设计 §3 明确脚手架与核心服务留在宿主，VM 内只部署执行引擎、Linux 沙箱和独立 Guest Bridge。本设计将该边界落实为一个 Host RuntimeService 单实例：

| 部署位置 | 负责 | 不负责 |
|---|---|---|
| Host RuntimeService 单实例 | 统一 Registry、能力发现、身份、权限、任务、租约、生命周期、Service 路由与执行、结果、错误和审计 | 不解释下层 Service 的业务数据，不把业务实现写入平台核心 |
| AVF Guest Harness | 在虚拟机内规划或调用工具，发起平台能力请求，接收结果 | 不注册或发现 Host Service，不签发权限，不执行 Host 业务 Service |
| AVF Guest Adapter | 提供 Harness hook、MCP schema 适配、Host 桥接、结果/错误/取消回传、连接握手和重连状态 | 不维护独立 Registry、任务库、权限模型或 Service 生命周期，不成为第二个 RuntimeService |
| Host 下层 Service / 工具执行器 | 自定义业务能力和业务状态，按 Host 传入的调用上下文执行 | 不绕过 Host RuntimeService 直接接受 Guest 请求 |

Guest 只在 AVF 虚拟机内作为调用方存在。Host 之外不部署同功能 RuntimeService，也不建立 Guest 与 Host 之间的双重平台控制面。只有 Host 具备平台管理能力和调用执行能力，两者是同一 Host RuntimeService 的功能分区，不是两个独立服务。

总设计中的 RPC Binder over vsock 和 virtiofs 是目标架构表达。本仓库的 agent-memory-service Android main 只有本机签名 Binder Service，没有 Guest、vsock、virtiofs、Unix socket 或 HTTP 实现，因此 AVF 接入均属于待实现适配。

### 9.2 Host RuntimeService 的两类功能分区

**平台管理能力**统一负责：

- Service 注册、能力声明、版本和健康目录；
- Guest/Host 调用方身份映射与权限判断；
- task、invocation、step、lease、epoch 和截止时间；
- Service 启停、drain、撤销、取消、恢复和资源回收；
- 平台事件、错误类别、审计和指标。

**调用执行能力**统一负责：

- 把已授权调用路由到已发现的 Host Service 或工具执行器；
- 发送平台 InvocationContext 和不透明业务 payload；
- 归并进度、结果、错误和副作用确认度；
- 执行平台大小、并发、超时、背压和取消策略；
- 向 Guest Adapter 回传与 invocationId、sequence 关联的结果。

Guest Adapter 只能通过 Host RuntimeService 同时使用这两类功能。它不能直接访问 Host Registry、Host Service 或 Host 存储。Host RuntimeService 内部可以按组件或线程分区实现，但外部只存在一个平台服务边界。

### 9.3 Guest 到 Host 的调用路径

1. Guest Harness 通过虚拟机内本地 hook 或 MCP 调用 Guest Adapter。
2. Guest Adapter 向 Host RuntimeService 发起连接握手，提交 Guest 实例证明和连接 nonce；Host 返回协议版本、可见能力摘要、短期 lease 和 epoch。
3. Harness 的工具调用被 Adapter 转换为 Host 平台 call，附带 Host 生成的 task、step、invocation、deadline 和不透明 payload。
4. Host RuntimeService 的平台管理能力验证调用方、能力、权限、租约和资源限额。
5. Host RuntimeService 的调用执行能力路由到已注册 Host Service 或工具执行器。
6. Host 将进度、结果、错误、取消确认或待核对状态回传给 Guest Adapter；Adapter 再按 Harness/MCP 约定呈现。
7. Guest 连接断开后，Adapter 只保留连接状态，不自行恢复平台任务；重连后重新握手，旧 epoch 的回执丢弃。

Guest 内不存在第二条“Guest APP→Guest RuntimeService”路径。Guest 内其他调用方若要使用 Host 能力，也必须通过 Guest Adapter 进入 Host RuntimeService。

### 9.4 控制通道、数据通道与现状边界

| 交互 | 目标通道 | 传输内容 | 现状依据 |
|---|---|---|---|
| Guest Adapter → Host RuntimeService 平台管理能力 | RPC Binder over vsock | 握手、注册发现结果、权限/租约、生命周期、取消、事件确认 | 总设计 §3、§4.1/4.2 的目标；仓库没有实现 |
| Guest Adapter → Host RuntimeService 调用执行能力 | 同一 RPC 连接的调用通道 | 结构化调用上下文、业务 payload、结果、错误和 sequence | 目标设计；不建立第二个 Guest 控制服务 |
| Host APP/系统组件 → Host RuntimeService | 本机 Android Binder/AIDL | 平台控制、发现、调用和管理操作 | 总设计与 agent-memory-service Android Service 证明本机 Binder 形态 |
| 大文件和大媒体 | 受控 virtiofs 共享目录，RPC 只传不透明引用与元数据 | 文件引用、大小、校验、读写模式和分块/范围信息 | 总设计目标；仓库没有 virtiofs 实现或验证 |
| Unix socket / HTTP | 不作为 Guest→Host 默认通道 | 只有未来适配器明确注册并通过 Host 权限检查才可选 | 当前没有代码或总设计依据，不写成现状 |

Guest Adapter 复用单条长连接承载控制和调用事件，但逻辑上区分平台管理消息与调用执行消息。Host 先处理管理准入，再允许数据调用。大二进制不进入 RPC 控制队列；在 virtiofs 尚未验证前，平台只能实现受限分块/引用适配，不能宣称零拷贝或共享内存。

### 9.5 注册发现、身份与项目隔离

所有 Service 注册都发生在 Host Registry。Guest Adapter 只获取当前 Guest、用户和权限可见的能力结果，不替 Host 注册 Service。Guest Harness 自带的本地工具 schema 只在 Adapter 内映射，不能把本地名称当成 Host capabilityId。

Host 为 Guest 实例、连接和调用建立身份链：设备用户/调用主体、受信 Guest 实例、调用代次。Guest 自报的用户、项目、文件路径和 Service ID 都是不可信提示。Host 验证 AVF 实例身份和连接 nonce 后签发 lease/epoch，把已授权 project context、scope、deadline 和资源引用写入 InvocationContext。

不同 Guest、不同用户和不同 project 的 task、结果引用、事件游标、租约和共享目录分开保存。Guest 不能以目录哈希自行取得项目授权；工作区绑定由受信 Host 入口完成。Guest Adapter 不保存可跨连接复用的 Host 权限缓存。

### 9.6 断连、恢复、取消与背压

- 握手前断连不创建 Host invocation；重连后重新发现和授权。
- 已接受但未派发的 invocation 由 Host 保存，重连后可在 deadline 内使用新 epoch 派发。
- 已派发但没有权威回执的副作用调用进入 unknown 或待核对，Host 不凭超时自动重放。只读或幂等能力是否重试由 Host Registry 声明。
- Guest 重启或 VM 被回收时，旧 lease、epoch、连接句柄和共享目录全部失效。Host 可恢复平台任务，不恢复 Guest 内未声明检查点的 Harness 状态。
- Host RuntimeService 重启时恢复 Host Registry、任务、调用和审计游标，回收旧 Guest lease；Guest Adapter 必须重新握手。
- 取消或权限撤销时，Host 先停止新派发，再向 Adapter 回传 cancel 并撤销 lease。迟到回执只用于核对，不改变已提交终态。
- Host 为每条 Guest 连接设置消息大小、在飞调用、事件缓存和发送窗口。Adapter 按窗口确认并施加背压，队列饱和返回稳定资源错误；取消和平台管理消息优先于普通结果。

### 9.7 性能、脚手架与测试

为减少跨 VM 往返，Guest Adapter 复用长连接，缓存短期能力摘要而不缓存授权结论，批量发送无副作用的小调用和事件确认；长任务使用异步 invocation 与事件游标。Host 侧聚合小消息、限制重试并优先处理取消和连接管理。总设计只对 virtiofs 共享目录和 RPC 传引用有依据，因而不声称零拷贝或共享内存。

目标脚手架只包含 Guest Adapter：

- Host 握手、协议协商、lease/epoch 管理；
- Host Registry 能力结果到 MCP/tools 或 Harness hook 的映射；
- InvocationContext、deadline、取消、sequence、幂等键和错误映射；
- 重连状态、背压、事件游标及大文件引用；
- Host/Guest 关联日志和不记录业务正文的审计钩子；
- 无业务含义的 conformance test service 与 Host/Guest 联调工具。

| 测试 | 通过条件 |
|---|---|
| 单实例共享 | 两个 Guest 使用同一 Host Registry；Service 只在 Host 注册一次，权限和事件按 Guest/用户隔离 |
| 路径一致性 | Guest Harness 的调用都经过 Adapter 和 Host；没有 Guest 直连下游 Service 的路径 |
| 版本与权限 | 重连重新协商；旧 epoch、过期 lease 和未授权 scope 被拒 |
| 断连竞争 | 派发前、派发后、结果前分别断 VM；旧回执丢弃，副作用不自动重放 |
| 背压与取消 | 超过消息/在飞/事件窗口限制时返回资源错误，取消和平台管理消息仍可达 |
| 大文件 | 仅传受控引用，路径、大小、校验、读写模式和有效期逐项校验；任务结束引用失效 |
| 性能 | 记录握手、发现、首个调用、异步事件和文件引用的跨 VM 往返，区分冷启动与连接复用 |
| 现状适配 | 本机 Android Binder 可用；vsock、virtiofs、Guest Adapter 适配在目标设备联调前均标记未实现 |

本节的单一 Host RuntimeService、Guest 仅作调用方适配、vsock/virtiofs 适配、长连接、背压、脚手架和测试矩阵都是目标设计。已核对的现状只有总设计中的 AVF 分层目标及 agent-memory-service 的本机 Binder Service。\n\n## 附录 A · 现有架构依据与可选 Service

agent-memory-service 的 android/README.md 将实现表达为“签名 Android Service → Binder 合约 → Rust 核心 → SQLite WAL/Zvec 索引”，并区分服务 APK、管理 APK、测试 APK 和 native 向量路径。android/src/lib.rs 的 Request/Action、android/java/dev/moss/memory/IAgentMemoryService.aidl 的 execute 及 AndroidManifest.xml 的签名权限证明了一个可注册为下层 Service 的实现形态：它有自己的业务操作、字段限制、版本冲突、存储和测试边界。它不定义 RuntimeService 的通用能力模型，也不应被画成平台固定下游。

核对版本为 agent-memory-service Android main@42912f2458c461a7681765cb0affd31f55e7be77；legacy/linux 为历史分支。项目未提供 PNG、drawio 或 Mermaid 架构图源文件，因此本文采用 README 和代码体现的“Service 壳—核心—存储/索引”上下层表达，在平台图中将其抽象为可插拔 Service 实现。本文未执行设备测试。

## 附录 B · 编写依据

- [[麒麟100-系统级Agent和记忆库设计]] §2–3：采用宿主常驻、AVF Guest Bridge、控制面与数据面分离、特权留在宿主的边界；未把其 MemoryService 业务协议提升为平台契约。
- [[麒麟100-系统级Agent和记忆库设计]] §4.1–4.4：采用单路唤醒、作用域与显式/闲时处理的背景约束；在本文只保留为可选 Service 的例子，不把 AgentMemorySearch/FusionSearch 设为固定依赖。
- 知识库 AIOS架构设计研究.md §2“最小系统对象与职责边界”、§5“用一个故障场景检验设计”：采用区分委托、任务、执行进程的生命周期思路，并将其转化为平台无业务场景的验收矩阵。
- agent-memory-service/android/README.md、android/src/lib.rs、Android AIDL/Manifest、android/test/BinderTest.java：采用其上下层服务壳、Binder、Rust 核心、存储/索引和测试的实际表达，不以其接口反推平台接口。
- arc42 Template Overview：https://arc42.org/overview。采用 Context & Scope、Building Block View、Runtime View、Quality Requirements 的组织启发，本文不声称任何标准认证。
