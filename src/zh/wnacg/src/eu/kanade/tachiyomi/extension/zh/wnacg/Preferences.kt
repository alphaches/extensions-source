package eu.kanade.tachiyomi.extension.zh.wnacg

import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.text.InputType
import android.webkit.CookieManager
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.source.MirrorPreferences
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

fun getPreferencesInternal(
    context: Context,
    preferences: SharedPreferences,
) = arrayOf(
    EditTextPreference(context).apply {
        key = TITLE_BLACKLIST_PREF
        title = "标题屏蔽关键词"
        summary = titleBlacklistSummary(preferences.getString(TITLE_BLACKLIST_PREF, ""))
        setOnPreferenceChangeListener { _, newValue ->
            summary = titleBlacklistSummary(newValue as String)
            true
        }
        dialogTitle = "标题屏蔽关键词"
        setDefaultValue("")
    },

    EditTextPreference(context).apply {
        key = BLACKLIST_MAX_SCAN_PAGES_PREF
        title = "黑名单过滤最大扫描页数"
        summary = maxScanPagesSummary(preferences.blacklistMaxScanPages)
        setOnBindEditTextListener { editText ->
            editText.inputType = InputType.TYPE_CLASS_NUMBER
        }
        setOnPreferenceChangeListener { _, newValue ->
            val value = (newValue as String).toIntOrNull()
            if (value == null || value < 1) {
                Toast.makeText(context, "请输入不小于 1 的正整数。", Toast.LENGTH_SHORT).show()
                false
            } else {
                summary = maxScanPagesSummary(value)
                true
            }
        }
        dialogTitle = "黑名单过滤最大扫描页数"
        setDefaultValue(DEFAULT_MAX_SCAN_PAGES.toString())
    },

    SwitchPreferenceCompat(context).apply {
        key = FILTER_SEARCH_RESULTS_PREF
        title = "在搜索结果中使用标题屏蔽"
        summary = "开启后，关键词、分类和标签搜索结果也会应用标题屏蔽关键词。"
        setDefaultValue(true)
    },
)

internal class WnacgSettingsController(
    private val source: HttpSource,
    private val preferences: SharedPreferences,
    private val mirrorPreferences: MirrorPreferences,
    private val account: WnacgAccount,
    private val screen: PreferenceScreen,
) {
    private val context = screen.context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mirrorRows = LinkedHashMap<String, Preference>()
    private lateinit var measurePreference: Preference
    private lateinit var applyPreference: Preference
    private lateinit var manualPreference: Preference
    private lateinit var accountStatus: Preference
    private lateinit var loginAction: Preference
    private lateinit var logoutAction: Preference
    private var bestMirror: MirrorProbeResult? = null
    private var results: List<MirrorProbeResult> = emptyList()
    private var measuring = false
    private var loggedIn = false

    fun bind() {
        screen.addPreference(sectionHeader("镜像测速与选择"))
        measurePreference = Preference(context).apply {
            key = "wnacg_mirror_speed_test"
            title = "测试全部镜像延迟"
            setOnPreferenceClickListener {
                if (!measuring) measureMirrors()
                true
            }
        }
        screen.addPreference(measurePreference)
        applyPreference = Preference(context).apply {
            key = "wnacg_mirror_apply_fastest"
            title = "应用最快的可用镜像"
            setOnPreferenceClickListener {
                applyFastest()
                true
            }
        }
        screen.addPreference(applyPreference)
        manualPreference = Preference(context).apply {
            key = "wnacg_mirror_manual_select"
            title = "手动选择镜像"
            setOnPreferenceClickListener {
                manualSelect()
                true
            }
        }
        screen.addPreference(manualPreference)

        results = mirrorPreferences.mirrors.map { it.second }.distinct().map { MirrorProbeResult(it, MirrorStatus.PENDING) }
        results.forEach { result ->
            val row = Preference(context).apply {
                key = "wnacg_mirror_row_${result.url}"
                title = mirrorLabel(result.url)
                setOnPreferenceClickListener {
                    if (selectMirror(result.url)) {
                        Toast.makeText(context, "已切换到 ${mirrorLabel(result.url)}", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            }
            mirrorRows[result.url] = row
            screen.addPreference(row)
        }
        updateMirrorSummary()

        screen.addPreference(sectionHeader("账号登录"))
        accountStatus = Preference(context).apply {
            key = "wnacg_account_status"
            title = "登录状态"
            summary = "正在检查当前镜像的登录状态…"
        }
        screen.addPreference(accountStatus)
        loginAction = Preference(context).apply {
            key = "wnacg_account_login"
            title = "账号密码登录"
            summary = "在插件内输入账号密码，再手动完成滑块验证。"
            setOnPreferenceClickListener {
                openLogin()
                true
            }
        }
        screen.addPreference(loginAction)
        logoutAction = Preference(context).apply {
            key = "wnacg_account_logout"
            title = "退出当前镜像的账号"
            summary = "清除本插件在当前镜像的登录会话；不会影响浏览器里的其他登录。"
            setOnPreferenceClickListener {
                logout()
                true
            }
        }
        screen.addPreference(logoutAction)
        screen.addPreference(
            Preference(context).apply {
                key = "wnacg_account_note"
                title = "关于登录与会话"
                summary = "密码只用于本次登录，不会保存。会话按镜像保存，切换镜像后可能需要重新登录。"
            },
        )
        refreshAccountStatus()
    }

    fun destroy() {
        scope.cancel()
    }

    private fun sectionHeader(title: String) = Preference(context).apply {
        key = "wnacg_header_$title"
        this.title = title
        summary = ""
    }

    private fun updateMirrorSummary() {
        measurePreference.isEnabled = !measuring
        measurePreference.summary = if (measuring) {
            "正在测速，请稍候… 可以离开设置页，结果不会阻塞其他操作。"
        } else {
            "并发检测每个镜像的真实首页，各取 3 次响应的中位数；数字越小越快。不会自动切换，需手动确认。"
        }
        val best = bestMirror
        applyPreference.isEnabled = !measuring && best != null
        applyPreference.summary = when {
            measuring -> "正在等待测速结果…"
            best == null && results.any { it.status != MirrorStatus.PENDING } -> "没有可用的镜像可应用。"
            best == null -> "先测速，再显示可应用的镜像。"
            best.url == mirrorPreferences.baseUrl -> "最快镜像 ${mirrorLabel(best.url)}（${best.ms} ms）已是当前镜像。"
            else -> "将当前镜像切换为 ${mirrorLabel(best.url)}（${best.ms} ms）。"
        }
        manualPreference.summary = "当前：${mirrorLabel(mirrorPreferences.baseUrl)}\n想指定某个镜像时使用；选择后立即切换。"
        mirrorRows.forEach { (url, row) -> row.summary = statusLine(url) }
    }

    private fun statusLine(url: String): String {
        val result = results.firstOrNull { it.url == url } ?: return "待测速"
        val tags = buildList {
            if (!measuring && bestMirror?.url == url) add("最快")
            if (url == mirrorPreferences.baseUrl) add("当前")
        }
        return formatLatency(result) + if (tags.isEmpty()) "" else " · " + tags.joinToString(" · ")
    }

    private fun measureMirrors() {
        measuring = true
        bestMirror = null
        results = results.map { MirrorProbeResult(it.url, MirrorStatus.TESTING) }
        updateMirrorSummary()
        scope.launch {
            val measured = try {
                withContext(Dispatchers.IO) { MirrorProbe(source.client, { source.headers }).run(results.map { it.url }) }
            } catch (e: Exception) {
                measuring = false
                results = results.map { MirrorProbeResult(it.url, MirrorStatus.FAILED, detail = e.message ?: "测速失败") }
                updateMirrorSummary()
                Toast.makeText(context, "测速失败：${e.message ?: "请重试"}", Toast.LENGTH_LONG).show()
                return@launch
            }
            results = measured
            measuring = false
            bestMirror = chooseFastest(measured)
            updateMirrorSummary()
            val fastest = bestMirror
            val available = measured.count { it.status == MirrorStatus.OK || it.status == MirrorStatus.SLOW }
            Toast.makeText(
                context,
                if (fastest != null) "测速完成：$available 个可用；最快 ${mirrorLabel(fastest.url)}，${fastest.ms} ms。请点击应用。" else "测速完成：没有可用的镜像。",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun applyFastest() {
        val fastest = bestMirror ?: return
        if (fastest.status != MirrorStatus.OK && fastest.status != MirrorStatus.SLOW) return
        if (!selectMirror(fastest.url)) return
        Toast.makeText(context, "已切换到最快镜像 ${mirrorLabel(fastest.url)}（${fastest.ms} ms）", Toast.LENGTH_SHORT).show()
    }

    private fun manualSelect() {
        val mirrors = mirrorPreferences.mirrors.map { it.second }.distinct()
        val labels = mirrors.map(::mirrorLabel).toTypedArray()
        val currentIndex = mirrors.indexOf(mirrorPreferences.baseUrl).coerceAtLeast(0)
        AlertDialog.Builder(context)
            .setTitle("选择镜像")
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                dialog.dismiss()
                if (selectMirror(mirrors[which])) Toast.makeText(context, "已切换到 ${labels[which]}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun selectMirror(url: String): Boolean {
        val mirrors = mirrorPreferences.mirrors.map { it.second }.distinct()
        val index = mirrors.indexOf(url)
        if (index < 0) return false
        if (url == mirrorPreferences.baseUrl) return true
        preferences.edit().putString(MIRROR_INDEX_PREF, index.toString()).commit()
        updateMirrorSummary()
        refreshAccountStatus()
        return true
    }

    private fun refreshAccountStatus() {
        val name = preferences.getString(ACCOUNT_NAME_PREF, "").orEmpty()
        accountStatus.summary = if (loggedIn && name.isNotEmpty()) "已登录：$name\n当前镜像 ${mirrorLabel(mirrorPreferences.baseUrl)}" else "正在检查登录状态…\n当前镜像 ${mirrorLabel(mirrorPreferences.baseUrl)}"
        logoutAction.isVisible = loggedIn
        loginAction.title = if (loggedIn) "重新登录或切换账号" else "账号密码登录"
        loginAction.summary = if (loggedIn) "点击可重新输入账号密码；需要再次通过滑块验证。" else "在插件内输入账号密码，再手动完成滑块验证。"
        val base = mirrorPreferences.baseUrl.toHttpUrlOrNull() ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) { account.isLoggedIn(base) }
            loggedIn = ok
            accountStatus.summary = if (ok) {
                "已登录" + (name.takeIf(String::isNotEmpty)?.let { "：$it" } ?: "") + "\n当前镜像 ${mirrorLabel(mirrorPreferences.baseUrl)}"
            } else {
                "未登录（或会话已失效）\n当前镜像 ${mirrorLabel(mirrorPreferences.baseUrl)}"
            }
            logoutAction.isVisible = ok
            loginAction.title = if (ok) "重新登录或切换账号" else "账号密码登录"
        }
    }

    private fun openLogin() {
        val base = mirrorPreferences.baseUrl.toHttpUrlOrNull() ?: return
        LoginDialog(
            context = context,
            account = account,
            base = base,
            initialUsername = preferences.getString(ACCOUNT_NAME_PREF, "").orEmpty(),
            onLoggedIn = { name ->
                loggedIn = true
                accountStatus.summary = "已登录：$name\n当前镜像 ${mirrorLabel(mirrorPreferences.baseUrl)}"
                logoutAction.isVisible = true
                loginAction.title = "重新登录或切换账号"
            },
        ).show()
    }

    private fun logout() {
        val base = mirrorPreferences.baseUrl.toHttpUrlOrNull()
        if (base != null) {
            runCatching {
                val cookies = CookieManager.getInstance()
                cookies.getCookie(base.toString()).orEmpty().split(';').map(String::trim).map { it.substringBefore('=') }.filter(String::isNotEmpty).forEach {
                    cookies.setCookie(base.toString(), "$it=; Max-Age=0; Path=/")
                }
                cookies.flush()
            }
        }
        preferences.edit().remove(ACCOUNT_NAME_PREF).putString(ACCOUNT_STATE_PREF, ACCOUNT_LOGGED_OUT).apply()
        loggedIn = false
        accountStatus.summary = "未登录（已清除本机当前镜像的会话）\n当前镜像 ${mirrorLabel(mirrorPreferences.baseUrl)}"
        logoutAction.isVisible = false
        loginAction.title = "账号密码登录"
        Toast.makeText(context, "已清除本插件在当前镜像的登录会话。", Toast.LENGTH_SHORT).show()
    }
}

var SharedPreferences.extraCategories: List<Pair<String, String>>
    get() = getString(EXTRA_CATEGORIES_PREF, null)?.parseAs<List<Pair<String, String>>>().orEmpty()
    set(value) = edit().putString(EXTRA_CATEGORIES_PREF, value.toJsonString()).apply()

val SharedPreferences.titleBlacklist: List<String>
    get() = getString(TITLE_BLACKLIST_PREF, "")
        .orEmpty()
        .split(',', '\n', '\r')
        .map(String::trim)
        .filter(String::isNotEmpty)

val SharedPreferences.filterSearchResults: Boolean
    get() = getBoolean(FILTER_SEARCH_RESULTS_PREF, true)

val SharedPreferences.blacklistMaxScanPages: Int
    get() = getString(BLACKLIST_MAX_SCAN_PAGES_PREF, DEFAULT_MAX_SCAN_PAGES.toString())
        ?.toIntOrNull()
        ?.takeIf { it >= 1 }
        ?: DEFAULT_MAX_SCAN_PAGES

private fun titleBlacklistSummary(value: String?) = value?.takeIf(String::isNotBlank)?.let { "$it\n$TITLE_BLACKLIST_SUMMARY" }
    ?: TITLE_BLACKLIST_SUMMARY

private fun maxScanPagesSummary(value: Int) = "当前值：$value\n$BLACKLIST_MAX_SCAN_PAGES_SUMMARY"

fun SharedPreferences.preferenceMigration() {
    if (contains(URL_LIST_PREF)) {
        edit()
            .remove(DEFAULT_LIST_PREF)
            .remove(URL_LIST_PREF)
            .remove(URL_INDEX_PREF)
            .apply()
    }
}

private const val DEFAULT_LIST_PREF = "defaultBaseUrl"
private const val URL_LIST_PREF = "baseUrlList"
private const val URL_INDEX_PREF = "baseUrlIndex"
private const val EXTRA_CATEGORIES_PREF = "extraCategories"
private const val TITLE_BLACKLIST_PREF = "titleBlacklist"
private const val BLACKLIST_MAX_SCAN_PAGES_PREF = "blacklistMaxScanPages"
private const val FILTER_SEARCH_RESULTS_PREF = "filterSearchResults"
private const val DEFAULT_MAX_SCAN_PAGES = 5
private const val TITLE_BLACKLIST_SUMMARY = "使用英文逗号或换行分隔多个关键词；忽略大小写，始终作用于热门和最新列表。"
private const val BLACKLIST_MAX_SCAN_PAGES_SUMMARY =
    "每次加载最多检查多少个网站页面，包含当前页。找到未被屏蔽的内容后立即返回；只在启用黑名单过滤时生效。"
