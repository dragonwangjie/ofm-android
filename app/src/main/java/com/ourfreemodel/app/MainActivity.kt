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
import java.io.BufferedReader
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

    private val servicePort = 18900
    private var bootstrapUrl: String? = null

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
        boot()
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
                setStatus("正在解压服务文件…")
                extLog("step: extract")
                val appDir = ensureExtracted()

                setStatus("正在启动服务…")
                extLog("step: startNode")
                startNode(appDir)

                setStatus("等待服务就绪…")
                extLog("step: waitForService")
                if (!waitForService()) {
                    setStatus("服务启动超时")
                    extLog("step: TIMEOUT waiting for service")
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

    /** 写诊断日志到外部存储（用户文件管理器可读），同时写私有目录。 */
    private fun extLog(msg: String) {
        try {
            val f = File(getExternalFilesDir(null) ?: filesDir, "ofm.log")
            java.io.FileOutputStream(f, true).use { it.write("$msg\n".toByteArray()) }
            File(filesDir, "ofm.log").appendText("$msg\n")
        } catch (e: Exception) { }
    }

    /** 把服务文件集解压到 filesDir/ofm-app，返回该目录。 */
    private fun ensureExtracted(): File {
        val appDir = File(filesDir, "ofm-app")
        val marker = File(filesDir, ".ofm-extracted-v1")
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
    private fun startNode(appDir: File) {
        val nativeLibDir = applicationInfo.nativeLibraryDir
        val nodeBin = File(nativeLibDir, "libnode.so")
        extLog("nodeBin=$nodeBin exists=${nodeBin.exists()}")
        if (!nodeBin.exists()) {
            extLog("ERROR: libnode.so not found in $nativeLibDir")
            throw RuntimeException("未找到 libnode.so 于 $nativeLibDir")
        }
        extLog("nodeBin.canExecute=${nodeBin.canExecute()}")

        val serviceEntry = File(appDir, "ofm-root/packages/standalone/cli.mjs")
        val dataDir = File(filesDir, "ofm-data")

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
        env["OFM_HOME"] = dataDir.absolutePath
        env["OUR_FREE_MODEL_FREE_TRANSPORT"] = "node"
        env["HOME"] = filesDir.absolutePath
        env["TMPDIR"] = cacheDir.absolutePath

        // 子进程输出写日志文件（ofm.log），App 内可直接读，不依赖 logcat。
        val logFile = File(filesDir, "ofm.log")
        pb.redirectOutput(logFile)
        pb.redirectErrorStream(true)

        val proc = try {
            pb.start().also { extLog("exec: started pid=${it.pid()}") }
        } catch (t: Throwable) {
            extLog("exec FAILED: ${t.message}")
            throw t
        }

        // 后台线程轮询日志文件，抓 bootstrap 登录链接。
        thread(isDaemon = true) {
            try {
                var seen = 0L
                while (true) {
                    Thread.sleep(400)
                    if (!proc.isAlive && bootstrapUrl != null) break
                    if (bootstrapUrl == null) {
                        val txt = logFile.readText()
                        if (txt.length > seen) {
                            val m = Regex("(http://127\\.0\\.0\\.1:\\d+/[^\\s]*)").find(txt, seen.toInt())
                            if (m != null && m.groupValues.size > 1) bootstrapUrl = m.groupValues[1]
                            seen = txt.length.toLong()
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
    }

    /** 轮询等待服务端口就绪。 */
    private fun waitForService(): Boolean {
        val url = URL("http://127.0.0.1:$servicePort/health")
        for (i in 0 until 150) {  // 最多 150 * 300ms = 45s
            try {
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 1000
                conn.readTimeout = 1000
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..399) return true
            } catch (e: Exception) { }
            try { Thread.sleep(300) } catch (e: InterruptedException) { return false }
        }
        return false
    }

    /** 用 managementKey 换管理会话，把 cookie 注入 WebView，免手动登录。 */
    private fun loginManagement() {
        val settingsFile = File(filesDir, "ofm-data/settings.json")
        if (!settingsFile.exists()) return
        val json = JSONObject(settingsFile.readText())
        val key = json.optString("managementKey").ifEmpty { json.optString("forwardKey") }
        if (key.isEmpty()) return

        val conn = URL("http://127.0.0.1:$servicePort/api/management/session")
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
        cm.setCookie("http://127.0.0.1:$servicePort", setCookies.joinToString("; "))
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }
}
