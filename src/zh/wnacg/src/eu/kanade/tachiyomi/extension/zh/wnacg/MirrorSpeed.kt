package eu.kanade.tachiyomi.extension.zh.wnacg

import android.os.SystemClock
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.utils.asJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

internal class MirrorProbeResult(
    val url: String,
    val status: MirrorStatus,
    val ms: Long? = null,
    val detail: String = "",
)

internal enum class MirrorStatus(val label: String) {
    PENDING("待测速"),
    TESTING("测速中…"),
    OK("可用"),
    SLOW("可用，较慢"),
    UNUSABLE("不可用"),
    FAILED("连接失败"),
}

internal class MirrorProbe(
    private val client: OkHttpClient,
    private val headers: () -> Headers,
) {
    // Homepage HTML, not favicon or HEAD: some CDNs answer those even when the site behind them is broken. Three
    // sequential samples reduce the effect of one cold DNS lookup or TLS handshake; only the median ranks mirrors.
    suspend fun run(mirrors: List<String>): List<MirrorProbeResult> = withContext(Dispatchers.IO) {
        val probeClient = client.newBuilder()
            .cache(null)
            .callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        coroutineScope {
            mirrors.map { url -> async { probe(probeClient, url) } }.awaitAll()
        }
    }

    private suspend fun probe(client: OkHttpClient, url: String): MirrorProbeResult {
        val base = url.trimEnd('/')
        val samples = ArrayList<Long>(SAMPLES)
        var lastError = ""
        repeat(SAMPLES) { attempt ->
            try {
                val started = SystemClock.elapsedRealtimeNanos()
                val response = client.get("$base/?_wnacg_probe=${System.currentTimeMillis()}_$attempt", headers(), Fetch.DOCUMENT, CacheControl.FORCE_NETWORK)
                val ms = response.use { reply ->
                    if (reply.code !in 200..299) {
                        lastError = "HTTP ${reply.code}"
                        return@use null
                    }
                    if (reply.header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true) {
                        lastError = "需要浏览器验证"
                        return@use null
                    }
                    val document = reply.asJsoup()
                    val title = document.title()
                    val isWnacg = title.contains("紳士漫畫") || title.contains("绅士漫画") || document.selectFirst("#album_tabs, .gallary_item, #settings_person") != null
                    if (!isWnacg) {
                        lastError = "返回的不是绅士漫画页面"
                        return@use null
                    }
                    SystemClock.elapsedRealtimeNanos() - started
                } ?: return@repeat
                samples += ms
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                lastError = e.message ?: "网络错误"
            } catch (e: Exception) {
                lastError = e.message ?: "响应解析失败"
            }
        }
        if (samples.isEmpty()) return MirrorProbeResult(base, MirrorStatus.FAILED, detail = lastError.ifEmpty { "没有可用响应" })
        val median = samples.sorted()[samples.size / 2] / 1_000_000
        return MirrorProbeResult(
            url = base,
            status = if (median >= SLOW_MS) MirrorStatus.SLOW else MirrorStatus.OK,
            ms = median,
            detail = if (samples.size < SAMPLES) "成功 ${samples.size}/$SAMPLES 次" else "",
        )
    }

    private companion object {
        const val SAMPLES = 3
        const val PROBE_TIMEOUT_SECONDS = 8L
        const val SLOW_MS = 1500L
    }
}

// Read-only helpers shared with the settings UI; unit tests can exercise them without Android.
internal fun mirrorLabel(url: String): String = url.substringAfter("://").trimEnd('/')

internal fun chooseFastest(results: List<MirrorProbeResult>): MirrorProbeResult? = results
    .filter { it.status == MirrorStatus.OK || it.status == MirrorStatus.SLOW }
    .minWithOrNull(compareBy<MirrorProbeResult> { it.ms ?: Long.MAX_VALUE }.thenBy { it.url })

internal fun formatLatency(result: MirrorProbeResult): String = when {
    result.status == MirrorStatus.PENDING -> "待测速"
    result.status == MirrorStatus.TESTING -> "测速中…"
    result.ms != null && result.detail.isNotEmpty() -> "${result.ms} ms · ${result.detail}"
    result.ms != null -> "${result.ms} ms"
    result.detail.isNotEmpty() -> result.detail
    else -> result.status.label
}

internal fun mirrorSelectionSummary(url: String?, results: List<MirrorProbeResult>): String {
    if (url.isNullOrBlank()) return "尚未选择镜像"
    val result = results.firstOrNull { it.url == url }
    val line = buildString {
        append("当前：")
        append(mirrorLabel(url))
        if (result?.ms != null) append(" · ${result.ms} ms")
        if (result?.status == MirrorStatus.FAILED) append("（上次测速失败）")
    }
    val best = chooseFastest(results) ?: return line
    if (best.url == url || results.any { it.status == MirrorStatus.TESTING }) return line
    return "$line\n最快：${mirrorLabel(best.url)} · ${best.ms} ms（尚未应用）"
}
