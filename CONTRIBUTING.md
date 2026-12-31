# 参与开发

从 `main` 新建分支，通过 PR 合并。提交前请运行：

```sh
./gradlew assembleDebug testDebugUnitTest checkApi :contract:checkAidl :runtime-service:checkRuntimeDependencies
(cd guest && cargo fmt --check && cargo clippy --workspace --all-targets -- -D warnings && cargo test)
```

- 修改接口或协议时，同步更新 `contract/wire/` 下的文档和样例，Kotlin 和 Rust 的测试都会读取这些样例。
- `runtime-service` 只能依赖 `contract`，不能依赖任何 Service 或 SDK，由 `checkRuntimeDependencies` 检查。各模块的职责见[模块边界](docs/design/modules.md)。
- 修改测试 Service 的能力时，用 `UPDATE_DESCRIPTORS=1 ./gradlew :testing:fixture-service:testAlphaDebugUnitTest` 重新生成描述符。
- 改动影响使用方式时，同步更新文档，见[编写文档](#编写文档)。

## 构建和单元测试

需要的 JDK、Android SDK 和 Rust 见[快速上手](README.md#1-准备环境)。

```sh
./gradlew assembleDebug testDebugUnitTest     # Android 部分
(cd guest && cargo test)                      # 虚拟机部分
```

构建产物可以放到其他磁盘：Gradle 加 `-PbuildRoot=<目录>`，Rust 设置 `CARGO_TARGET_DIR`。此时文档里各条命令的产物路径也要相应修改。

## 检查接口有没有被改坏

已发布的接口只能增加，不能删改。下面的命令把当前代码与各模块 `api/` 目录里的快照比较，CI 也会执行：

```sh
./gradlew checkApi :contract:checkAidl
```

| 检查 | 快照 | 有意改动后怎么更新 |
|---|---|---|
| SDK 的公开接口 | `<模块>/api/<模块>.api` | `./gradlew updateApi` |
| Binder 接口，只允许在末尾追加 | `contract/api/aidl/` | 发布新版本时执行 `./gradlew :contract:updateAidl` |
| 权限名、错误码等固定取值，由 `:contract` 的单元测试检查 | `contract/api/names.txt` | `UPDATE_NAMES=1 ./gradlew :contract:testDebugUnitTest` |

1.0 正式版发布后，更新快照时只应出现新增的行。`runtime-service/src/test/resources/stored/` 保存各版本写下的授权、准入和占用记录，用来检查新 Runtime 还能读取它们。记录格式变化时增加目录，不要改已有的文件。

## 验证 SDK 离线包

准备 JDK 17、Android SDK 35 和 build-tools 34。示例工程自带 Gradle 8.11.1 Wrapper：

```sh
./gradlew sdkZip notesZip
scripts/test-sdk.sh build/distributions/agent-runtime-sdk-1.0.0-alpha.2.zip
```

脚本把同目录的两个 ZIP 解压到临时目录，检查许可证和 POM，只从解压的仓库解析三个构件，编译示例 APK 并运行单测。Gradle、插件和第三方依赖已缓存时，可在脚本命令末尾加 `--offline`。

## 设备测试

> [!WARNING]
> 设备测试会清除 Runtime 和测试 Service 的数据，请使用专用模拟器。

```sh
python3 scripts/device_tests.py --reboot      # 功能测试，包含一次重启
python3 scripts/device_tests.py --measure     # 性能测量
python3 scripts/device_tests.py --filter DiagnosticsTest  # 被动观察、权限和真实调用快照
```

脚本使用 `PATH` 中的 `adb`，有多台设备时用 `ANDROID_SERIAL` 指定。测试结果记录在 [`docs/reports/`](docs/README.md#测试报告)。

## 虚拟机端到端测试

需要支持 `adb root` 的设备。`vm` 方式在 Android 内用 QEMU 软件模拟一台 Linux 虚拟机，不使用 AVF。

```sh
scripts/guest_vm/prepare.sh                   # 只在首次使用 vm 方式前执行
python3 scripts/guest_tests.py                # tcp、unix、loopback、vm 四种传输方式
```

先运行一次设备测试，它会装好测试应用和测试 Service。`tcp` 用一个网络命名空间代替虚拟机，网络接口与 AVF 相同，用户允许虚拟机的步骤由测试应用代做。设备上正在运行 AVF 虚拟机时不能使用。

`avf` 方式使用应用已经在 AVF 中运行的 Linux 虚拟机，例如 [Podroid](https://github.com/ExTV/Podroid)，同样经 TCP 连接。脚本会给虚拟机和宿主加上 `11.99.3.0/28` 的地址，并修改虚拟机的默认路由。把 `guest/target/aarch64-unknown-linux-musl/release/` 里的 `guest-bridge`、`guest-testkit`、`runtime-cli` 和 `runtime-mcp` 放进虚拟机的 `PATH`，然后以 root 在虚拟机里运行 `guest-testkit serve vsock:any:7200`，再从电脑上执行：

```sh
adb shell /apex/com.android.virt/bin/vm list  # 查看虚拟机的 CID
python3 scripts/guest_tests.py --transport avf --cid <CID>
```

## AVF 测试

需要支持 AVF 的设备，其他设备会自动跳过。先用 NDK 构建载荷：

```sh
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$NDK/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android34-clang
rustup target add aarch64-linux-android
(cd guest && cargo build --release --target aarch64-linux-android -p avf-payload)
mkdir -p out/avf/arm64-v8a && cp guest/target/aarch64-linux-android/release/libavf_payload.so out/avf/arm64-v8a/
ORG_GRADLE_PROJECT_avfPayloadDir=$PWD/out/avf python3 scripts/device_tests.py --filter AvfTest
```

## 编写文档

| 目录 | 放什么 |
|---|---|
| `README.md` | 项目是什么、快速上手和文档入口。不写参考资料 |
| `docs/guides/` | 照着做的步骤，按读者要完成的事划分 |
| `docs/reference/` | 用到时查的字段、命令、错误码和上限 |
| `docs/design/` | 为什么这样设计。尚未实现的方案放在 `proposals/` |
| `docs/reports/` | 测试记录，文件名以日期开头 |
| `contract/wire/README.md` | 协议格式，与样例放在一起 |

- **一件事只在一处完整说明。** 其他地方需要时，用一句话概括并加上链接。
- **现状、规划和测试记录分开写。** 方案实现后，把内容并入设计文档，删除对应的方案。
- **报告写完后不再改结论。** 重新测试时新建一份。
- **设计文档的章节号保持不变。** 代码注释和测试按编号引用，删去内容时保留标题。
- 新增或移动文档时，更新[文档目录](docs/README.md)和指向它的链接。
