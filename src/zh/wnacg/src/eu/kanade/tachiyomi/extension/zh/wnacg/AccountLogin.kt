package eu.kanade.tachiyomi.extension.zh.wnacg

import android.content.SharedPreferences
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import okhttp3.CacheControl
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

internal class LoginFailedException(message: String) : Exception(message)

// Authentication uses the site's own session cookies. Mihon's AndroidCookieJar shares them with WebView, so the
// native login below and normal source requests use the same session. Passwords are never persisted.
internal class WnacgAccount(
    private val client: OkHttpClient,
    private val headers: () -> Headers,
    private val preferences: SharedPreferences,
) {
    suspend fun fetchChallenge(base: HttpUrl): SliderChallenge {
        val origin = base.toString().removeSuffix("/")
        val loginPage = client.get("$origin/users-login.html", headers(), Fetch.DOCUMENT, CacheControl.FORCE_NETWORK)
        loginPage.close()
        val challenge = client.get(
            "$origin/index.php?ctl=slider&act=create&_t=${System.currentTimeMillis()}",
            headers(),
            Fetch.XHR.from("$origin/users-login.html"),
            CacheControl.FORCE_NETWORK,
        ).parseAs<SliderChallenge>()
        if (challenge.error.isNotEmpty()) throw LoginFailedException(challenge.error)
        if (challenge.token.isEmpty() || challenge.bg.isEmpty() || challenge.piece.isEmpty() || challenge.w <= 0 || challenge.h <= 0 || challenge.s <= 0 || challenge.s > challenge.w || challenge.y < 0 || challenge.y + challenge.s > challenge.h) {
            throw LoginFailedException("滑块题目无效，请重试。")
        }
        return challenge
    }

    suspend fun verifySlider(base: HttpUrl, token: String, x: Double, track: String): String {
        val origin = base.toString().removeSuffix("/")
        val verdict = client.post(
            "$origin/index.php?ctl=slider&act=verify",
            headers(),
            Fetch.XHR.from("$origin/users-login.html"),
            FormBody.Builder().add("token", token).add("x", x.toString()).add("track", track).build(),
        ).parseAs<SliderVerdict>()
        if (verdict.pass.isNotEmpty()) return verdict.pass
        throw LoginFailedException(verdict.error.ifEmpty { "拼图未通过，请重试。" })
    }

    suspend fun submitLogin(base: HttpUrl, username: String, password: String, sliderPass: String): String {
        val origin = base.toString().removeSuffix("/")
        val reply = client.post(
            "$origin/users-check_login.html",
            headers(),
            Fetch.XHR.from("$origin/users-login.html"),
            FormBody.Builder()
                .add("normal", "1")
                .add("login_name", username)
                .add("login_pass", password)
                .add("slider_pass", sliderPass)
                .add("submit", "登錄")
                .build(),
        ).parseAs<LoginReply>()
        if (!reply.ret) throw LoginFailedException(reply.html.asJsoup(origin).text().trim().ifEmpty { "登录失败，请检查账号和密码。" })
        preferences.edit()
            .putString(ACCOUNT_NAME_PREF, username)
            .putString(ACCOUNT_STATE_PREF, ACCOUNT_LOGGED_IN)
            .apply()
        return username
    }

    suspend fun isLoggedIn(base: HttpUrl): Boolean = runCatching {
        val origin = base.toString().removeSuffix("/")
        val document = client.get("$origin/", headers(), Fetch.DOCUMENT, CacheControl.FORCE_NETWORK).asJsoup()
        val menu = document.selectFirst("#settings_person") ?: return@runCatching false
        menu.selectFirst("a[href*=logout]") != null || menu.selectFirst("a[href*=users-login]") == null
    }.getOrDefault(false)

    fun markLoggedIn(name: String) {
        preferences.edit()
            .putString(ACCOUNT_NAME_PREF, name)
            .putString(ACCOUNT_STATE_PREF, ACCOUNT_LOGGED_IN)
            .apply()
    }
}

internal const val ACCOUNT_NAME_PREF = "wnacgAccountName"
internal const val ACCOUNT_STATE_PREF = "wnacgAccountState"
internal const val ACCOUNT_LOGGED_IN = "logged_in"
internal const val ACCOUNT_LOGGED_OUT = "logged_out"
