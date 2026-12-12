# Our Free Model · Android APK

把 [dsh-our-free-model](https://github.com/Ebony-Vinyl/dsh-our-free-model) 的独立本地服务打包成安卓 APK：
APK 内嵌 Node.js 运行时，启动后在本地拉起服务，WebView 打开管理界面，
开箱即用免费模型（DeepSeek V4.1 Flash 免费版、GLM 5.3 Flash 免费版等）。

## 为什么这样打包

安卓 SELinux 禁止应用在私有 data 目录**执行** ELF 可执行文件（`app_data_file` 无 exec
权限），但 `nativeLibraryDir`（`/data/app/<pkg>/lib/arm64`，由 APK 的
`jniLibs/arm64-v8a/` 填充，`extractNativeLibs` 解压）**有执行权限**。

因此：交叉编译出的 **node 可执行文件改名为 `libnode.so`** 放进 `jniLibs/arm64-v8a/`，
安装后被系统放到 nativeLibraryDir，app 直接 `exec` 它启动服务。不需要 JNI 桥。

## 仓库结构

```
app/                    安卓工程（Kotlin + WebView 壳）
  src/main/java/.../MainActivity.kt  exec libnode.so + 启动服务 + WebView
ofm-service/(CI 生成)   裁剪后的 standalone 服务文件集（纯 JS + 静态资源）
fetch-service.sh        从上游仓库拉取 standalone 服务并裁剪（不入库）
build-android.sh        交叉编译 node -> libnode.so + 打 patch + 布置 assets/jniLibs
.github/workflows/build.yml  CI：NDK 交叉编译 + Gradle 构建 + 上传 APK
```

## 本地构建

需要 Linux + JDK 17 + Android SDK（`ANDROID_HOME`）+ Android NDK（`ANDROID_NDK`）：

```bash
bash build-android.sh      # 产出 jniLibs/libnode.so + assets/app
gradle assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

## CI 构建

推送到 GitHub，Actions 的 `build-apk` workflow 自动完成：
NDK 交叉编译 Node → 打 trap-handler/zlib patch → 布置 jniLibs/assets →
打 APK → 上传 artifact。在 Actions 页面下载 `ofm-app-debug` artifact。

> Node 交叉编译在免费 2 核 runner 上需数小时；`actions/cache` 缓存编译中间产物
> 支持超时后续传。`--without-node-snapshot` 由构建脚本通过 patch 处理。

## 免责声明

- 本应用是客户端，免费模型由 OpenCode 公开网关等第三方上游提供，随时可能限流/下线。
- 免费车道请勿发送敏感内容；免费额度按出口 IP 限流。
