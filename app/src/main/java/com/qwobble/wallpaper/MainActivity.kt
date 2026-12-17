package com.qwobble.wallpaper

import android.annotation.SuppressLint
import android.app.Activity
import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.view.WindowInsets
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast

/**
 * 內建 Q彈照片編輯器（assets/editor.html），
 * 編輯完按「設為桌布」就直接套用到動態桌布。
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val prefs by lazy { getSharedPreferences(SceneStore.PREFS, Context.MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        root = FrameLayout(this)
        root.setBackgroundColor(getColor(R.color.page_bg))
        web = WebView(this)
        web.setBackgroundColor(getColor(R.color.page_bg))
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 讓內容避開狀態列、導覽列與瀏海
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                v.setPadding(i.left, i.top, i.right, i.bottom)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        setContentView(root)

        with(web.settings) {
            javaScriptEnabled = true
            allowFileAccess = false
            domStorageEnabled = true
        }
        // 只顯示內建編輯器，不開啟任何外部網頁
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        }
        // 處理「選照片」
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(params.createIntent(), REQ_FILE)
                    true
                } catch (e: ActivityNotFoundException) {
                    fileCallback = null
                    callback.onReceiveValue(null)
                    Toast.makeText(this@MainActivity, R.string.no_picker, Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }
        web.addJavascriptInterface(Bridge(), "QWobbleApp")

        val html = assets.open("editor.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        // https 網址讓頁面成為安全環境，傾斜感應才能使用
        web.loadDataWithBaseURL("https://qwobble.local/", html, "text/html", "UTF-8", null)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            fileCallback = null
        }
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onPause() {
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        web.destroy()
        super.onDestroy()
    }

    /** 依編輯器的外觀設定，調整底色與狀態列圖示顏色。 */
    private fun applyDarkUi(dark: Boolean) {
        val bg = if (dark) 0xFF0D1B2A.toInt() else 0xFFF4F9FD.toInt()
        root.setBackgroundColor(bg)
        web.setBackgroundColor(bg)
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (dark) 0 else mask, mask)
        } else {
            @Suppress("DEPRECATION")
            var flags = window.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            val light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
                (if (Build.VERSION.SDK_INT >= 27) View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR else 0)
            flags = if (dark) flags and light.inv() else flags or light
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = flags
        }
    }

    private fun isWallpaperActive(): Boolean =
        WallpaperManager.getInstance(this).wallpaperInfo?.packageName == packageName

    private fun openWallpaperPicker() {
        val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).putExtra(
            WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
            ComponentName(this, WobbleWallpaperService::class.java),
        )
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
            } catch (e2: ActivityNotFoundException) {
                Toast.makeText(this, R.string.no_live_wallpaper, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** 給編輯器呼叫的介面（在背景執行緒執行）。 */
    inner class Bridge {
        /** 儲存桌布設定與作品；成功回傳空字串，失敗回傳錯誤代碼（invalid / save），由編輯器翻譯成目前的語言。 */
        @JavascriptInterface
        fun saveScene(sceneJson: String, projectJson: String): String = try {
            val scene = SceneStore.parse(sceneJson)
            scene.bitmap.recycle()
            SceneStore.writeAtomic(SceneStore.projectFile(this@MainActivity), projectJson)
            SceneStore.writeAtomic(SceneStore.file(this@MainActivity), sceneJson)
            ""
        } catch (e: IllegalArgumentException) {
            "invalid"
        } catch (e: Exception) {
            "save"
        }

        @JavascriptInterface
        fun loadProject(): String = try {
            val f = SceneStore.projectFile(this@MainActivity)
            if (f.exists()) f.readText() else ""
        } catch (e: Exception) {
            ""
        }

        @JavascriptInterface
        fun isWallpaperActive(): Boolean = this@MainActivity.isWallpaperActive()

        @JavascriptInterface
        fun applyWallpaper() {
            runOnUiThread { openWallpaperPicker() }
        }

        /** 螢幕實際像素大小 "寬,高"，讓裁切比例與桌布一致。 */
        @JavascriptInterface
        fun getScreenSize(): String = if (Build.VERSION.SDK_INT >= 30) {
            val b = windowManager.maximumWindowMetrics.bounds
            "${b.width()},${b.height()}"
        } else {
            val p = Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(p)
            "${p.x},${p.y}"
        }

        /** 編輯器選擇的語言（zh / ja / en），空字串表示依系統語言。 */
        @JavascriptInterface
        fun getLang(): String = prefs.getString(KEY_LANG, "") ?: ""

        @JavascriptInterface
        fun setLang(lang: String) {
            if (lang in listOf("zh", "ja", "en")) prefs.edit().putString(KEY_LANG, lang).apply()
        }

        @JavascriptInterface
        fun setDarkUi(dark: Boolean) {
            runOnUiThread { if (!isDestroyed) applyDarkUi(dark) }
        }

        /** 用系統開啟社群連結（只允許 Discord 網址）。 */
        @JavascriptInterface
        fun openUrl(url: String) {
            val uri = Uri.parse(url)
            val host = uri.host ?: return
            if (uri.scheme != "https") return
            if (host != "discord.gg" && host != "discord.com" && !host.endsWith(".discord.com")) return
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this@MainActivity, R.string.no_browser, Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun getTilt(): Boolean = prefs.getBoolean(SceneStore.KEY_TILT, true)

        @JavascriptInterface
        fun setTilt(on: Boolean) {
            prefs.edit().putBoolean(SceneStore.KEY_TILT, on).apply()
        }
    }

    companion object {
        private const val REQ_FILE = 1
        private const val KEY_LANG = "lang"
    }
}
