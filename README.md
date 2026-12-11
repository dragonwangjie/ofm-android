# Our Free Model · Android APK

把 [dsh-our-free-model](https://github.com/Ebony-Vinyl/dsh-our-free-model) 的独立本地服务打包成安卓 APK：
APK 内嵌 Node.js 运行时（`libnode.so`），启动时在 app 进程里拉起本地服务，
WebView 打开管理界面，开箱即用免费模型（DeepSeek V4.1 Flash 免费版、GLM 5.3 Flash
免费版等）。

## 为什么这样打包

安卓 SELinux 禁止应用在私有 data 目录**执行** ELF 可执行文件（`app_data_file` 无 exec
权限）。因此不能像桌面端那样把 `node` 可执行文件解压后 spawn —— 而是把 Node 交叉编译成
共享库 `libnode.so`，放在 APK 的 `lib/arm64-v8a/`（nativeLibraryDir，允许加载执行），
通过一个极小的 JNI 桥（`ofm_bridge.cpp`）在 app 进程内用 `node::Start()` 启动服务。

## 仓库结构

```
app/                    安卓工程（Kotlin + WebView 壳 + JNI 桥）
  src/main/cpp/ofm_bridge.cpp   JNI 启动桥
  src/main/java/.../NodeRuntime.kt   Kotlin 侧 JNI 接口
  src/main/java/.../MainActivity.kt  WebView + 启动流程
fetch-service.sh        从上游仓库拉取 standalone 服务并裁剪（不入库）
build-android.sh        交叉编译 Node -> libnode.so + 编译 JNI 桥 + 布置 assets/jniLibs
.github/workflows/build.yml  CI：编译 + 构建 APK + 上传 artifact
```

## 本地构建

需要 Linux + JDK 17 + Android SDK（`ANDROID_HOME`）+ Android NDK（`ANDROID_NDK`）：

```bash
bash build-android.sh      # 产出 jniLibs/*.so + assets/app
gradle assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

## CI 构建

推送到 GitHub，Actions 的 `build-apk` workflow 会自动完成：
NDK 交叉编译 Node → JNI 桥 → 打 APK → 上传 artifact。
在 Actions 页面下载 `ofm-app-debug` artifact 即可。

## 免责声明

- 本应用是客户端，免费模型由 OpenCode 公开网关等第三方上游提供，随时可能限流/下线。
- 免费车道请勿发送敏感内容；免费额度按出口 IP 限流。
