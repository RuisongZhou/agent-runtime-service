# 应用功能方案（AppFunctions）

**状态：规划，尚未实现。** 本文说明怎样让智能体使用第三方应用通过系统 AppFunctions 提供的功能。文中的“§”和“C”编号指 [RuntimeService 设计](../runtime-service.md)中的章节和约束。实现后把内容并入设计文档，并删除本文。

## 调用路径

调用路径为“智能体 → Runtime → 应用功能 Service → 系统 AppFunctions → 第三方应用”。应用功能 Service 持有系统调用权限。自研 Service 仍通过 §5.2 的 SPI（AIDL）接入。Harness 优先用 AppFunctions，只有确认应用未接入时才由已获授权的 PhoneUseService 操作界面，不能借此绕过拒绝或重做结果未知的操作。查询为空、包不可见、功能停用或登记延迟都不能证明应用未接入。

[AppFunctions](https://developer.android.com/ai/appfunctions) 适用于 Android 16（API 36）及以上，官方概览仍标为实验性预览。

## 固定能力

应用功能 Service 只声明三项能力，分别查询有哪些功能、查看指定功能的参数和用法、执行指定功能。应用装卸只改变查询结果，Runtime 目录不变，两端都无需更新。逐项展开成工具需要 Runtime 支持动态能力，工具列表也会过长。

## 授权与确认

- 首次收到某个 `callerId` 的调用时，Service 将该智能体记为待授权。用户在 Service 自带的设置页按 `callerId` 勾选应用，默认全关，新装应用也不勾选。“Runtime 管理”只提供跳转入口。同一受信应用内共用 `callerId` 的智能体共用勾选项，分开授权须有各自的 `callerId`。重新配对或恢复接入后 `callerId` 会变化（§19），处理方式见[沿用原有授权](#沿用原有授权)。
- 授权记录包括 `callerId`、目标应用的包名和签名证书、获准的功能及其定义。卸载后清除该应用的授权。升级新增的功能，以及标识相同但参数或操作含义变化的功能，都要先标为待确认，不随原授权放开。
- 查询和查看用法只返回已授权应用中已获准的功能，直接指定功能也要检查授权。发送、删除、支付等敏感操作由 Service 向用户逐次确认目标和参数，执行能力按 §7.3 声明 `system.ui`。交给系统执行前按 C4、C5 复核 Service 内的授权、应用身份、版本、功能定义和本次确认的内容。Runtime 撤权对已派发调用的影响见 §19。
- 执行能力声明 `unsafe`。派发后超时不能推断未执行，按 §5.4 处理结果未知的情况，写操作不自动重试。

### 沿用原有授权

重新配对或恢复接入后，新的 `callerId` 默认须重新勾选。只有新旧来源在同一用户下均有经核实且相同的 `callerPackageName`（§12.1）时，才可提示用户核对并确认沿用。包名仅供提示，不能自动授权，也不能凭可能自报的名称沿用。沿用仅涉及用户确认的勾选项，不转移 C13 所列对象。

## 发现与登记

每次查询都以系统当前登记为准。查询和执行前核对安装状态、签名和版本，漏收广播时也按下表处理。安装广播和功能变化通知只触发复查，不能从安装包自行解析功能列表来绕过系统登记。接口版本见[版本与权限](#版本与权限)。以下时间均为暂定值，实测后再定。

| 情况 | Service 的处理 |
|---|---|
| 收到安装广播 | 按[版本与权限](#版本与权限)检查服务声明，匹配的应用先标为“登记中”。复查间隔从 0.5 秒、1 秒、2 秒逐步延长。约 1 分钟仍未查到，标为“登记未完成”，下次打开设置页或智能体查询时再查 |
| 应用版本变化 | 标为“更新中”，暂停该应用的新调用。清单刷新后按授权恢复。功能未变时可能看不出刷新，最长等约 1 分钟，届时按系统当前登记恢复。仍无登记则标为“登记未完成”。登记可能仍是旧版时，不能只凭功能标识执行。定义或风险无法核实的功能保持待确认，核实并获准后才能执行 |
| 查询已授权且正在重新登记的应用 | 在调用截止时间内最多等 1～2 秒，仍未就绪就返回“正在登记，稍后再试”，不能报成“没有这个功能” |

## 版本与权限

- API 36 起，按 [AppFunctionService](https://developer.android.com/reference/android/app/appfunctions/AppFunctionService#SERVICE_INTERFACE) 的 Action `android.app.appfunctions.AppFunctionService` 和绑定权限 `BIND_APP_FUNCTION_SERVICE` 识别候选服务。声明不能证明功能已登记。
- 系统 [AppFunctionManager](https://developer.android.com/reference/android/app/appfunctions/AppFunctionManager) 从 API 36 提供 `executeAppFunction`，从 API 37 才提供 `searchAppFunctions` 和 `observeAppFunctions`（`AppFunctionObserver`、`AppFunctionObservation`）。API 36 计划通过 [AndroidX 的 AppSearch 查询实现](https://android.googlesource.com/platform/frameworks/support/+/5ea3a810bcc930220d48736513fae71a73fc8cbe/appfunctions/appfunctions/src/main/java/androidx/appfunctions/AppFunctionManager.kt#729) 读取登记，安装广播后定时复查。API 37 起可另行订阅系统变化通知，收到后立即复查。
- AOSP [Android 16 初版](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-16.0.0_r1/core/res/AndroidManifest.xml#8509) 的 `EXECUTE_APP_FUNCTIONS` 为 `internal|privileged`，普通安装无法取得。按特权应用预装时还要配置[特权权限白名单](https://source.android.com/docs/core/permissions/perms-allowlist)。该版[跨应用调用校验](https://android.googlesource.com/platform/frameworks/base/+/refs/tags/android-16.0.0_r1/services/appfunctions/java/com/android/server/appfunctions/CallerValidatorImpl.java#76)未另查调用方白名单。
- [Android 16 QPR2](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android16-qpr2-release/core/res/AndroidManifest.xml#8761) 启用 `app_function_access_api_enabled` 时，权限级别改为 `normal`。同时启用 `app_function_access_service_enabled` 时，[跨应用执行](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/android16-qpr2-release/services/appfunctions/java/com/android/server/appfunctions/CallerValidatorImpl.java#163)还要检查访问授权，受设备白名单和用户决定约束。目标系统按[待实机确认](#待实机确认)核实。

## 验证

- **授权。** 用不同 `callerId` 验证列表、用法和直接执行均隔离，共用编号时勾选一致。重配或恢复后不自动沿用。目标包名相同但签名不同、确认期间撤销 Service 内授权均拒绝执行。敏感操作逐次确认，写入超时不重发。
- **登记。** 保持 Runtime 和应用功能 Service 不变，安装、升级和卸载第三方应用，核对 Runtime 目录不变。模拟漏收广播、延迟登记和升级前后清单相同，验证上文的等待上限、提示和恢复。新增功能延迟出现、同一标识的功能定义改变均须先确认，空结果不触发界面操作。

## 待实机确认

应用功能 Service 预装后，核对上文权限的实际授予情况、所需白名单和用户授权，验证能否发现并执行第三方应用的功能。检查包可见性、安装后能否自动查到登记、API 36 的 AndroidX 查询和 API 37 起的系统变化通知是否可用。实测安装、升级到登记可见的时延，确定复查间隔和等待上限。
