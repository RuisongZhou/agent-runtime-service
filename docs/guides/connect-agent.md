# 让 Agent 使用能力

`runtime-mcp` 把 Runtime 上的能力变成 MCP 工具，支持 MCP 的 Agent 都能用它接入。怎么连接 Runtime，取决于 Agent 运行在哪里：

| Agent 的位置 | 接入方式 |
|---|---|
| 虚拟机里 | 先启动 `guest-bridge`，再[配置 runtime-mcp](#配置-runtime-mcp) |
| 同一台设备的其他应用里，包括应用内的 proot 环境和 Termux | [用 `runtime-mcp --pair` 接入](#其他应用里的-agent)，由用户允许。目前只有调试版 Runtime 开放 |
| 电脑上，用于开发调试 | 按[快速上手](../../README.md#快速上手)启动 `host-gateway`，再[配置 runtime-mcp](#配置-runtime-mcp) |

脚本不需要 MCP，可以直接用[命令行](../reference/cli.md)。需要用其他语言接入时，按[协议文档](../../contract/wire/README.md)实现即可。

## 虚拟机里的 Agent

虚拟机里的程序都通过 `guest-bridge` 访问宿主。它随虚拟机启动，主动连接 Runtime，断线后自动重连。

1. 构建 `guest-bridge`，放进虚拟机镜像。虚拟机须启用网络，宿主一侧的要求见[部署](deploy.md#接入虚拟机)。

   ```sh
   (cd guest && cargo build --release --target aarch64-unknown-linux-musl)
   # 产物：guest/target/aarch64-unknown-linux-musl/release/guest-bridge
   ```

2. 让它随虚拟机启动。`gateway` 表示虚拟机的默认网关，也就是宿主：

   ```sh
   guest-bridge --connect tcp:gateway:7100
   ```

3. 第一次连接需要用户允许。Bridge 的日志和 `runtime-cli info` 会显示 6 位配对码。打开「Runtime 管理」，点「处理申请」，核对两边的配对码一致，勾选可以使用的服务，再点「允许」。
4. [配置 runtime-mcp](#配置-runtime-mcp)。

| 选项 | 作用 |
|---|---|
| `--name NAME` | 显示给用户的名称，省略时用虚拟机的主机名 |
| `--credential PATH` | 口令文件，默认 `/var/lib/agent-runtime/credential`。须放在重启后仍然保留的目录里，丢失后要重新申请 |
| `--listen ADDR` | 供虚拟机内程序连接的地址，默认 `unix:/run/agent-runtime/bridge.sock` |

允许的对象是整台虚拟机，里面的所有程序都能使用勾选的服务。用户可以随时修改服务、撤销或恢复，Bridge 每 5 秒检查一次。申请被拒绝，或 Runtime 的数据被清除后，Bridge 不会自己重新申请，需要删除口令文件并重启 Bridge。

**虚拟机休眠时视为离线。** 休眠约 15 秒后，Runtime 断开它的连接，进行中的调用按[结果未知](../reference/results-and-errors.md)处理，订阅结束。Runtime 不会唤醒虚拟机。用户唤醒后，Bridge 立即重连，Agent 不需要重启，但要重新订阅。

镜像里有管理虚拟机的系统组件时，也可以改用 [vsock](deploy.md#经-vsock-连接)，不需要用户允许。

## 其他应用里的 Agent

Agent 运行在别的应用里时，用 `runtime-mcp --pair` 接入。不限制包名和签名，新增 Agent 不需要更新 Runtime。目前只有调试版 Runtime 开放这个入口。

设备的 SELinux 策略必须允许应用之间连接本地套接字。用 `adb shell getenforce` 查看：`Permissive` 可以直接使用；`Enforcing` 默认会拒绝，需要设备提供方在系统策略里放行。

### 接入步骤

1. 构建 `runtime-mcp`，放进 Agent 能执行的目录：

   ```sh
   (cd guest && cargo build --release --target aarch64-unknown-linux-musl)
   # 产物：guest/target/aarch64-unknown-linux-musl/release/runtime-mcp
   ```

2. 在 Agent 的 MCP 配置里添加：

   ```json
   {
     "mcpServers": {
       "shared-services": {
         "command": "/path/to/runtime-mcp",
         "args": ["--pair", "--name", "My Agent"]
       }
     }
   }
   ```

3. 启动 Agent，让它连接共享服务。若已在「Runtime 管理」中[添加受信应用](runtime-console.md#添加受信应用)，直接连接。普通配对会显示一个 6 位配对码。
4. 需要配对时，打开「Runtime 管理」，点「处理申请」。核对两边的配对码一致，勾选可以使用的服务，再点「允许」。

Agent 随后自动连接，不需要重启。

没有连上时，工具列表里只有 `runtime_access`，调用它会返回当前状态和配对码。申请 5 分钟内没有处理就失效，再次调用这个工具会重新申请。用户拒绝或撤销后不会自动重新申请，只有用户明确要求时才用 `{"retry": true}` 再次申请。Runtime 重启或更新后，已允许的 Agent 会自动重连。已经连上但暂时读不到服务列表时，也会自动重试，读到后工具列表随之更新。

### 撤销和恢复

用户可以随时在「智能体接入」里修改服务或撤销。撤销后条目会标为「已撤销」。点「恢复接入」可恢复上次仍有效的勾选，无需核对配对码。期间已移除记录或更换提供方的服务须重新勾选。

`runtime-mcp` 收到撤销答复后，每 5 秒静默检查一次。Runtime 和接入程序正常运行时，恢复后最多等一个检查周期就会开始连接，另计本机握手时间。检查不提交申请，也不保持等待连接。如果旧连接还有已经派发的调用，先等它们结束或超时。应用被系统暂停、Runtime 不可用或连接名额已满时，连上所需的时间会更长。

首次申请被拒绝时没有可恢复的授权。如果接入程序已有口令文件，但 Runtime 没有相应记录，也不会自动申请。这两种情况都要用 `runtime_access` 带 `{"retry": true}` 重新申请并核对配对码。

### 选项

| 选项 | 作用 |
|---|---|
| `--pair` | 以应用内 Agent 身份接入本机 Runtime，受信应用也用此参数，默认连接 `unix-abstract:com.kylinos.ai.capability.guest`。口令会发到这个地址，因此这时不读取环境变量 `RUNTIME_ENDPOINT`，只能用 `--endpoint` 改 |
| `--name NAME` | 显示给用户的名称，省略时用 MCP 客户端自报的名称 |
| `--credential PATH` | 口令文件，默认 `~/.agent-runtime/credential`。首次启动时自动生成，权限 0600，被改动后在下次使用时恢复 |

### 安全边界

- 普通配对授权绑定口令和提交申请的应用 UID，不看名称。若配对时还核实了包名和证书，重连时须匹配该身份。身份变化后可主动重新申请。口令被复制到另一个应用后不能使用。Runtime 只保存口令的摘要。
- 同一个应用里的所有程序都能读到口令文件，也就拥有同样的授权。授权的对象实际上是整个应用环境，不是单个 Agent。
- Agent 只能看到和调用勾选的服务，没有诊断权限。撤销或取消勾选后，新请求立即被拒绝，订阅停止，还没有发出的事件不再发送，正在执行的调用可以完成。已经开启的业务会话和长任务不会随之结束，由 Service 自己停止或等到期。以后重新允许，也要重新订阅，停用期间收到的请求不会补做。`runtime-mcp` 收到业务调用时若连接已断开，会返回未执行，恢复连接后需重新调用。
- 一项服务内部的数据是否按调用方隔离，由服务决定。例如记忆服务按项目和范围区分数据，不按 Agent 区分，允许使用记忆就能读到共用的记忆。
- 每次恢复接入或重新配对都会得到新的 `callerId`。按 `callerId` 识别调用方的服务会把它当成新的调用方。
- Runtime 没有运行时，其他应用可以抢先占用这个套接字名，冒充 Runtime 骗取请求内容。Agent 目前无法验证对方身份，因此正式版不开放这个入口。要在正式版开放，须先补上反向验证。

## 配置 runtime-mcp

在 Agent 的 MCP 配置里添加下面的内容。其他应用里的 Agent 改用[接入步骤](#接入步骤)里的配置。

```json
{
  "mcpServers": {
    "agent-runtime": {
      "command": "/path/to/runtime-mcp",
      "args": ["--session", "agent-1"],
      "env": { "RUNTIME_ENDPOINT": "tcp:127.0.0.1:7100" }
    }
  }
}
```

`env` 只在从电脑调试时需要。虚拟机里省略它，默认连接 Bridge 的 `unix:/run/agent-runtime/bridge.sock`。

| 选项 | 作用 |
|---|---|
| `--session ID` | 标识是哪个 Agent 在调用，同时运行的 Agent 不能相同。省略时每个进程自动生成一个 |
| `--project ID` | 可选，标识当前项目，随调用传给 Service |
| `--timeout MS` | 每次工具调用最多等待的毫秒数，默认 50000 |
| `--files DIR` | 存放文件的目录，其中的文件不会自动删除。省略时用临时目录，退出时删除，见[文件](#文件) |
| `--endpoint ADDR` | Runtime 的地址，[写法](../reference/cli.md#连接地址)与命令行相同 |

安装新的 Service 后，工具列表会自动更新。工具名由 `serviceId` 和 `capabilityId` 组成，例如 `com_example_notes__search`。工具说明包含 Service 和能力的说明、返回格式及补充说明，见 [Agent 实际看到什么](../reference/service-api.md#agent-实际看到什么)。

**超时。** 许多 MCP 客户端等 60 秒就会放弃，所以 `--timeout` 要比客户端的超时短几秒，否则 Agent 只看到客户端超时，收不到 `unknown` 和幂等键。

**重试。** 对声明为 `safe` 的能力，调用方应在首次调用前保存幂等键，通过 `tools/call` 的 `params._meta["com.kylinos.ai.capability/idempotencyKey"]` 传入。遇到结果不明时，保留原会话、项目、参数和幂等键重试。省略时适配器会生成键并在结果的 `_meta` 中返回，丢失整个响应后调用方就无法取回这个键。

## 文件

Agent 只使用本地路径，不需要知道文件怎么传递。

**收到文件。** 工具结果的 `files` 列出每个文件：

```json
{"name": "报告.docx", "size": 48213, "path": "/tmp/agent-runtime-4f2c91aa/1/报告.docx", "original": false}
```

- `original` 为 `true` 时是虚拟机共享目录里的原文件，修改会直接生效。
- `original` 为 `false` 时是副本，修改不会影响原文件。要保存，就把副本的路径交给这个 Service 接收文件的工具。
- 没有 `path` 时，`problem` 说明原因，例如文件超过 64 MiB。操作已经执行，不要因此重做。

**交出文件。** 工具说明要求填本地文件的绝对路径时，`runtime-mcp` 读取并上传这个文件。它以启动自己的用户的权限读取，路径会显示在工具参数里，Harness 请用户确认时能看到。上传失败时工具没有执行。

上传和下载都计入 `--timeout`。临时目录取自环境变量 `TMPDIR`，默认为 `/tmp`。没有这个目录的环境要设置它，或使用 `--files`。

## 操作手机界面

操作界面的能力由独立的应用 [Freehands](https://github.com/RuisongZhou/Freehands) 提供，它的 `phone` 服务可以读取屏幕上的控件，并点击、输入、滚动和打开应用。安装、授权和使用方法见 [Freehands 的 Runtime 接入说明](https://github.com/RuisongZhou/Freehands/blob/main/docs/runtime.md)。

1.0 的 Runtime 不支持用 0.8.0 或更早的 SDK 构建的 Freehands，「Runtime 管理」会显示“应用需要更新”。遇到时用 1.0 的 SDK 从源码重新构建。
