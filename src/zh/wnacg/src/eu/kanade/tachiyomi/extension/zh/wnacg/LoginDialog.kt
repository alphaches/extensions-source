package eu.kanade.tachiyomi.extension.zh.wnacg

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import keiyoushi.utils.ui.topActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import org.json.JSONObject

// The account fields are native. Only the puzzle needs an embedded WebView for real pointer input; the user solves it.
internal class LoginDialog(
    private val context: Context,
    private val account: WnacgAccount,
    private val base: HttpUrl,
    private val initialUsername: String,
    private val onLoggedIn: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private var dialog: Dialog? = null
    private lateinit var web: WebView
    private var challenge: SliderChallenge? = null
    private var pendingUsername: String = ""
    private var pendingPassword: String = ""
    private var busy = false
    private var closed = false

    fun show() {
        main.post {
            if (closed || dialog?.isShowing == true) return@post
            runCatching {
                val activity = topActivity()
                dialog = build(activity).also {
                    it.show()
                    val metrics = activity.resources.displayMetrics
                    val width = minOf(metrics.widthPixels - dp(activity, 24), dp(activity, 460)).coerceAtLeast(dp(activity, 280))
                    it.window?.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
                }
            }.onFailure {
                Toast.makeText(context, "无法打开登录窗口：${it.message ?: "请重试"}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(color: Int, radiusDp: Float, context: Context, strokeColor: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * context.resources.displayMetrics.density
        strokeColor?.let { setStroke(dp(context, 1), it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun build(context: Context): Dialog {
        val ink = Color.rgb(23, 32, 48)
        val muted = Color.rgb(82, 96, 117)
        val accent = Color.rgb(37, 99, 235)
        fun text(size: Float, color: Int = ink, bold: Boolean = false) = TextView(context).apply {
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
        }

        fun input(hintText: String, password: Boolean) = EditText(context).apply {
            hint = hintText
            setHintTextColor(Color.rgb(148, 163, 184))
            setTextColor(ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setSingleLine(true)
            setPadding(dp(context, 14), 0, dp(context, 14), 0)
            background = rounded(Color.rgb(247, 249, 252), 10f, context, Color.rgb(214, 222, 232))
            inputType = if (password) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            }
            if (password) transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }

        fun button(label: String, background: GradientDrawable, foreground: Int) = Button(context).apply {
            text = label
            isAllCaps = false
            setTextColor(foreground)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setBackground(background)
            stateListAnimator = null
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 22), dp(context, 20), dp(context, 22), dp(context, 14))
            background = rounded(Color.WHITE, 16f, context)
        }
        val title = text(21f, ink, true).apply { text = "绅士漫画 · 账号登录" }
        val hostText = base.host
        val subtitle = text(12.5f, muted).apply {
            text = "登录到当前镜像：$hostText\n账号和密码仅用于本次登录，不会保存到插件设置。"
            setPadding(0, dp(context, 6), 0, dp(context, 12))
        }
        val usernameField = input("用户名", false).apply {
            if (initialUsername.isNotEmpty()) setText(initialUsername)
            setSelection(text.length)
        }
        val passwordField = input("密码", true)
        val status = text(12.5f, muted).apply {
            text = "输入账号和密码后点击登录，再手动完成滑块拼图。"
            setPadding(dp(context, 2), dp(context, 8), dp(context, 2), dp(context, 8))
            minHeight = dp(context, 40)
        }

        web = WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            setBackgroundColor(Color.rgb(248, 250, 252))
            visibility = View.INVISIBLE
            webViewClient = WebViewClient()
            addJavascriptInterface(Bridge(), "wnacgSliderBridge")
        }

        val cancelButton = button("取消", rounded(Color.rgb(238, 242, 247), 10f, context), muted)
        val loginButton = button("登录", rounded(accent, 10f, context), Color.WHITE)
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 4), 0, 0)
        }
        actions.addView(cancelButton, LinearLayout.LayoutParams(dp(context, 94), dp(context, 46)).apply { marginEnd = dp(context, 10) })
        actions.addView(loginButton, LinearLayout.LayoutParams(0, dp(context, 46), 1f))

        root.addView(title)
        root.addView(subtitle)
        root.addView(usernameField, LinearLayout.LayoutParams(-1, dp(context, 50)).apply { bottomMargin = dp(context, 10) })
        root.addView(passwordField, LinearLayout.LayoutParams(-1, dp(context, 50)))
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        root.addView(web, LinearLayout.LayoutParams(-1, dp(context, 306)))
        root.addView(actions, LinearLayout.LayoutParams(-1, -2))

        fun setBusy(value: Boolean) {
            busy = value
            loginButton.isEnabled = !value
            loginButton.alpha = if (value) 0.55f else 1f
        }
        fun hideKeyboard() {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(passwordField.windowToken, 0)
            usernameField.clearFocus()
            passwordField.clearFocus()
        }
        fun requestLogin() {
            if (busy || closed) return
            val user = usernameField.text.toString().trim()
            val pass = passwordField.text.toString()
            if (user.isEmpty()) {
                usernameField.error = "请输入用户名"
                usernameField.requestFocus()
                return
            }
            if (pass.isEmpty()) {
                passwordField.error = "请输入密码"
                passwordField.requestFocus()
                return
            }
            pendingUsername = user
            pendingPassword = pass
            hideKeyboard()
            loadPuzzle(status) { value -> setBusy(value) }
        }
        loginButton.setOnClickListener { requestLogin() }
        passwordField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                requestLogin()
                true
            } else {
                false
            }
        }
        cancelButton.setOnClickListener { close() }

        val dialog = Dialog(context).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            setContentView(root)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setOnCancelListener { close() }
            setOnDismissListener {
                closed = true
                pendingPassword = ""
                pendingUsername = ""
                scope.cancel()
                runCatching {
                    web.stopLoading()
                    web.removeJavascriptInterface("wnacgSliderBridge")
                    web.destroy()
                }
            }
        }
        web.tag = status
        web.setTag(android.R.id.button1, loginButton)
        return dialog
    }

    private fun loadPuzzle(status: TextView, setBusy: (Boolean) -> Unit) {
        if (busy || closed) return
        setBusy(true)
        status.text = "正在获取滑块验证…"
        web.visibility = View.INVISIBLE
        scope.launch {
            try {
                val fresh = withContext(Dispatchers.IO) { account.fetchChallenge(base) }
                if (closed) return@launch
                challenge = fresh
                web.loadDataWithBaseURL(base.toString(), sliderHtml(fresh), "text/html", "utf-8", null)
                web.visibility = View.VISIBLE
                status.text = "请手动拖动滑块，将拼图块移到缺口处。验证通过后会自动提交登录。"
                setBusy(false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (closed) return@launch
                status.text = "获取滑块失败：${e.message ?: "网络异常"}。请点击登录重试。"
                setBusy(false)
            }
        }
    }

    private fun verifyAndLogin(payload: String, status: TextView, setBusy: (Boolean) -> Unit) {
        if (closed || busy) return
        val active = challenge ?: return
        val data = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val x = data.optDouble("x", -1.0)
        val track = data.optString("track")
        if (x < 0 || track.isEmpty()) return
        setBusy(true)
        status.text = "正在校验滑块…"
        scope.launch {
            try {
                val pass = withContext(Dispatchers.IO) { account.verifySlider(base, active.token, x, track) }
                if (closed) return@launch
                status.text = "滑块验证通过，正在提交账号密码…"
                val name = withContext(Dispatchers.IO) { account.submitLogin(base, pendingUsername, pendingPassword, pass) }
                if (closed) return@launch
                status.text = "正在确认登录状态…"
                val loggedIn = withContext(Dispatchers.IO) { account.isLoggedIn(base) }
                if (closed) return@launch
                if (!loggedIn) {
                    status.text = "登录提交成功，但未检测到登录状态。请重试或检查当前镜像。"
                    setBusy(false)
                    return@launch
                }
                account.markLoggedIn(name)
                pendingPassword = ""
                pendingUsername = ""
                status.text = "登录成功。"
                Toast.makeText(context, "已登录：$name", Toast.LENGTH_SHORT).show()
                onLoggedIn(name)
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (closed) return@launch
                status.text = "登录未成功：${e.message ?: "请重试"}"
                val msg = JSONObject.quote(e.message ?: "请重试")
                web.evaluateJavascript("window.wnacgSliderResult&&window.wnacgSliderResult(false,$msg)", null)
                setBusy(false)
            }
        }
    }

    private fun close() {
        if (closed) return
        closed = true
        pendingPassword = ""
        pendingUsername = ""
        scope.cancel()
        runCatching { dialog?.dismiss() }
    }

    private fun sliderHtml(q: SliderChallenge): String {
        val qJson = JSONObject().put("w", q.w).put("h", q.h).put("y", q.y).put("s", q.s).toString()
        val bgJson = JSONObject.quote(q.bg)
        val pieceJson = JSONObject.quote(q.piece)
        return SLIDER_HTML
            .replace("\$Q", qJson)
            .replace("\$BG", bgJson)
            .replace("\$PIECE", pieceJson)
    }

    private inner class Bridge {
        @JavascriptInterface
        fun verify(payload: String) {
            main.post {
                if (dialog == null) return@post
                val status = web.tag as? TextView ?: return@post
                val loginButton = web.getTag(android.R.id.button1) as? Button ?: return@post
                verifyAndLogin(payload, status) { value ->
                    busy = value
                    loginButton.isEnabled = !value
                    loginButton.alpha = if (value) 0.55f else 1f
                }
            }
        }

        @JavascriptInterface
        fun refresh() {
            main.post {
                if (busy || closed) return@post
                val status = web.tag as? TextView ?: return@post
                val loginButton = web.getTag(android.R.id.button1) as? Button ?: return@post
                loadPuzzle(status) { value ->
                    busy = value
                    loginButton.isEnabled = !value
                    loginButton.alpha = if (value) 0.55f else 1f
                }
            }
        }
    }
}

private val SLIDER_HTML = """
<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<style>
html,body{margin:0;padding:0;background:#f8fafc;color:#1e293b;font-family:sans-serif;overflow:hidden}
.wrap{width:100%;box-sizing:border-box;padding:8px 0 0;display:flex;flex-direction:column;align-items:center}
.stage{position:relative;overflow:hidden;border-radius:8px;background:#dce3ed;line-height:0;touch-action:none}
.stage img{display:block;pointer-events:none;-webkit-user-drag:none;user-select:none}
.stage .piece{position:absolute;left:0;top:0}
.bar{position:relative;height:44px;border-radius:23px;background:#e2e8f0;border:1px solid #cbd5e1;overflow:hidden;touch-action:none;box-sizing:border-box}
.fill{position:absolute;left:0;top:0;bottom:0;background:#bfdbfe}
.hint{position:absolute;inset:0;display:flex;align-items:center;justify-content:center;color:#64748b;font-size:13px;pointer-events:none}
.knob{position:absolute;left:0;top:0;width:52px;height:42px;display:flex;align-items:center;justify-content:center;border-radius:22px;background:#2563eb;color:#fff;font-size:20px;cursor:grab;touch-action:none;box-shadow:0 1px 4px #64748b;user-select:none}
.knob.ok{background:#16a34a}.knob.bad{background:#dc2626}
.msg{min-height:20px;margin:7px 12px 0;text-align:center;font-size:13px;line-height:1.45;color:#b91c1c}
.msg.info{color:#475569}
.retry{display:none;margin-top:4px;padding:5px 16px;border-radius:8px;border:0;background:#e8f0ff;color:#2563eb;font-size:13px}
.retry.show{display:block}
</style></head>
<body><div class="wrap">
<div class="stage" id="stage"><img id="bg" alt="拼图背景"><img id="piece" class="piece" alt="拼图块"></div>
<div class="bar" id="bar"><div class="fill" id="fill"></div><div class="hint" id="hint">按住滑块拖动</div><div class="knob" id="knob" role="slider" aria-label="拖动完成拼图">➜</div></div>
<p class="msg info" id="msg">拖动到缺口后松手</p>
<button class="retry" id="retry" type="button">换一张 / 重试</button>
</div>
<script>
(function(){
  var q=$Q;
  var bg=document.getElementById('bg'),pc=document.getElementById('piece'),stage=document.getElementById('stage'),bar=document.getElementById('bar'),knob=document.getElementById('knob'),fill=document.getElementById('fill'),hint=document.getElementById('hint'),msg=document.getElementById('msg'),retry=document.getElementById('retry');
  var W=Math.min(320,Math.max(220,(window.innerWidth||360)-20));
  var k=W/q.w;
  var pieceW=Math.round(q.s*k);
  var maxMove=W-pieceW;
  bg.src=$BG; pc.src=$PIECE;
  bg.style.width=W+'px'; stage.style.width=W+'px'; stage.style.height=Math.round(q.h*k)+'px';
  pc.style.width=pieceW+'px'; pc.style.top=Math.round(q.y*k)+'px';
  bar.style.width=W+'px'; msg.style.width=W+'px';
  var px=0,dragging=false,busy=false,startX=0,t0=0,track=[];
  function setPos(v){px=v;knob.style.left=v+'px';fill.style.width=(v+26)+'px';pc.style.left=v+'px';knob.setAttribute('aria-valuenow',Math.round(v/maxMove*100));}
  function note(s,error){msg.textContent=s;msg.className='msg'+(error?'':' info');}
  function reset(){dragging=false;busy=false;knob.className='knob';knob.textContent='➜';knob.style.cursor='grab';hint.style.display='block';hint.textContent='按住滑块拖动';setPos(0);}
  function down(e){if(dragging||busy)return;dragging=true;startX=e.clientX;t0=performance.now();track=[[0,0,Math.round(e.clientY)]];knob.style.cursor='grabbing';hint.style.display='none';note('拖到缺口位置后松手',false);if(e.pointerId!==undefined&&knob.setPointerCapture)try{knob.setPointerCapture(e.pointerId);}catch(_){}e.preventDefault();}
  function move(e){if(!dragging)return;var dx=Math.max(0,Math.min(maxMove,e.clientX-startX));setPos(dx);var tr=track[track.length-1];if(tr[1]!==dx||track.length<3)track.push([Math.round(performance.now()-t0),Math.round(dx/k*10)/10,Math.round(e.clientY)]);if(track.length>400)track.splice(1,1);e.preventDefault();}
  function up(e){if(!dragging)return;dragging=false;knob.style.cursor='grab';if(track.length<3){reset();note('请按住滑块拖到缺口再松手。',false);return;}if(px<=1||px>=maxMove-1){reset();note('请将拼图块拖到缺口处。',true);return;}busy=true;hint.style.display='block';hint.textContent='正在验证…';note('',false);window.wnacgSliderBridge.verify(JSON.stringify({x:Math.round(px/k*10)/10,track:JSON.stringify(track)}));}
  knob.addEventListener('pointerdown',down);knob.addEventListener('pointermove',move);knob.addEventListener('pointerup',up);knob.addEventListener('pointercancel',up);
  retry.addEventListener('click',function(){if(!busy)window.wnacgSliderBridge.refresh();});
  window.wnacgSliderResult=function(ok,text){
    if(ok){busy=false;knob.className='knob ok';knob.textContent='✓';hint.style.display='none';note(text||'验证通过',false);retry.className='retry';}
    else{reset();note(text||'验证未通过，请重试。',true);retry.className='retry show';}
  };
})();
</script></body></html>
""".trimIndent()
