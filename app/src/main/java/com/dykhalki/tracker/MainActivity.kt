package com.dykhalki.tracker

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ProgressBar
import android.widget.Toast
import androidx.browser.customtabs.CustomTabsIntent
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {

    companion object {
        // Ссылка на вашу таблицу (доступ по ссылке с правом редактирования).
        // Чтобы сменить таблицу, замените ссылку здесь и пересоберите APK.
        const val SHEET_URL = "https://disk.yandex.ru/i/ROb256Sc5OlHdA"

        private val ALLOWED_HOST_SUFFIXES = listOf(
            "yandex.ru", "yandex.com", "yandex.net", "yandex.by",
            "yandex.kz", "yandex.ua", "ya.ru", "yandex.cloud"
        )
    }

    private lateinit var web: WebView
    private lateinit var progress: ProgressBar
    private var fallbackShown = false

    /** Открывает таблицу во вкладке браузера (с вашими cookie и без проверки на «встроенный браузер»). */
    private fun openExternally() {
        // Сначала Яндекс Браузер и приложение Яндекс Диск (если установлены),
        // потом вкладка браузера по умолчанию
        for (pkg in listOf("com.yandex.browser", "ru.yandex.disk")) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SHEET_URL)).setPackage(pkg))
                return
            } catch (_: Exception) {
            }
        }
        try {
            CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(SHEET_URL))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SHEET_URL)))
            } catch (_: ActivityNotFoundException) {
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        web = findViewById(R.id.web)
        progress = findViewById(R.id.progress)

        findViewById<Button>(R.id.btnReload).setOnClickListener { web.reload() }
        findViewById<Button>(R.id.btnDownload).setOnClickListener { downloadXlsx() }
        findViewById<Button>(R.id.btnBrowser).setOnClickListener { openExternally() }

        setupWebView()

        // Уведомления об изменениях в таблице
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        ChangeWorker.schedule(this)

        if (savedInstanceState == null) {
            web.loadUrl(SHEET_URL)
        } else {
            web.restoreState(savedInstanceState)
        }
    }

    private fun setupWebView() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        // Убираем пометку WebView, чтобы страницы Яндекса вели себя как в обычном браузере
        s.userAgentString = s.userAgentString.replace("; wv", "").replace(" Version/4.0", "")

        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val uri = request.url
                val scheme = uri.scheme ?: return true
                if (scheme != "http" && scheme != "https") {
                    // Не даём странице увести пользователя в чужие приложения
                    return true
                }
                val host = uri.host ?: return true
                val inside = ALLOWED_HOST_SUFFIXES.any { host == it || host.endsWith(".$it") }
                if (inside) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (_: ActivityNotFoundException) {
                }
                return true
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (!request.isForMainFrame) return
                val looksLikeCaptcha =
                    request.url.toString().contains("captcha", ignoreCase = true) ||
                            error.description.toString().contains("RESPONSE_CODE_FAILURE")
                if (looksLikeCaptcha && !fallbackShown) {
                    // Яндекс показал проверку, которую встроенное окно не открывает.
                    // Открываем таблицу во вкладке обычного браузера.
                    fallbackShown = true
                    Toast.makeText(
                        this@MainActivity,
                        "Яндекс просит проверку. Открываю таблицу в браузере.",
                        Toast.LENGTH_LONG
                    ).show()
                    openExternally()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Страница не открылась. Нажмите «В браузере».",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                progress.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView, url: String?) {
                progress.visibility = View.GONE
                CookieManager.getInstance().flush()

                // Старый движок WebView (например, на Huawei) может показать белый экран
                // без ошибки. Через 6 секунд проверяем, есть ли на странице текст.
                if (url != null && url.contains("yandex") && !fallbackShown) {
                    view.postDelayed({
                        if (fallbackShown || isFinishing) return@postDelayed
                        view.evaluateJavascript(
                            "(document.body ? document.body.innerText.trim().length : 0)"
                        ) { result ->
                            val textLength = result?.trim('"')?.toIntOrNull() ?: 0
                            if (textLength < 10 && !fallbackShown) {
                                fallbackShown = true
                                Toast.makeText(
                                    this@MainActivity,
                                    "Страница не отрисовалась. Открываю таблицу в браузере.",
                                    Toast.LENGTH_LONG
                                ).show()
                                openExternally()
                            }
                        }
                    }, 6000)
                }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }
    }

    private fun downloadXlsx() {
        Toast.makeText(this, "Готовлю файл…", Toast.LENGTH_SHORT).show()
        thread {
            try {
                val api = "https://cloud-api.yandex.net/v1/disk/public/resources/download" +
                        "?public_key=" + URLEncoder.encode(SHEET_URL, "UTF-8")
                val conn = URL(api).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                val code = conn.responseCode
                if (code != 200) throw RuntimeException("ответ сервера $code")
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val href = JSONObject(body).getString("href")
                runOnUiThread { enqueueDownload(href) }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(
                        this,
                        "Не удалось скачать: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun enqueueDownload(href: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm", Locale.getDefault()).format(Date())
        val name = "dykhalki_$stamp.xlsx"
        val request = DownloadManager.Request(Uri.parse(href))
            .setTitle(name)
            .setMimeType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
        Toast.makeText(this, "Скачивание началось. Файл будет в папке «Загрузки»", Toast.LENGTH_LONG).show()
    }

    override fun onStart() {
        super.onStart()
        // Открыли приложение: считаем текущее состояние таблицы увиденным
        ChangeWorker.markSeen(this, 0)
    }

    override fun onStop() {
        super.onStop()
        // Закрыли: через минуту снова запоминаем состояние, чтобы не уведомлять о своих правках
        ChangeWorker.markSeen(this, 60)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }
}
