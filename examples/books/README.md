# 示例书架

一个 APK，两端代码。[LookupReceiver.kt](src/main/kotlin/LookupReceiver.kt) 把参数 `bookId` 发给 Runtime，Runtime 调用 [BookService.kt](src/main/kotlin/BookService.kt)，后者在 [Books.kt](src/main/kotlin/Books.kt) 的两条固定数据里查书。没有网络、数据库或桌面入口。

## 构建和安装

准备 JDK 17、Android SDK 35 和 build-tools 34。从 [Agent Runtime SDK 0.8.0](https://github.com/RuisongZhou/agent-runtime-service/releases/tag/sdk-v0.8.0) 下载 `agent-runtime-sdk-0.8.0.zip`、`books-example.zip` 和 `SHA256SUMS`，放在同一个空目录。在该目录执行以下命令。已解压示例时，跳过 `unzip books-example.zip`。

```sh
shasum -a 256 -c SHA256SUMS
unzip books-example.zip
unzip agent-runtime-sdk-0.8.0.zip 'maven/*' -d books
cd books
./gradlew assembleDebug testDebugUnitTest
adb install -R build/outputs/apk/debug/books-debug.apk
```

单独打开 `books/` 即可。[settings.gradle.kts](settings.gradle.kts) 已把 `com.kylinos.ai.capability` 组限定到同级的 `maven/` 仓库，无需 Runtime 源码。首次构建仍需下载 Gradle、插件及通用依赖；缓存齐全后可加 `--offline`。安装要求 Android 14（API 34）及以上，`-R` 禁止覆盖已有应用。

## 调用验证

1. 设备上要有 Runtime。打开「Runtime 管理」→「提供服务的应用」。如果「书目查询示例」待允许，核对包名 `com.example.books`、签名和「示例书架」后点「允许」。已启用则跳过。
2. 安装后稍等片刻，让 Runtime 登记书架，再用下面的命令查书。广播只接受持有 `android.permission.DUMP` 的调用方（如 adb shell），Service 本身只接受 Runtime 的绑定。
3. 若提示等待授权，在「Runtime 管理」顶部点「处理申请」，核对应用，勾选「示例书架」并允许，再执行一次命令。同签名的应用通常不需要这一步。若刚安装就提示找不到书架，请稍后重试。仍找不到时，检查服务是否启用、调用方是否勾选了它。

```sh
adb shell am broadcast --include-stopped-packages \
  -n com.example.books/.LookupReceiver --es bookId B01
```

`B01` 返回 `{"title":"月球邮局"}`，`B02` 返回 `{"title":"海底菜园"}`，`B99` 返回 `{"title":null}`。测试结束后，只卸载自己安装的包：`adb uninstall com.example.books`。

## 改成自己的 Service

- 更换 `build.gradle.kts` 的 `namespace` 和 Kotlin 包名。把 [service.json](src/main/assets/capability/service.json) 的 `serviceId` 与调用端目标改成自己域名倒写的唯一标识，更新清单里的应用名。
- 改能力声明、[输入格式](src/main/assets/capability/lookup.json) 和业务逻辑。保留 Service 的绑定权限、取消和截止时间检查。若新能力会写入数据，不能沿用 `read_only`。
- 只提供能力时，删掉 `client-sdk` 依赖、清单中的 `receiver`、`LookupReceiver.kt` 和 `LookupReceiverTest.kt` 即可。

按 [Service 开发自查表](https://github.com/RuisongZhou/agent-runtime-service/blob/main/docs/Service开发自查表.md) 检查：SDK 负责登记和身份校验；查询只读、无共享可变状态，等待连接和结果均有限时，不自动重试。用 `BooksTest` 检查重复查询和参数边界，用 `LookupReceiverTest` 区分未授权、服务不可用和结果未知。订阅、写入、后台任务及界面占用不涉及。
