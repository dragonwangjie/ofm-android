package com.ourfreemodel.app

import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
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
 * 服务代码从 assets 解压到私有目录，通过 JNI（ofm_bridge.so）在 app 进程内
 * 用 libnode.so 启动 Node 服务，再用 WebView 加载管理页面。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var loading: ProgressBar
    private lateinit var statusText: TextView

    private val servicePort = 18900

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
                request: WebResourceRequest?
            ): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                loading.visibility = View.GONE
                webView.visibility = View.VISIBLE
                statusText.visibility = View.GONE
            }
        }
    }

    /** 启动流程：解压 -> 加载 JNI -> 起 Node -> 等端口 -> 登录 -> 打开页面。 */
    private fun boot() {
        thread {
            try {
                setStatus("正在解压服务文件…")
                val appDir = ensureExtracted()

                setStatus("正在加载 Node 运行时…")
                if (!NodeRuntime.load()) {
                    setStatus("加载 Node 运行时失败")
                    return@thread
                }

                setStatus("正在启动服务…")
                startNode(appDir)

                setStatus("等待服务就绪…")
                if (!waitForService()) {
                    setStatus("服务启动超时")
                    return@thread
                }

                setStatus("正在登录管理页…")
                loginManagement()

                setStatus("正在打开…")
                val url = "http://127.0.0.1:$servicePort/"
                runOnUiThread {
                    webView.loadUrl(url)
                }
            } catch (t: Throwable) {
                t.printStackTrace()
                setStatus("启动失败: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun setStatus(text: String) {
        runOnUiThread {
            statusText.text = text
        }
    }

    /** 把服务文件集解压到 filesDir/ofm-app，返回该目录。 */
    private fun ensureExtracted(): File {
        val appDir = File(filesDir, "ofm-app")
        val marker = File(filesDir, ".ofm-extracted-v1")
        if (marker.exists() && appDir.exists()) {
            return appDir
        }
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
     * 通过 JNI 在 app 进程内启动 node 服务。
     *
     * argv = [node, cli.mjs, --port, 18900, --no-refresh]
     * 环境变量（OFM_HOME、LD_LIBRARY_PATH 等）由 JNI 桥无法设置 —— 嵌入式
     * node 继承 app 进程环境。OFM_HOME 通过 --data-dir 传给 cli.mjs。
     */
    private fun startNode(appDir: File) {
        val serviceEntry = File(appDir, "ofm-root/packages/standalone/cli.mjs")
        val dataDir = File(filesDir, "ofm-data")

        // OUR_FREE_MODEL_FREE_TRANSPORT=node 无法设置环境变量（嵌入式），
        // 但 cli.mjs 支持 --no-refresh 等参数；传输层 fallback 由代码内默认处理。
        val argv = arrayOf(
            "node",
            serviceEntry.absolutePath,
            "--port", servicePort.toString(),
            "--data-dir", dataDir.absolutePath,
            "--no-refresh"
        )
        val rc = NodeRuntime.nativeStartNode(argv)
        if (rc != 0L) {
            throw RuntimeException("nativeStartNode failed rc=$rc")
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
            } catch (e: Exception) {
                // 未就绪，等待
            }
            try { Thread.sleep(300) } catch (e: InterruptedException) { return false }
        }
        return false
    }

    /**
     * 用 managementKey 换管理会话，并把 cookie 注入 WebView，免去手动登录。
     */
    private fun loginManagement() {
        val settingsFile = File(filesDir, "ofm-data/settings.json")
        if (!settingsFile.exists()) return
        val json = JSONObject(settingsFile.readText())
        val key = json.optString("managementKey").ifEmpty {
            json.optString("forwardKey")
        }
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

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setCookie("http://127.0.0.1:$servicePort", setCookies.joinToString("; "))
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }
}
