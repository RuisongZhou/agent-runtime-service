# 迁移到 Runtime SDK 0.8.0

这次更换了 Android 包名、Maven 组名和 Binder 接口，不提供旧名别名。提供服务和调用服务的应用都要重新构建。以下名称以 `com.kylinos.ai.capability` 为前缀。

| 迁移位置 | 新名称或操作 |
|---|---|
| Runtime 与管理端 | 前缀本身、`.console`。前台组件为 `.android.RuntimeService` |
| Gradle | 组名改为前缀，`service-sdk`、`client-sdk`、`contract` 同升到 `0.8.0`。本地 Maven 的 `includeGroup` 也要改。源码联调仍用 `includeBuild("../agent-runtime-service")`，依赖使用新组名，不写版本。见[添加依赖](Service开发指南.md#添加依赖) |
| Kotlin / Java | 提供方改用 `.service.CapabilityService`、`.service.CapabilityCall`，调用端用 `.client.RuntimeClient`，公共类型在 `.contract` |
| AIDL | 提供方为 `.spi.ICapabilityService`、`.spi.ICapabilityCallback`，客户端为 `.api.IRuntime`。智能体管理仍为 `.api.IAgentAccess` |
| Android 清单 | 服务要求 `.permission.BIND_CAPABILITY_SERVICE`，声明 `.action.CAPABILITY_SERVICE` 和 `.descriptor` 元数据。示例描述符放在 `assets/capability/service.json`，元数据值为 `capability/service.json`。客户端使用 `.action.RUNTIME` 或 `.action.APP_RUNTIME` |
| Guest 和 MCP | 重新构建网关、客户端和适配器。宿主抽象套接字为 `unix-abstract:com.kylinos.ai.capability.guest`，Guest 环境变量为 `RUNTIME_ENDPOINT`，幂等键为 `_meta["com.kylinos.ai.capability/idempotencyKey"]` |

**版本与参数。** AIDL 接口全名决定 Binder 接口标识，新旧接口不能互调。将 `spiVersion` 从 `1.0` 改为 `2.0` 并重新生成描述符。描述符结构和客户端消息格式未变，`descriptorVersion` 仍为 `1.0`，客户端协议仍为 `1`。不要改 `serviceId`、`capabilityId`、`sessionId` 等协议字段名。示例书架使用 `com.example.books`、`book.lookup`，业务参数 `id` 改为 `bookId`。

**签名。** 保持各应用原有签名。管理端须与 Runtime 同签名。短 `serviceId` 只允许 Runtime 同签名或 `trusted_service_signers` 中的证书；调试版可用 `capability_runtime_trusted_signers` 验证。配置按证书生效，会信任该证书签名的所有服务，不限定某个短名。第三方使用域名倒写，并由用户允许。提供服务的信任不授予调用权限。

**设备切换。** 包名变化相当于安装新应用。先用各应用自己的导出功能备份需要保留的数据，再安装新版并导入。不要复制 Runtime 私有授权文件。启动新版 Runtime，在新版管理端确认服务状态，重新允许普通调用应用、登记受信应用、配对智能体并逐一勾选可用服务。重新建立会话和订阅，核对工具列表并试调后再切换调用方。旧应用的配对、授权和数据不会自动转移。
