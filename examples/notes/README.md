# 示例记事本

一个有界面的记事本 App，同时也是一个第三方 Service。在界面上记的内容，Agent 能搜到；让 Agent 记的内容，打开 App 也能看到。

| 文件 | 作用 |
|---|---|
| [NoteService.kt](src/main/kotlin/NoteService.kt) | 用 `service-sdk` 提供 `search` 和 `add` 两项能力 |
| [MainActivity.kt](src/main/kotlin/MainActivity.kt) | 用 `client-sdk` 经 Runtime 调用这两项能力 |
| [NoteStore.kt](src/main/kotlin/NoteStore.kt) | 本机 SQLite 存储，按幂等键去重 |
| [service.json](src/main/assets/capability/service.json) | 能力描述符 |

## 构建和安装

准备 JDK 17、Android SDK 35 和 build-tools 34。在 Runtime 仓库根目录执行 `./gradlew sdkZip notesZip`，把 `build/distributions/` 下的 `agent-runtime-sdk-0.8.0.zip` 和 `notes-example.zip` 放到同一个空目录。`sdk-v0.8.0` 的发布附件里是旧的书架示例，不含记事本。在该目录执行：

```sh
unzip notes-example.zip
unzip agent-runtime-sdk-0.8.0.zip 'maven/*' -d notes
cd notes
./gradlew assembleDebug testDebugUnitTest
adb install -R build/outputs/apk/debug/notes-debug.apk
```

单独打开 `notes/` 即可。[settings.gradle.kts](settings.gradle.kts) 已把 `com.kylinos.ai.capability` 组限定到同级的 `maven/` 仓库，无需 Runtime 源码。首次构建仍需下载 Gradle、插件及通用依赖；缓存齐全后可加 `--offline`。安装要求 Android 14（API 34）及以上，`-R` 禁止覆盖已有应用。

## 试一试

1. 设备上要有 Runtime。打开「Runtime 管理」→「提供服务的应用」，核对包名 `com.example.notes` 和签名后允许「记事本示例」。已启用则跳过。
2. 打开记事本示例。如果提示等待授权，在「Runtime 管理」顶部点「处理申请」，勾选「记事」并允许。与 Runtime 同签名的应用通常不需要这一步。
3. 输入“买牛奶”，点「保存」，列表里出现这条记事。输入关键词点「搜索」可以过滤，清空输入框再点则列出全部。
4. 给一个已接入 Runtime 的 Agent 勾选「记事」，对它说“帮我记一下明天交房租”。回到记事本就能看到。再问它“我记过什么和牛奶有关的事”。

测试结束后，只卸载自己安装的包：`adb uninstall com.example.notes`。

## 改成自己的 Service

- 更换 `build.gradle.kts` 的 `namespace` 和 Kotlin 包名。把 `service.json` 的 `serviceId` 和 `MainActivity.kt` 里的 `SERVICE` 改成自己域名倒写的唯一标识，更新清单里的应用名。
- 改能力声明、输入格式和业务逻辑。保留 Service 的绑定权限、取消和截止时间检查，写操作保留幂等键去重。
- 只提供能力时，删掉 `client-sdk` 依赖、清单中的 `activity`、`MainActivity.kt` 和 `Replies.kt`，以及 `DescriptorTest.kt` 里的 `failuresAreNotAnEmptyList`。

上线前按 [Service 开发自查表](https://github.com/RuisongZhou/agent-runtime-service/blob/main/docs/Service开发自查表.md) 检查。
