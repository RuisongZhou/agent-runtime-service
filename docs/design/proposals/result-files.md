# 文件传递方案

**状态：规划，尚未实现。** 本文说明调用时怎样附带文件：Service 可以返回图片、文档和大块数据，Agent 和应用也可以把文件交给 Service。文件不受 240 KB 限制。文中的“§”指 [RuntimeService 设计](../runtime-service.md)中的章节。实现后把内容并入设计文档，并删除本文。

## 要解决的问题

参数和返回值都只有一个 JSON 字段，上限 240 KB（`ContractLimits.MAX_PAYLOAD_BYTES`）。开发指南要求“文件和图片返回引用”，但平台没有读取引用的办法，§6.3 的 ResourceRef 只有设计，没有代码。虚拟机里的 Agent 也打不开 Android 的 `content://` 地址。

本期支持 Service 返回文件，也支持调用方把文件交给 Service，这样 Agent 才能修改文件并保存。虚拟机、其他应用里的 Agent 和 Android 应用都能用。

## 方案选择

Android 应用之间传文件，通常是给出 `content://` 地址并临时授权，由文件的拥有者决定只读还是可写，底层传的是文件描述符。本方案沿用这个思路，省去地址，直接传描述符。

Service 返回文件时，把描述符交给 Runtime 保管，调用方按接入方式读取：

- **Android 应用**从 Runtime 取得描述符，自己读文件，内容不经过 Runtime。
- **虚拟机里的 Agent** 要读的文件在虚拟机的共享目录里时，`runtime-mcp` 直接返回虚拟机里的路径，不复制。
- **其他情况**由 `runtime-mcp` 分块读取，包括 Service 私有目录里的文件，以及其他应用里的 Agent。内容以原始字节传输，同时请求 4 块。

把文件交给 Service 时方向相反：Android 应用直接传描述符，Agent 由 `runtime-mcp` 分块上传。

下表只比较返回文件的部分：

| 做法 | 产品代码估计 | 没有采用的原因 |
|---|---|---|
| Service 返回 `content://` 地址 | 0 | 只有 Android 应用能打开，虚拟机里用不了 |
| 只改 SDK，由 Service 提供一项分块读取能力 | 约 350 行 | 每块都要经过 Service，占用它的调用名额；Service 进程退出后读不到；每个描述符都要声明这项能力，Agent 会看到多余的工具；不能扩展到把文件交给另一个 Service |
| Runtime 保管描述符，所有调用方都用 JSON 分块读取 | 约 550 行 | 内容要转成 base64，编码、解析和多传的数据拖慢速度，见[传输速度](#传输速度) |
| 只用虚拟机的共享目录，不做分块读取 | 未估计 | Service 私有目录里的文件不在共享目录里，其他应用里的 Agent 也没有共享目录 |
| 专用 vsock 通道 | 未估计 | 要多建立和管理一条连接。去掉 base64 后现有连接是否够用，先看真机测量结果 |
| **本方案** | 约 665 行 | |

## 参考的已有方案

| 已有方案 | 本方案采用的做法 | 不同之处 |
|---|---|---|
| Android 虚拟化模块的 [authfs](https://android.googlesource.com/platform/packages/modules/Virtualization/+/fa7ca326d/authfs/aidl/com/android/virt/fs/IVirtFdService.aidl) | 虚拟机经 vsock，按编号和偏移读写宿主已打开的描述符，区分只读和可写 | 它是系统内部接口，普通应用不能调用。它每块最多 16 KiB，本方案为 256 KiB |
| Linux 桌面沙箱的 [File Transfer](https://flatpak.github.io/xdg-desktop-portal/docs/doc-org.freedesktop.portal.FileTransfer.html) 和 [Documents](https://flatpak.github.io/xdg-desktop-portal/docs/doc-org.freedesktop.portal.Documents.html) Portal | 由中间方转交描述符；默认只读，声明可写时描述符必须真的可写；对方本来能访问的文件不再转交；每个文件单独放一个目录，保留原名 | 它用 FUSE 让沙箱里的应用直接打开文件，本方案下载副本，不需要在虚拟机里挂载 |
| Android 17 的 [AppFunctions](https://developer.android.com/reference/android/app/appfunctions/AppFunctionUriGrant) | 由提供功能的一方决定授予读还是写 | 它返回 `content://` 地址，虚拟机里打不开 |
| MCP 的[文件扩展草案](https://github.com/modelcontextprotocol/experimental-ext-file-uploads/blob/main/specification/draft/file-uploads.md)和 OpenAI 的 [`fileParams`](https://developers.openai.com/plugins/reference) | 标记哪个参数是文件；文件内容不经过模型；上传失败时不执行；下载时核对大小，不覆盖已有文件 | 草案先发文件信息再上传，服务端可以提前拒绝。本方案在本机传输，直接上传，少一次往返 |
| [Playwright MCP](https://github.com/microsoft/playwright-mcp) | Agent 用本地绝对路径指明要上传的文件，结果存成本地文件 | 无 |

MCP 的文件扩展还是草案，此前两个提案都已关闭，因此只采用思路，不照搬格式。

下面三处没有找到先例，要靠实测确认：在 JSON 后面附带原始字节的帧格式、用 virtiofs 标签换算路径，以及各项上限的默认值。

## 传输速度

现有的帧只能装 JSON，而 JSON 不能直接放二进制内容。转成 base64 后，每 3 个字节变成 4 个字符，多传三分之一。编码和解码各做一次，`guest-bridge` 转发时还要多解析和生成一次 JSON。因此本方案扩展帧格式，让文件内容以原始字节跟在 JSON 后面。

下表是读取 64 MiB 的速度，每块 180 KiB。测试使用 M3 Pro、`guest-bridge` 和模拟的 Runtime，原始字节一列使用按本方案修改的 `guest-bridge` 副本。

| 同时请求 | base64 | 原始字节 |
|---|---|---|
| 1 块 | 198 MiB/s | 613 MiB/s |
| 4 块 | 429 MiB/s | 1013 MiB/s |

只做复制、同样经过两段套接字的速度是 1183 MiB/s，这是该测试条件下的上限。原始字节每块增大到 1 MiB 时，同时请求 4 块为 1067 MiB/s，提升很小，还会让其他消息等得更久，因此每块定为 256 KiB。

测试数据都在内存里，不包含磁盘、vsock 和 Android 的开销，只能用来比较两种编码。实际速度需要在真机上测量。

## 调用过程

```mermaid
sequenceDiagram
  participant S as Service
  participant R as Runtime
  participant M as runtime-mcp
  participant A as Agent
  A->>M: 调用工具
  M->>R: call
  R->>S: invoke
  S-->>R: 结果 JSON + 文件描述符
  R-->>M: 结果 JSON + files（fileId、名称、类型、大小）
  alt 文件在虚拟机的共享目录里
    Note over M: 换成虚拟机里的路径
  else 其他情况
    loop 同时请求 4 块，每块最多 256 KiB
      M->>R: readFile（fileId、offset）
      R-->>M: 原始字节
    end
  end
  M-->>A: 结果 JSON + 本地文件路径
```

Agent 只调用一次工具，不需要知道文件是怎么传的。图中省略了 `guest-bridge`，它原样转发。

Android 应用收到同样的 `files`，再用 `openFile` 取得描述符。Service 通过 `client-sdk` 调用其他 Service 时也是这样。

Agent 把文件交给 Service 时，`runtime-mcp` 先上传，再调用：

1. 用 `writeFile` 发送第一块，得到 `fileId`，再同时发送其余各块，最多 4 块。
2. 全部收到后发出 `call`，在 `files` 里列出 `fileId`、名称、类型和大小。
3. Runtime 核对大小，把只读描述符随请求交给 Service。

Android 应用没有上传步骤，描述符随 `call` 一起交出。

## 虚拟机的共享目录

共享哪些目录由虚拟机决定，本方案不另建目录。虚拟机会共享所有不受权限限制的公共目录，例如 Download、Documents 和 DCIM。virtiofs 标签与 Android 上的目录名相同，麒麟100 的桌面虚拟机也是这样。

文件在公共目录里时，`attach` 附上它的相对路径，例如 `Download/报告.pdf`。`runtime-mcp` 从 `/proc/self/mountinfo` 找到标签为 `Download` 的 virtiofs 目录，换成虚拟机里的路径，不需要配置。确认文件存在且大小一致后交给 Agent，否则改用分块读取。这是用户的原文件，`runtime-mcp` 退出时不删除。

## 用法

### 返回文件

Service 在答复前附上文件，结果里用文件名指代它：

```kotlin
call.attach(File(cacheDir, "screen.png"), mimeType = "image/png")
call.attach("log.txt", text.toByteArray(), mimeType = "text/plain")
call.complete(buildJsonObject { put("image", "screen.png") })
```

`attach` 是新增的方法，`complete`、`accept` 和 `fail` 的签名不变。同一次调用里的文件名不能重复。传入字节时，SDK 写入临时文件，打开后立即删除，不需要 Service 清理。附上只读文件后不要再修改它的内容。调用以 `fail` 结束时不发送文件。

Agent 收到：

```json
{
  "status": "ok",
  "result": {"encoding": "application/json", "data": {"image": "screen.png"}},
  "files": [{"name": "screen.png", "mimeType": "image/png", "size": 482133, "path": "/tmp/agent-runtime-4f2c/1/screen.png", "original": false}]
}
```

`original` 由 `runtime-mcp` 填写。`true` 表示共享目录里的原文件，修改会直接生效。`false` 表示副本，此时结果里另附一句说明：修改副本不会改变原文件，要保存就调用 Service 的保存能力并附上新文件，没有这项能力则无法保存。

Android 应用从 `RuntimeResponse.files` 取得列表，在后台线程用 `client.openFile(file)` 得到输入流。

### 修改文件

读写权限由 Service 决定，默认只读。允许调用方直接修改时，用 `call.attach(file, mimeType, writable = true)` 声明可写。

| 调用方拿到的 | 怎样修改 |
|---|---|
| 原文件的路径（虚拟机的共享目录） | 直接改 |
| 可写的描述符（Android 应用，Service 声明了可写） | 用 `client.openFileDescriptor(file)` 打开后直接改 |
| 副本或只读的描述符 | 改完后调用 Service 的保存能力，附上新文件 |

Service 不会知道可写的文件何时改完，写到一半中断也会留下不完整的内容。需要检查内容，或自己也会写这个文件时，应保持只读，并提供保存能力。

### 把文件交给 Service

在参数 Schema 里用 `x-file` 标记哪个参数是文件：

```json
"document": {"type": "string", "description": "改好的文档", "x-file": {"accept": [".docx"], "maxSize": 20971520}}
```

`accept` 列出接受的扩展名或媒体类型，`maxSize` 是字节数上限，都可以省略。要接收多个文件时，参数用字符串数组，标记写在 `items` 上。

`runtime-mcp` 在这个参数的说明里注明填本地文件的绝对路径。Agent 这样保存改好的文件：

```json
{"noteId": "n1", "revision": 3, "document": "/tmp/agent-runtime-4f2c/1/报告.docx"}
```

`runtime-mcp` 先检查类型和大小，再上传文件，并把参数值换成文件名，重名时加上序号。Service 收到的 `document` 是 `报告.docx`，用参数名取得文件：

```kotlin
val file = call.file("document")
file.inputStream().use { store.replace(noteId, revision, it) }
```

`replace` 是 Service 自己的代码。它先把内容写入临时文件并检查，再改名替换原文件。`revision` 与读取时不同，说明原文件已被改过，应当返回 `CONFLICT`，不要覆盖。能力为 `safe` 时，判断两次请求是否相同也要比较文件内容。

答复后 SDK 关闭这些文件，长任务要在 `accept` 之前存好内容。

Android 应用在 `client.call` 里用 `files` 参数附上文件，并在 `document` 里填写文件名。

## 接口改动

- **服务接口**：`InvokeResult` 和 `InvokeRequest` 末尾各增加 `@nullable AttachedFile[] files`。`AttachedFile` 包含 `name`、可选的 `mimeType`、可选的 `publicPath`（以公共目录名开头的相对路径，只用于返回）、`writable` 和 `ParcelFileDescriptor content`。
- **参数 Schema**：增加标记 `x-file`，只能写在最外层的字符串参数或字符串数组的 `items` 上，写在别处时描述符校验失败。`service-sdk` 检查参数时一并核对：标记的参数必须有对应的文件，附带的文件也必须有参数引用，否则返回 `INVALID_REQUEST`，不执行。不用 SDK 的 Service 要自己核对。
- **响应封套**：增加可选的 `files`，每项包含 `fileId`、`name`、`size`、`writable`，以及可选的 `mimeType` 和 `publicPath`。
- **请求封套**：字节流连接的 `call` 增加可选的 `files`，每项包含 `fileId`、`name`、`size` 和可选的 `mimeType`。只接受这条连接自己上传的文件。
- **本机接口**：`IRuntimeConnection` 末尾增加两个方法。`@nullable ParcelFileDescriptor openFile(String fileId)` 只查登记表，不等待其他操作，文件不可用时返回空。`oneway void callWithFiles(in byte[] request, in AttachedFile[] files)` 与 `call` 相同，另带文件。
- **新请求 `readFile`**：只用于字节流连接。参数为 `fileId` 和 `offset`，响应带一段原始字节，并用 `eof` 表示是否读完。
- **新请求 `writeFile`**：只用于字节流连接。请求带 `offset` 和一段原始字节。第一块不带 `fileId`，由响应返回，后面各块都带上它。
- **帧格式**：长度字段的最高位为 1 时，JSON 后面跟 4 字节长度和相应的原始字节，最多 256 KiB。最高位为 0 的帧与现在相同。目前只有 `readFile` 的响应和 `writeFile` 的请求使用。
- **错误码**：增加 `FILE_UNAVAILABLE`。编号不存在、已过期、不属于这条连接或授权已撤销时都返回它，不区分原因。

以上 AIDL 改动已用 `aidl --checkapi=compatible` 与当前快照比较，符合只在末尾追加的规则。

## 各模块的改动

| 模块 | 返回文件 | 估计行数 | 把文件交给 Service | 估计行数 |
|---|---|---|---|---|
| `contract` | 接口、封套字段、`readFile` 的编解码、帧格式、上限和错误码 | 100 | 接口、封套字段、`writeFile` 的编解码、检查 `x-file` 的位置 | 60 |
| `service-sdk` | `attach`，识别公共目录，答复送达或放弃后关闭描述符 | 85 | 核对文件与参数、`call.file`，答复后关闭 | 55 |
| `runtime-service` | 文件登记表、收到结果时登记、处理 `openFile` 和 `readFile`、核对读写权限、撤权和断连时清理 | 210 | 处理 `writeFile`、临时文件和上限、随调用交出描述符 | 120 |
| `client-sdk` | `files`、`openFile` 和 `openFileDescriptor` | 40 | `call` 的 `files` 参数 | 35 |
| `runtime-client` | 帧格式和并发读取 | 60 | 并发上传 | 45 |
| `guest-bridge` | 转发 `readFile` 和帧里的原始字节 | 10 | 转发 `writeFile` | 5 |
| `runtime-mcp` | 查找共享目录并转换路径、下载到本地目录、把路径写进结果 | 160 | 识别文件参数、检查类型和大小、上传并替换参数值 | 90 |
| 合计 | | 665 | | 410 |

两部分共约 1075 行。测试、协议样例和文档另计。

实现时注意三点：

- 系统把 `openFile` 返回的描述符发出后会关闭它，因此 Runtime 要返回副本。
- 副本与原描述符共用读取位置。Runtime 和 `client-sdk` 的输入流都按指定位置读取，不使用当前位置，否则同时读取会互相干扰。应用自己使用可写的描述符时也要指定位置。
- Runtime 为上传的文件分别打开一个写描述符和一个只读描述符，然后立即删除文件名，只把只读的交给 Service。这样 Runtime 意外退出也不会留下文件。

## 归属、回收和上限

- 文件属于发起调用的那条连接，与调用和订阅的规则一致。断开后全部关闭，不转给新连接。同一台虚拟机里的程序共用一条连接，本来就是同一个调用方。
- Service 被撤权、停用或卸载时，关闭它的文件，分块读取随即停止。登记后再检查一次授权，避免撤权与返回同时发生时漏掉。
- 已经交给 Android 应用的描述符无法收回，可写的仍然能写。Android 撤销临时授权时也是这样。
- 调用方已经收到超时答复后，迟到结果里的文件直接关闭。
- Service 进程退出不影响已经返回的文件。
- 上传的文件只能用于一次调用，交给 Service 或调用被拒绝后，Runtime 关闭自己的描述符。

| 项目 | 默认值 | 达到上限时 |
|---|---|---|
| 一次返回的文件 | 8 个 | SDK 拒绝添加；不用 SDK 的 Service 超出时按违反契约处理 |
| 一次调用附带的文件 | 8 个 | `INVALID_REQUEST` |
| 保留时间 | 最后一次读写后 10 分钟 | 关闭 |
| 每条连接保留的文件 | 32 个 | 关闭最早的 |
| 全局保留的文件 | 256 个 | 关闭最早的 |
| 每条连接同时进行的读取和上传 | 与发现、健康查询和取消合计 16 个 | `RESOURCE_EXHAUSTED` |
| `runtime-mcp` 自动下载的单个文件 | 64 MiB | 不下载，在 `files` 中说明原因 |
| 上传的内容 | 单个 64 MiB，每条连接合计 256 MiB，全局合计 1 GiB | `RESOURCE_EXHAUSTED` |

Runtime 不缓存返回的内容，也不缓存 Android 应用交给 Service 的内容，因此不限制这些文件的大小。上传的内容要暂存在 Runtime 的临时文件里，所以有上限。

## 安全

- Runtime 只接受普通文件，不接受管道和套接字。描述符的实际读写权限必须与 `writable` 一致，可写的必须同时可读，避免误交出可写的描述符。不一致时，Service 返回的文件按违反契约处理，调用方交来的文件返回 `INVALID_REQUEST`。文件大小在登记时读取，分块读取时发现文件变短则返回 `FILE_UNAVAILABLE`。
- 读取可能被 Service 提供的特殊文件系统卡住，因此分块读取在后台线程进行，每个 Service 同时最多占用一个线程，不影响调用和取消。Android 应用自己读文件，卡住时只影响它自己。
- 文件名由 Service 填写，不可信。`runtime-mcp` 去掉路径分隔符和控制字符并限制长度，为每个文件新建一个带序号的子目录，仅当前用户可以访问。写入时不覆盖已有文件，不设置执行权限，内容超过声明的大小就停止。
- 调用方填写的文件名同样不可信。名称重复，或含有路径分隔符和控制字符时，`service-sdk` 返回 `INVALID_REQUEST`，不执行。文件内容由 Service 检查。
- `runtime-mcp` 上传时只接受普通文件和绝对路径，以启动它的用户的权限读取。路径写在工具参数里，Harness 请用户确认时能看到要交出哪个文件。
- `accept` 和 `maxSize` 只用于提前拒绝，不能代替 Service 自己的检查。
- 下载的文件默认写入新建的临时目录，退出时删除。`--files DIR` 可以指定目录，其中的文件不自动删除。
- `publicPath` 由 Service 填写，不可信。`runtime-mcp` 只接受共享目录下的路径，不接受 `..`。虚拟机本来就能读写这些目录，本方案不增加它的权限。

## 传输失败

**上传失败**时调用还没有发出，`runtime-mcp` 返回错误并注明未执行，Agent 可以重试。

**下载失败**时调用已经执行，不能让 Agent 重做操作。结果保持 `ok`，对应的文件没有 `path`，改为用 `problem` 说明原因，下载了一部分的文件要删除。

上传和下载都计入本次工具调用的时限，时间用完就停止并说明。

没有可写目录的 Microdroid 载荷本期只能得到文件信息，得不到路径。

## 版本

放进 1.0 正式版，接口版本仍为 1。目前是 `1.0.0-alpha.2`，§4.4 说明测试版之间互不兼容，正式版起才承诺兼容。Runtime、Bridge、`runtime-mcp` 和 SDK 需要一起更新。

如果在 1.0 之后再加，就要把两套接口版本都升到 2，Bridge 也要支持多版本协商。旧程序收到带原始字节的帧会当作长度非法而断开连接，`RuntimeResponse` 是公开类，增加字段也会破坏 SDK 的兼容性。因此应当赶在 1.0 之前完成。

## 验证

- **前提（已确认）**：在麒麟100 和强制模式的 Android 16 模拟器上，不同签名的应用能读取从私有目录打开的描述符，打开文件的应用退出后仍可读取。麒麟100 测试时 SELinux 为 Permissive，已另外查询策略，确认允许读取。
- **内容**：0 字节、1 字节、恰好一块、多一字节和 64 MiB 的文件，两个方向传输后摘要一致。Android 应用、虚拟机和 `--pair` 三种接入都要测。
- **可写的描述符**：两台设备的 SELinux 策略都允许其他应用通过描述符写入私有文件，还需要实测。只读的描述符写入失败，实际权限与 `writable` 不一致时调用方收到 `INVALID_SERVICE_RESPONSE`。
- **修改并保存**：Agent 得到副本，修改后通过保存能力交回，Service 里的原文件随之更新。`revision` 已变化时不覆盖。标记的参数没有对应文件，或文件没有参数引用时，都不执行。
- **上传**：类型不符、超过 `maxSize` 时不上传。上传中断、超过上限、大小不符，或使用其他连接的 `fileId` 时，调用不执行。结束后临时文件占用的空间恢复原值。
- **共享目录**：在 Alpine 虚拟机里能从挂载表读到标签。Agent 直接得到原文件的路径并能读取，`runtime-mcp` 退出后文件还在。目录没有挂载、路径含 `..` 或大小不一致时，改用分块读取。
- **帧格式**：Kotlin 和 Rust 共用带原始字节的样例，两边都能读写。长度超限时关闭连接。
- **速度**：在真机上分别测量三种接入，并与直接读文件比较。
- **其他消息**：大文件传输期间，其他调用、取消和事件不丢失，延迟没有明显增加。
- **归属**：用另一条连接的 `fileId` 读取、撤权、断连和过期后读取，都返回 `FILE_UNAVAILABLE`，`openFile` 返回空。
- **泄漏**：反复超时、重复答复、违反契约和断连后，Runtime 和 Service 的描述符数量恢复原值。
- **描述符**：传入管道和会卡住的文件，其他 Service 的调用和读取照常。

## 后续

1. 把一个 Service 返回的 `fileId` 直接用于调用另一个 Service，例如拍照后交给 OCR。Runtime 转交描述符，内容不进入虚拟机。请求封套已经能带 `fileId`，到时只需放开“自己上传”的限制，并确定由谁授权。
2. MCP 的文件扩展定稿后，由 `runtime-mcp` 把 `x-file` 转成它的标记，支持该扩展的 Harness 就能让用户选择文件。Service 不用改。
