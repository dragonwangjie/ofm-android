package com.ourfreemodel.app

import android.util.Log

/**
 * 通过 JNI 桥在 app 进程内启动 Node（libnode.so）。
 *
 * libnode.so 和 ofm_bridge.so 都放在 APK 的 lib/arm64-v8a/ 下，
 * 由 Android 解压到 nativeLibraryDir（允许加载和执行）。
 */
object NodeRuntime {
    private const val TAG = "OFM-Node"
    private var loaded = false

    /**
     * 显式加载桥。System.loadLibrary("ofm_bridge") 会自动连带它的依赖
     * libnode.so（同目录）。返回是否成功。
     */
    fun load(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("ofm_bridge")
            loaded = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "loadLibrary(ofm_bridge) failed", t)
            false
        }
    }

    /**
     * 在独立线程启动 node。argv[0] 应为 "node"，argv[1] 为 cli.mjs 路径，
     * 其余为服务参数。返回 0 表示线程已创建，-1 表示失败。
     */
    external fun nativeStartNode(argv: Array<String>): Long
}
