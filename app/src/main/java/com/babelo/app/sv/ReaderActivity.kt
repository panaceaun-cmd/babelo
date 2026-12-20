package com.babelo.app.sv

import com.babelo.app.R

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.WebViewAssetLoader
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONObject

/** Чтение документов: страница из assets/www в WebView (PDF, DOCX, XLSX, PPTX, EPUB, FB2...). */
class ReaderActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) { super.attachBaseContext(wrapUi(newBase)) }

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private lateinit var web: WebView

    private val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val uris = if (r.resultCode == Activity.RESULT_OK)
            WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data) else null
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    private val translators = HashMap<String, Translator>()

    /** Мост для страницы чтения: язык перевода из настроек, определение языка, перевод (ML Kit). */
    inner class Bridge {
        @JavascriptInterface
        fun target(): String = getSharedPreferences("cfg", MODE_PRIVATE).getString("tts", "ru") ?: "ru"

        @JavascriptInterface
        fun voiceName(): String = getSharedPreferences("cfg", MODE_PRIVATE).getString("voice", "") ?: ""

        @JavascriptInterface
        fun detect(id: Int, text: String) {
            LanguageIdentification.getClient().identifyLanguage(text.take(1500))
                .addOnSuccessListener { code -> reply(id, if (code == "und") "" else code) }
                .addOnFailureListener { reply(id, "") }
        }

        @JavascriptInterface
        fun translate(id: Int, text: String, src: String, dst: String) {
            if (src == dst) { reply(id, text); return }
            val s = TranslateLanguage.fromLanguageTag(src); val d = TranslateLanguage.fromLanguageTag(dst)
            if (s == null || d == null) { reply(id, ""); return }
            val t = synchronized(translators) {
                translators.getOrPut("$s>$d") {
                    Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(s).setTargetLanguage(d).build())
                }
            }
            t.downloadModelIfNeeded()
                .addOnSuccessListener {
                    t.translate(text).addOnSuccessListener { reply(id, it) }.addOnFailureListener { reply(id, "") }
                }
                .addOnFailureListener { reply(id, "") }
        }

        private fun reply(id: Int, value: String) {
            val js = "window.onTr($id," + JSONObject.quote(value) + ")"
            runOnUiThread { web.evaluateJavascript(js, null) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.addJavascriptInterface(Bridge(), "NativeTr")
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.settings.cacheMode = WebSettings.LOAD_DEFAULT
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(w: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = cb
                val i = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                picker.launch(Intent.createChooser(i, "…"))
                return true
            }
        }
        setContentView(web)
        web.loadUrl("https://appassets.androidplatform.net/assets/www/index.html?l=" + uiCode(this))
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        synchronized(translators) { translators.values.forEach { try { it.close() } catch (_: Exception) {} } }
        super.onDestroy()
    }
}
