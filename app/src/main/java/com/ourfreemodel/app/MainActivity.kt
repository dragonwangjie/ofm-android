package com.ourfreemodel.app

import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Our Free Model 安卓壳。
 *
 * Node 运行时以「名为 libnode.so 的 ELF 可执行文件」放在 nativeLibraryDir
 * （/data/app/<pkg>/lib/arm64，该目录有 exec 权限），app 直接 exec 它启动服务，
 * WebView 加载管理页面。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var loading: ProgressBar
    private lateinit var statusText: TextView

    // 默认端口；服务端在 18900 被占用时会自动 fallback 到随机空闲端口，
    // 实际端口从服务日志解析（bootstrapUrl）或数据目录 settings.json 读取。
    @Volatile private var servicePort = 18900
    @Volatile private var bootstrapUrl: String? = null
    @Volatile private var nodeProcess: Process? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        loading = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            visibility = View.VISIBLE
        }
        statusText = TextView(this).apply {
            text = "正在启动本地服务…"
            textSize = 14f
            setTextColor(Color.DKGRAY)
            val p = (12 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
            visibility = View.GONE
        }

        root.addView(statusText)
        root.addView(loading)
        root.addView(webView)
        setContentView(root)

        configureWebView()
        requestStoragePermissionForLog()
        boot()
    }

    /** Android 11+ 请求 MANAGE_EXTERNAL_STORAGE（用于把诊断日志写到 Download）。 */
    private fun requestStoragePermissionForLog() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                if (!android.os.Environment.isExternalStorageManager()) {
                    val intent = android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                    runCatching { startActivity(intent) }
                }
            } else {
                if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
                }
            }
        } catch (e: Exception) { }
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = this@MainActivity.webView.settings.userAgentString + " OFM-Android/1"
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: android.webkit.WebResourceRequest?
            ): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                loading.visibility = View.GONE
                webView.visibility = View.VISIBLE
                statusText.visibility = View.GONE
            }
        }
    }

    /** 启动流程：解压 -> exec libnode -> 等端口 -> 登录 -> 打开页面。 */
    private fun boot() {
        // 外部日志：/sdcard/Android/data/<pkg>/files/ofm.log，用户文件管理器可读
        extLog("=== boot start ${java.util.Date()} ===")
        thread {
            try {
                // 清理上次残留的 node 服务进程（App 被滑动关闭时 onDestroy 不保证执行）
                extLog("step: killStale")
                killStaleNode()

                setStatus("正在解压服务文件…")
                extLog("step: extract")
                val appDir = ensureExtracted()

                setStatus("正在启动服务…")
                extLog("step: startNode")
                val nodeProc = startNode(appDir)
                nodeProcess = nodeProc

                setStatus("等待服务就绪…")
                extLog("step: waitForService")
                if (!waitForService(nodeProc)) {
                    val tail = try { File(filesDir, "ofm.log").readText().takeLast(300) } catch (e: Exception) { "" }
                    setStatus("服务启动失败，日志：ofm.log\n$tail")
                    extLog("step: FAILED waiting for service; procAlive=${nodeProc.isAlive}")
                    return@thread
                }

                setStatus("正在登录管理页…")
                extLog("step: login")
                loginManagement()

                setStatus("正在打开…")
                extLog("step: open webview")
                val url = bootstrapUrl ?: "http://127.0.0.1:$servicePort/"
                runOnUiThread { webView.loadUrl(url) }
            } catch (t: Throwable) {
                t.printStackTrace()
                extLog("step: FAILED ${t.message}")
                setStatus("启动失败: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun setStatus(text: String) {
        runOnUiThread { statusText.text = text }
    }

    /**
     * 杀掉上次残留的 node 服务进程（App 被滑动关闭 / 崩溃时 onDestroy 不保证执行，
     * 残留进程占着数据目录锁和端口，导致下次启动失败）。
     * 遍历 /proc 找 cmdline 含 libnode.so 的进程（同 uid，可杀）。
     */
    private fun killStaleNode() {
        try {
            val myUid = android.os.Process.myUid()
            var killed = 0
            for (pidFile in java.io.File("/proc").listFiles() ?: emptyArray()) {
                val name = pidFile.name
                if (!name.all { it.isDigit() }) continue
                val pid = name.toIntOrNull() ?: continue
                if (pid == android.os.Process.myPid()) continue
                val cmdline = java.io.File(pidFile, "cmdline")
                if (!cmdline.canRead()) continue
                try {
                    val cmd = cmdline.readText().trim('\u0000', '\n')
                    if (cmd.contains("libnode.so")) {
                        android.os.Process.killProcess(pid)
                        killed++
                    }
                } catch (e: Exception) { }
            }
            extLog("killStale: killed=$killed")
        } catch (t: Throwable) {
            extLog("killStale: err ${t.message}")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // 主动杀 node 进程，避免残留占用数据目录/端口
        try {
            nodeProcess?.destroy()
            nodeProcess?.waitFor()
            extLog("onDestroy: node process killed")
        } catch (e: Exception) {
            try { nodeProcess?.destroyForcibly() } catch (e2: Exception) { }
        }
    }

    /** 写诊断日志到外部存储（用户文件管理器可读），同时写私有目录。 */
    private fun extLog(msg: String) {
        try {
            val f = File(getExternalFilesDir(null) ?: filesDir, "ofm.log")
            java.io.FileOutputStream(f, true).use { it.write("$msg\n".toByteArray()) }
            File(filesDir, "ofm.log").appendText("$msg\n")
        } catch (e: Exception) { }
        // 额外镜像到共享 Download，便于诊断
        try {
            val mf = File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS), "ofm.log")
            java.io.FileOutputStream(mf, true).use { it.write("$msg\n".toByteArray()) }
        } catch (e: Exception) { }
    }

    /** 把服务文件集解压到 filesDir/ofm-app，返回该目录。 */
    private fun ensureExtracted(): File {
        val appDir = File(filesDir, "ofm-app")
        val marker = File(filesDir, ".ofm-extracted-v2")
        if (marker.exists() && appDir.exists()) return appDir
        appDir.deleteRecursively()
        appDir.mkdirs()
        extractAssetDir("app", appDir)
        marker.writeText("ok")
        return appDir
    }

    /** 递归解压 assets 里的一个目录到目标。 */
    private fun extractAssetDir(assetPath: String, targetDir: File) {
        val children = assets.list(assetPath)
        if (children.isNullOrEmpty()) {
            targetDir.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                FileOutputStream(targetDir).use { output -> input.copyTo(output) }
            }
            return
        }
        targetDir.mkdirs()
        for (child in children) {
            val sub = "$assetPath/$child"
            if (assets.list(sub).isNullOrEmpty()) {
                val f = File(targetDir, child)
                assets.open(sub).use { input ->
                    FileOutputStream(f).use { output -> input.copyTo(output) }
                }
            } else {
                extractAssetDir(sub, File(targetDir, child))
            }
        }
    }

    /**
     * exec nativeLibraryDir 里的 libnode.so 启动服务。
     * nativeLibraryDir（/data/app/<pkg>/lib/arm64）是唯一有 exec 权限的位置。
     */
    private fun startNode(appDir: File): Process {
        val nativeLibDir = applicationInfo.nativeLibraryDir
        val nodeBin = File(nativeLibDir, "libnode.so")
        extLog("nodeBin=$nodeBin exists=${nodeBin.exists()}")
        if (!nodeBin.exists()) {
            extLog("ERROR: libnode.so not found in $nativeLibDir")
            throw RuntimeException("未找到 libnode.so 于 $nativeLibDir")
        }
        extLog("nodeBin.canExecute=${nodeBin.canExecute()}")

        val serviceEntry = File(appDir, "ofm-root/packages/standalone/cli.mjs")
        val serviceMjs = File(appDir, "ofm-root/packages/standalone/service.mjs")
        extLog("cli.mjs exists=${serviceEntry.exists()} size=${if (serviceEntry.exists()) serviceEntry.length() else -1}")
        extLog("service.mjs exists=${serviceMjs.exists()} size=${if (serviceMjs.exists()) serviceMjs.length() else -1}")
        extLog("appDir=${appDir.absolutePath} exists=${appDir.exists()}")
        val dataDir = File(File(filesDir.parentFile, "ofm-data"), "data") // 私有目录：支持 chmod 0700

        // 先跑一个 node 自检（-e），确认 node 二进制本身能工作。
        // 若 ofm.log 出现 NODE_SELFTEST_OK，则 node 正常、问题在 cli.mjs；
        // 若没有，则是 node 二进制/运行环境问题。
        val selftest = ProcessBuilder(
            nodeBin.absolutePath,
            "-e",
            "console.log('NODE_SELFTEST_OK', process.version, process.platform, process.arch, process.execPath); console.error('NODE_SELFTEST_ERR_FD2');"
        )
        selftest.environment().put("LD_LIBRARY_PATH", nativeLibDir)
        selftest.redirectErrorStream(true)
        try {
            val st = selftest.start()
            val stOut = st.inputStream.bufferedReader().readText()
            extLog("NODE_SELFTEST exit=${st.waitFor()} out=$stOut")
        } catch (t: Throwable) {
            extLog("NODE_SELFTEST threw: ${t.message}")
        }

        // 第二个自检：import cli.mjs 看模块图能否加载（不运行，只验证依赖完整）。
        val cliPath = serviceEntry.absolutePath
        val impJs = "import('file://' + process.argv[1]).then(()=>console.log('CLI_IMPORT_OK')).catch(e=>{console.error('CLI_IMPORT_FAIL', e && e.stack ? e.stack : String(e)); process.exit(7)})"
        val impTest = ProcessBuilder(
            nodeBin.absolutePath,
            "-e",
            impJs,
            cliPath
        )
        impTest.environment().put("LD_LIBRARY_PATH", nativeLibDir)
        impTest.redirectErrorStream(true)
        try {
            val it = impTest.start()
            val itOut = it.inputStream.bufferedReader().readText()
            extLog("CLI_IMPORT exit=${it.waitFor()} out=$itOut")
        } catch (t: Throwable) {
            extLog("CLI_IMPORT threw: ${t.message}")
        }

        val pb = ProcessBuilder(
            nodeBin.absolutePath,
            serviceEntry.absolutePath,
            "--port", servicePort.toString(),
            "--data-dir", dataDir.absolutePath,
            "--no-refresh"
        )
        pb.directory(appDir)
        val env = pb.environment()
        // 让动态链接器优先在 nativeLibraryDir 找依赖（含随包分发的 libc++_shared.so）
        env["LD_LIBRARY_PATH"] = nativeLibDir
        // 插件平台的 helper 存储检查要求数据目录 mode & 63 == 0（0700）。
        // proot/共享存储上 chmod 可能不生效，启动前检查并在日志里记录，
        // 避免卡在「等待服务就绪」时无法定位是权限问题。
        val ds = dataDir
        if (!ds.exists()) ds.mkdirs()
        if (!ds.setWritable(true, false)) extLog("WARN: dataDir setWritable(false) failed: ${ds.absolutePath}")
        extLog("dataDir=${ds.absolutePath} exists=${ds.exists()} writable=${ds.canWrite()}")
        env["OFM_HOME"] = dataDir.absolutePath
        env["OUR_FREE_MODEL_FREE_TRANSPORT"] = "node"
        env["HOME"] = filesDir.absolutePath
        env["TMPDIR"] = cacheDir.absolutePath

        // 子进程输出用读流捕获（不重定向文件——快速崩溃时文件重定向可能丢输出），
        // 全部打进 extLog，确保 cli.mjs 的 stderr 一定能被看到。
        val logFile = File(filesDir, "ofm.log")
        pb.redirectErrorStream(true)

        val proc = try {
            pb.start().also { extLog("exec: started") }
        } catch (t: Throwable) {
            extLog("exec FAILED: ${t.message}")
            throw t
        }

        // 主动读子进程输出流，逐行写 extLog + 抓 bootstrap URL
        thread(isDaemon = true) {
            try {
                val reader = proc.inputStream.bufferedReader()
                var line: String?
                while (true) {
                    line = reader.readLine() ?: break
                    extLog("[node] $line")
                    if (bootstrapUrl == null) {
                        val m = Regex("(http://127\\.0\\.0\\.1:(\\d+)/[^\\s]*)").find(line)
                        if (m != null && m.groupValues.size > 2) {
                            bootstrapUrl = m.groupValues[1]
                            m.groupValues[2].toIntOrNull()?.let { servicePort = it }
                            extLog("resolved servicePort=$servicePort bootstrapUrl=$bootstrapUrl")
                        }
                    }
                }
            } catch (e: Exception) { }
        }

        // 进程退出时记录退出码（诊断）
        thread(isDaemon = true) {
            try {
                extLog("proc exit=${proc.waitFor()}")
            } catch (e: Exception) { }
        }
        return proc
    }

    /**
     * 轮询等待服务端口就绪。
     * 端口优先用 bootstrapUrl 解析出的实际端口，其次用 servicePort（默认 18900）。
     * 首次启动解压 76MB assets + Node 首次初始化可能较慢，超时放宽到 300 秒。
     */
    private fun waitForService(proc: Process? = null): Boolean {
        val logFile = File(filesDir, "ofm.log")
        for (i in 0 until 1000) {  // 最多 1000 * 300ms = 300s
            val port = bootstrapUrl?.let { runCatching { URL(it).port }.getOrNull() } ?: servicePort
            val url = URL("http://127.0.0.1:$port/health")
            try {
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 1000
                conn.readTimeout = 1000
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..399) return true
            } catch (e: Exception) { }
            if (proc != null && !proc.isAlive) {
                extLog("service process died during wait")
                return false
            }
            // 每 30 次（约 9 秒）把日志尾部刷到屏幕，实时看到 node 输出
            if (i % 30 == 0) {
                val tail = try { logFile.readText().takeLast(400) } catch (e: Exception) { "" }
                val alive = proc?.isAlive ?: false
                setStatus("等待服务就绪… (${(i*300)/1000}s, node alive=$alive)\n$tail")
            }
            try { Thread.sleep(300) } catch (e: InterruptedException) { return false }
        }
        return false
    }

    /** 用 managementKey 换管理会话，把 cookie 注入 WebView，免手动登录。 */
    private fun loginManagement() {
        val settingsFile = File(File(filesDir.parentFile, "ofm-data"), "data").let { File(it, "settings.json") }
        if (!settingsFile.exists()) return
        val json = JSONObject(settingsFile.readText())
        val key = json.optString("managementKey").ifEmpty { json.optString("forwardKey") }
        if (key.isEmpty()) { extLog("login: no managementKey/forwardKey in settings.json (skipped)"); return }

        // 使用实际端口（可能已 fallback），避免误连 18900
        val port = bootstrapUrl?.let { runCatching { URL(it).port }.getOrNull() } ?: servicePort
        val conn = URL("http://127.0.0.1:$port/api/management/session")
            .openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write("{\"key\":\"$key\"}".toByteArray()) }
        val code = conn.responseCode
        val setCookies = conn.headerFields["Set-Cookie"] ?: emptyList()
        conn.disconnect()

        if (code !in 200..299) return
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setCookie("http://127.0.0.1:$port", setCookies.joinToString("; "))
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }
}
