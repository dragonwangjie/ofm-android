// JNI 桥：在 app 进程内通过 libnode.so 启动 Our Free Model 服务。
//
// 为什么不用 exec node 可执行文件？
//   Android 的 SELinux 禁止应用在私有 data 目录执行 ELF 可执行文件
//   （app_data_file 无 exec 权限）。共享库（libnode.so）放在 nativeLibraryDir
//   （apk_data_file，带 exec 权限）可被 dlopen 并执行代码，故走嵌入式 Node。
//
// 本桥只做三件事：
//   1. 接收 Kotlin 传来的 argv（node 入口脚本路径 + 参数）
//   2. 在独立 pthread 里调用 node::Start(argc, argv)，跑起服务
//   3. 通过回调把 node 退出码传回 Java

#include <jni.h>
#include <node.h>

#include <pthread.h>
#include <string>
#include <vector>

namespace {

// 传给 node 线程的参数。
struct NodeLaunchArgs {
  std::vector<std::string> argv;   // argv[0]=node, argv[1]=cli.mjs, ...
};

// node::Start 会在当前线程阻塞直到 node 退出。必须在独立线程跑。
void* NodeThreadMain(void* opaque) {
  NodeLaunchArgs* args = static_cast<NodeLaunchArgs*>(opaque);
  std::vector<char*> argv;
  argv.reserve(args->argv.size());
  for (const std::string& s : args->argv) {
    // node::Start 不改 argv，按 const_cast 传递即可。
    argv.push_back(const_cast<char*>(s.c_str()));
  }
  int rc = node::Start(static_cast<int>(argv.size()), argv.data());
  return reinterpret_cast<void*>(static_cast<intptr_t>(rc));
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_ourfreemodel_app_NodeRuntime_nativeStartNode(
    JNIEnv* env, jclass /*clazz*/, jobjectArray argvArray) {
  // 转换 Java String[] -> C++ argv。
  NodeLaunchArgs* args = new NodeLaunchArgs();
  const jsize n = argvArray != nullptr ? env->GetArrayLength(argvArray) : 0;
  for (jsize i = 0; i < n; ++i) {
    auto jstr = reinterpret_cast<jstring>(env->GetObjectArrayElement(argvArray, i));
    if (jstr == nullptr) continue;
    const char* utf = env->GetStringUTFChars(jstr, nullptr);
    if (utf != nullptr) {
      args->argv.emplace_back(utf);
      env->ReleaseStringUTFChars(jstr, utf);
    }
    env->DeleteLocalRef(jstr);
  }

  // 在独立线程里启动 node（避免阻塞 Binder/UI 线程）。
  pthread_t tid;
  int rc = pthread_create(&tid, nullptr, NodeThreadMain, args);
  if (rc != 0) {
    delete args;
    return -1;
  }
  // 线程为 daemon 性质：进程退出时随之消失；不 join，避免阻塞 Java 侧。
  pthread_detach(tid);
  return 0;
}
