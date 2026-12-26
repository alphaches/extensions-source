package eu.kanade.tachiyomi.extension.zh.wnacg

import kotlinx.serialization.Serializable

@Serializable
class ReleasePageConfig(
    val sites: List<ReleasePageSite>,
)

@Serializable
class ReleasePageSite(
    val url: String,
)

@Serializable
class LoginReply(
    val ret: Boolean = false,
    val html: String = "",
)

@Serializable
class SliderChallenge(
    val token: String = "",
    val bg: String = "",
    val piece: String = "",
    val w: Int = 0,
    val h: Int = 0,
    val y: Int = 0,
    val s: Int = 0,
    val error: String = "",
)

@Serializable
class SliderVerdict(
    val pass: String = "",
    val error: String = "",
)
