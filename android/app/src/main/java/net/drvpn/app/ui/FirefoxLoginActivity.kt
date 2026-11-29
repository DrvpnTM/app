package net.drvpn.app.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.drvpn.app.AppConfig
import net.drvpn.app.R
import net.drvpn.app.handler.FirefoxVpnManager
import net.drvpn.app.util.LogUtil
import org.json.JSONObject

/**
 * Signs the person in to Firefox VPN on Mozilla's own page, inside a WebView. The app never sees the
 * password: the page reports the signed-in session over its WebChannel (as Firefox desktop's sync
 * sign-in does), the session is confirmed and exchanged for OAuth tokens, and the server list is
 * pulled. Sets RESULT_OK once the account is ready.
 *
 * The WebChannel bridge follows the GPL-3.0 Arman VPN client (github.com/armanlife/arman-vpn-client).
 */
class FirefoxLoginActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var progress: ProgressBar

    @Volatile private var handled = false
    @Volatile private var lastToken: String = ""

    /** Injected once per page: forwards the page's WebChannel events to the app and defines the reply hook. */
    private val hookJs = """
        (function(){
          if(window.__drHooked)return;window.__drHooked=true;
          var send=function(o){try{window.DrFxaChannel.onWebChannel(JSON.stringify(o));}catch(e){}};
          var onChannel=function(e){var d=e.detail;
            if(typeof d==='string'){try{d=JSON.parse(d);}catch(e){return;}}
            if(d&&d.message)send({kind:'webchannel',detail:d});};
          window.addEventListener('WebChannelMessageToChrome',onChannel);
          document.addEventListener('WebChannelMessageToChrome',onChannel);
          window.__drReply=function(id,messageId,command,data){
            var detail={id:id,message:{messageId:messageId,command:command,data:data}};
            window.dispatchEvent(new CustomEvent('WebChannelMessageToContent',{detail:detail}));
            document.dispatchEvent(new CustomEvent('WebChannelMessageToContent',{detail:detail}));};
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this)
        webView = WebView(this)
        progress = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER
            )
        }
        root.addView(webView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(progress)
        setContentView(root)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = FirefoxVpnManager.USER_AGENT
        }
        webView.setBackgroundColor(Color.TRANSPARENT)
        webView.addJavascriptInterface(Bridge(), "DrFxaChannel")
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                view.evaluateJavascript(hookJs, null)
            }
        }
        webView.loadUrl(FirefoxVpnManager.LOGIN_URL)
    }

    private inner class Bridge {
        @JavascriptInterface
        fun onWebChannel(json: String) {
            try {
                val msg = JSONObject(json)
                if (msg.optString("kind") != "webchannel") return
                val detail = msg.optJSONObject("detail") ?: return
                val id = detail.optString("id")
                val message = detail.optJSONObject("message") ?: return
                val command = message.optString("command")
                val messageId = message.opt("messageId")
                when (command) {
                    "fxaccounts:fxa_status" -> reply(id, messageId, command,
                        JSONObject().put("capabilities", JSONObject()).put("signedInUser", JSONObject.NULL))
                    "fxaccounts:can_link_account" -> reply(id, messageId, command, JSONObject().put("ok", true))
                    "fxaccounts:login", "fxaccounts:oauth_login" -> onLogin(message.optJSONObject("data"))
                }
            } catch (t: Throwable) {
                LogUtil.w(AppConfig.TAG, "FirefoxLogin: channel error: ${t.message}")
            }
        }
    }

    private fun reply(id: String, messageId: Any?, command: String, data: JSONObject) {
        val js = "window.__drReply(${JSONObject.quote(id)}, ${jsonArg(messageId)}, " +
            "${JSONObject.quote(command)}, ${data})"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun jsonArg(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(value)
        else -> value.toString()
    }

    private fun onLogin(data: JSONObject?) {
        data ?: return
        val token = data.optString("sessionToken").ifEmpty { data.optString("token") }
        if (!token.matches(Regex("^[0-9a-f]{64}$")) || token == lastToken || handled) return
        lastToken = token
        val email = data.optString("email")
        runOnUiThread { progress.visibility = android.view.View.VISIBLE }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // The page sends the session before the confirmation code is entered; wait for it.
                val deadline = System.currentTimeMillis() + 15 * 60 * 1000L
                while (System.currentTimeMillis() < deadline) {
                    if (runCatching { FirefoxVpnManager.isSessionVerified(token) }.getOrDefault(false)) break
                    delay(1500)
                }
                if (!FirefoxVpnManager.isSessionVerified(token)) throw IllegalStateException("not verified")
                FirefoxVpnManager.completeSignIn(email, token)
                FirefoxVpnManager.syncServers()
                // Warm the pass so the first connect doesn't have to mint one.
                runCatching { FirefoxVpnManager.ensurePass() }
                handled = true
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@FirefoxLoginActivity, R.string.firefox_login_success, Toast.LENGTH_SHORT).show()
                    setResult(RESULT_OK)
                    finish()
                }
            } catch (t: Throwable) {
                LogUtil.e(AppConfig.TAG, "FirefoxLogin: sign-in failed", t)
                lastToken = ""
                withContext(Dispatchers.Main) {
                    progress.visibility = android.view.View.GONE
                    Toast.makeText(this@FirefoxLoginActivity, R.string.firefox_login_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onDestroy() {
        runCatching { webView.destroy() }
        super.onDestroy()
    }
}
