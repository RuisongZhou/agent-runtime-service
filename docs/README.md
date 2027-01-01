# 文档目录

第一次接触 Runtime，先看 [README](../README.md) 的工作原理和快速上手。

## 操作指南

照着步骤完成一件事。

| 文档 | 适合谁 |
|---|---|
| [Service 开发指南](guides/develop-service.md) | 要提供能力的开发者 |
| [在 Android 应用里调用能力](guides/call-from-android.md) | 要使用能力的应用开发者 |
| [让 Agent 使用能力](guides/connect-agent.md) | 要把 Agent 接到 Runtime 的人，Agent 可以在虚拟机、其他应用或电脑上 |
| [部署](guides/deploy.md) | 要把 Runtime 装到设备或系统镜像的人 |
| [Runtime 管理](guides/runtime-console.md) | 要查看状态、允许应用和 Agent 的用户 |
| [排查问题](guides/troubleshooting.md) | 遇到问题的任何人 |

## 参考

用到时再查。

| 文档 | 内容 |
|---|---|
| [Service 接口参考](reference/service-api.md) | 命名规则、描述符字段、上限、参数 Schema、调用方式、接入失败的代码 |
| [返回结果与错误码](reference/results-and-errors.md) | 返回状态、重试规则、全部错误码 |
| [runtime-cli 命令行](reference/cli.md) | 命令、选项、退出码、连接地址 |
| [管理接口](reference/management-api.md) | 「Runtime 管理」使用的授权接口和诊断接口 |
| [Service 开发自查表](reference/service-checklist.md) | 上线前逐条检查，专门针对平时测不出的问题 |
| [对上协议](../contract/wire/README.md) | 帧格式、版本协商、配对、事件流控和文件，供其他语言实现 |

## 设计

说明为什么这样做。

| 文档 | 内容 |
|---|---|
| [模块边界](design/modules.md) | 每个模块做什么、不做什么，新增程序放在哪里 |
| [RuntimeService 设计](design/runtime-service.md) | 需求、架构、运行语义、实现方式和验证方案 |
| [应用功能方案](design/proposals/app-functions.md) | 规划，尚未实现。让智能体使用第三方应用通过 AppFunctions 提供的功能 |

## 测试报告

记录当时的结果，之后不再修改。

| 日期 | 报告 |
|---|---|
| 2027-01-01 | [减少文件传输中的复制](reports/2027-01-01-files-copies.md) |
| 2026-12-31 | [经 TCP 和 protobuf 传递文件](reports/2026-12-31-files-tcp.md) |
| 2026-12-31 | [虚拟机主动连接宿主](reports/2026-12-31-vm-tcp.md) |
| 2026-12-31 | [AVF 虚拟机](reports/2026-12-31-avf.md) |
| 2026-12-31 | [文件传递](reports/2026-12-31-files.md) |
| 2026-12-31 | [麒麟100 真机](reports/2026-12-31-kylin100.md) |
| 2026-12-22 | [模拟器和 QEMU 虚拟机](reports/2026-12-22-emulator.md) |

写文档的约定见 [CONTRIBUTING.md](../CONTRIBUTING.md#编写文档)。
