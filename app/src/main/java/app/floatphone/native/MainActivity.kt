package app.floatphone.native

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.ValueCallback
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.floatphone.native.bridge.WebAppBridge
import app.floatphone.native.data.AppDatabase
import app.floatphone.native.databinding.ActivityMainBinding
import app.floatphone.native.realtime.RealtimeBus
import app.floatphone.native.service.FloatService
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 原生壳入口：一个 WebView + JS 桥 + 前台服务启动逻辑。
 * 注意：为了让 WebView 在旋转/切后台时不被销毁，AndroidManifest 里配置了 configChanges。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var database: AppDatabase
    private lateinit var bridge: WebAppBridge

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                toast(getString(R.string.notification_permission_denied))
            }
            startMessagingService()
        }

    /** 网页 <input type="file"> 的回调，同一时间只允许一个待处理选择。 */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileChooserCallback ?: return@registerForActivityResult
            fileChooserCallback = null

            if (result.resultCode != Activity.RESULT_OK) {
                callback.onReceiveValue(null)
                return@registerForActivityResult
            }

            val data = result.data
            val uris: Array<Uri>? = when {
                data?.clipData != null -> {
                    val clip = data.clipData!!
                    (0 until clip.itemCount)
                        .mapNotNull { index -> clip.getItemAt(index).uri }
                        .toTypedArray()
                }

                data?.data != null -> arrayOf(data.data!!)
                else -> null
            }
            callback.onReceiveValue(uris?.takeIf { it.isNotEmpty() })
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        database = AppDatabase.get(this)
        bridge = WebAppBridge(
            context = applicationContext,
            messageDao = database.messageDao(),
            settingDao = database.settingDao(),
            allowedHost = START_HOST,
            pageUrlProvider = { binding.webView.url },
            emitToWeb = ::dispatchToWeb,
            requestNotificationPermission = {
                runOnUiThread { ensureNotificationPermission() }
            },
            startRealtime = { FloatService.start(this) },
            stopRealtime = { FloatService.stop(this) },
            reloadRealtime = { FloatService.reload(this) }
        )

        setupBackNavigation()
        setupWebView()
        ensureNotificationPermission()
        observeRealtimeMessages()
    }

    override fun onDestroy() {
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        binding.webView.removeJavascriptInterface(WebAppBridge.JS_NAME)
        binding.webView.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------ WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(binding.webView, true)
        }

        binding.webView.apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                javaScriptCanOpenWindowsAutomatically = true
                setSupportMultipleWindows(false)
                loadsImagesAutomatically = true
                mediaPlaybackRequiresUserGesture = false
                // 网页可能混用 http 资源（图片/接口），这里放开混合内容
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = false
                userAgentString = "$userAgentString FloatPhoneNative/${BuildConfig.VERSION_NAME}"
            }
            overScrollMode = View.OVER_SCROLL_NEVER
            webViewClient = ShellWebViewClient()
            webChromeClient = ShellWebChromeClient()
            // 必须在 loadUrl 之前注入
            addJavascriptInterface(bridge, WebAppBridge.JS_NAME)
            loadUrl(START_URL)
        }
    }

    private inner class ShellWebViewClient : WebViewClient() {

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            val url = request.url
            val scheme = url.scheme?.lowercase() ?: return false
            val host = url.host

            if ((scheme == "http" || scheme == "https") && host != null) {
                if (isShellHost(host)) return false
                openExternal(url)
                return true
            }
            if (scheme == "tel" || scheme == "mailto" || scheme == "sms") {
                openExternal(url)
                return true
            }
            // 其余 scheme（intent://、market:// 等）直接拦截，避免跳出壳
            return true
        }

        override fun onPageFinished(view: WebView, url: String?) {
            binding.progressBar.visibility = View.GONE
            super.onPageFinished(view, url)
        }
    }

    private inner class ShellWebChromeClient : WebChromeClient() {

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            binding.progressBar.progress = newProgress
            binding.progressBar.visibility =
                if (newProgress in 1..99) View.VISIBLE else View.GONE
        }

        override fun onShowFileChooser(
            webView: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams
        ): Boolean {
            // 取消上一次未完成的回调，避免 WebView 的文件选择状态卡死
            fileChooserCallback?.onReceiveValue(null)
            fileChooserCallback = filePathCallback

            return try {
                fileChooserLauncher.launch(buildFileChooserIntent(fileChooserParams))
                true
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "no activity to handle file chooser", e)
                fileChooserCallback = null
                filePathCallback.onReceiveValue(null)
                false
            }
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
            Log.d(
                TAG,
                "[web] ${consoleMessage.message()} " +
                    "(${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})"
            )
            return true
        }
    }

    private fun isShellHost(host: String): Boolean =
        host == START_HOST || host.endsWith(".$START_HOST")

    /** 把网页的 accept / multiple 配置翻译成系统文件选择器 Intent。 */
    private fun buildFileChooserIntent(params: WebChromeClient.FileChooserParams): Intent {
        val mimeTypes = params.acceptTypes.orEmpty()
            .mapNotNull { type -> type.trim().takeIf { it.isNotEmpty() && it.contains('/') } }
            .distinct()

        val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (mimeTypes.size == 1) mimeTypes.first() else "*/*"
            if (mimeTypes.size > 1) {
                putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
            }
            putExtra(
                Intent.EXTRA_ALLOW_MULTIPLE,
                params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
            )
        }
        return Intent.createChooser(contentIntent, getString(R.string.file_chooser_title))
    }

    private fun openExternal(url: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no activity for $url", e)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.webView.canGoBack()) {
                    binding.webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    // ------------------------------------------------------------ 消息回传网页

    /**
     * Service 收到 Realtime 消息后，通过 RealtimeBus 转给当前页面：
     *  - 若网页定义了 window.onFloatNativeMessage(jsonString) 会被调用
     *  - 同时派发 DOM 事件 floatnative:message（detail 为已解析对象）
     */
    private fun dispatchToWeb(messageJson: String) {
        val quoted = JSONObject.quote(messageJson)
        val js = """
            (function () {
              try {
                if (typeof window.onFloatNativeMessage === 'function') {
                  window.onFloatNativeMessage($quoted);
                }
                window.dispatchEvent(new CustomEvent('floatnative:message', {
                  detail: JSON.parse($quoted)
                }));
              } catch (e) {
                console.error('floatnative dispatch failed', e);
              }
            })();
        """.trimIndent()
        binding.webView.post { binding.webView.evaluateJavascript(js, null) }
    }

    private fun observeRealtimeMessages() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RealtimeBus.messages.collect { event ->
                    dispatchToWeb(event.toJson().toString())
                }
            }
        }
    }

    // ------------------------------------------------------------ 权限 / 后台保活引导

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            startMessagingService()
        }
    }

    private fun startMessagingService() {
        FloatService.start(this)
        maybePromptBatteryOptimization()
    }

    private fun maybePromptBatteryOptimization() {
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) return

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_PROMPTED, false)) return
        prefs.edit().putBoolean(KEY_BATTERY_PROMPTED, true).apply()

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.battery_dialog_title)
            .setMessage(R.string.battery_dialog_message)
            .setPositiveButton(R.string.battery_dialog_confirm) { _, _ ->
                requestIgnoreBatteryOptimizations()
            }
            .setNeutralButton(R.string.battery_dialog_app_settings) { _, _ ->
                openAppSettings()
            }
            .setNegativeButton(R.string.battery_dialog_later, null)
            .show()
    }

    private fun requestIgnoreBatteryOptimizations() {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        val launched = runCatching { startActivity(intent) }.isSuccess
        if (!launched) openAppSettings()
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
        runCatching { startActivity(intent) }
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val TAG = "MainActivity"
        private val START_URL = BuildConfig.START_URL
        private const val START_HOST = "precious-mousse-bb4cda.netlify.app"
        private const val PREFS = "floatphone_prefs"
        private const val KEY_BATTERY_PROMPTED = "battery_prompted"
    }
}
