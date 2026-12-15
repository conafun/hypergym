package com.hypergym

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.hypergym.data.MiFitness

/**
 * 小米账号登录页（官方登录页 + WebView）：登录成功后只抓 account.xiaomi.com 域的
 * userId / passToken 两个 Cookie，不接触也从不保存密码。
 *
 * 登录完成后自动检测 Cookie 并关闭；若未自动检测到，可点右上角「完成」再试一次。
 */
class XiaomiLoginActivity : Activity() {

    private lateinit var web: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var finished = false

    private val poll = object : Runnable {
        override fun run() {
            if (finished) return
            if (tryCapture()) return
            handler.postDelayed(this, 700)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFFFFFFFF.toInt())
            setPadding(24, 24, 24, 24)
        }
        val title = TextView(this).apply {
            text = "登录小米账号（仅读取健康数据）"
            textSize = 14f
            setTextColor(0xFF222222.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val doneBtn = Button(this).apply {
            text = "完成"
            setOnClickListener {
                if (!tryCapture()) {
                    Toast.makeText(this@XiaomiLoginActivity, "还没检测到登录凭据，请先在页面完成登录", Toast.LENGTH_SHORT).show()
                }
            }
        }
        bar.addView(title)
        bar.addView(doneBtn)
        root.addView(bar)

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.cacheMode = WebSettings.LOAD_DEFAULT
        web.settings.userAgentString = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                handler.removeCallbacks(poll)
                handler.postDelayed(poll, 600)
            }
        }
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        // 小米官方登录页（sid=miothealth，与云端取数用的一致）
        web.loadUrl("https://account.xiaomi.com/pass/serviceLogin?sid=miothealth")
        handler.postDelayed(poll, 2500)
    }

    /** 尝试从 account.xiaomi.com 的 Cookie 里取 userId + passToken */
    private fun tryCapture(): Boolean {
        val cm = CookieManager.getInstance()
        val raw = cm.getCookie("https://account.xiaomi.com/") ?: return false
        val map = HashMap<String, String>()
        for (part in raw.split(";")) {
            val i = part.indexOf('=')
            if (i > 0) map[part.substring(0, i).trim()] = part.substring(i + 1).trim()
        }
        val userId = map["userId"]
        val passToken = map["passToken"]
        if (userId.isNullOrBlank() || passToken.isNullOrBlank()) return false
        cm.flush()
        MiFitness.saveCreds(this, MiFitness.Creds(userId, passToken))
        finished = true
        handler.removeCallbacksAndMessages(null)
        runOnUiThread {
            Toast.makeText(this, "已获取小米登录凭据", Toast.LENGTH_SHORT).show()
            setResult(RESULT_OK)
            finish()
        }
        return true
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        web.destroy()
        super.onDestroy()
    }
}
