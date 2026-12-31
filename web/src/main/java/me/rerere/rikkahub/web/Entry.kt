package me.rerere.rikkahub.web

import android.util.Log
import io.ktor.http.HttpHeaders
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.ETagProvider
import io.ktor.server.http.content.singlePageApplication
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.conditionalheaders.ConditionalHeaders
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64

private const val TAG = "WebServer"

/** web-ui/public/code-preview.html：工作台代码预览的沙箱页面，要跑用户内容里的内联脚本 */
internal const val CODE_PREVIEW_PATH = "/code-preview.html"

private val INLINE_SCRIPT_REGEX = Regex(
    "<script\\b([^>]*)>(.*?)</script\\s*>",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
)
private val SRC_ATTRIBUTE_REGEX = Regex("\\bsrc\\s*=", RegexOption.IGNORE_CASE)

/**
 * 计算 HTML 中每段内联脚本的 CSP hash source（不带引号，如 `sha256-...`）
 *
 * React Router 预渲染的 index.html 里 `<Scripts />` 会写入内联的路由上下文与入口 import，
 * 不放行它们 Web UI 就白屏。hash 按脚本标签内的原始文本计算，先把 CRLF / CR 换成 LF，
 * 与浏览器解析 HTML 时对输入流的换行规整一致；不处理字符引用，脚本元素内容本来也不解码
 */
internal fun inlineScriptHashes(html: String): List<String> {
    return INLINE_SCRIPT_REGEX.findAll(html)
        .filterNot { SRC_ATTRIBUTE_REGEX.containsMatchIn(it.groupValues[1]) }
        .map { match ->
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(normalizeNewlines(match.groupValues[2]).toByteArray(Charsets.UTF_8))
            "sha256-" + Base64.getEncoder().encodeToString(digest)
        }
        .distinct()
        .toList()
}

private fun normalizeNewlines(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

/**
 * Web UI 页面的 CSP：只跑打包进 APK 的脚本和 index.html 里 hash 命中的内联脚本，
 * SSE / fetch 只能打自己的 API，禁止被嵌套与插件注入
 */
internal fun buildAppCsp(inlineScriptHashes: Collection<String>): String {
    val hashSources = inlineScriptHashes.joinToString("") { " '$it'" }
    return "default-src 'self'; " +
        "script-src 'self'$hashSources; " +
        "style-src 'self' 'unsafe-inline'; " +
        "img-src 'self' data: blob: https:; " +
        "media-src 'self' blob: data:; " +
        "font-src 'self' data:; " +
        "connect-src 'self'; " +
        "frame-src 'self'; " +
        "frame-ancestors 'none'; " +
        "object-src 'none'; " +
        "base-uri 'none'; " +
        "form-action 'self'"
}

/**
 * 代码预览页的 CSP：预览内容是模型生成的任意 HTML / Mermaid，需要内联脚本、CDN 脚本和
 * 本地 Mermaid 离线包的 blob: 脚本（父页面读取 /mermaid.min.js 后经 postMessage 传入），
 * 隔离靠父页面给 iframe 的 sandbox="allow-scripts"（不透明来源，碰不到 Web UI 的存储与带凭据的 API），
 * 这里只收紧到 https 外链、不许回连本服务、只允许被同源页面嵌入
 */
internal const val CODE_PREVIEW_CSP =
    "default-src 'none'; " +
        "script-src 'unsafe-inline' https: blob:; " +
        "style-src 'unsafe-inline' https:; " +
        "img-src https: data: blob:; " +
        "media-src https: data: blob:; " +
        "font-src https: data:; " +
        "connect-src https:; " +
        "frame-ancestors 'self'; " +
        "base-uri 'none'; " +
        "form-action 'none'"

/**
 * 读取打包的 index.html 生成页面 CSP，失败时退回不含 hash 的严格策略，不放开 'unsafe-inline'
 *
 * 资源不存在时 staticResources 也提供不了 index.html，没有会因此白屏的页面；
 * 资源存在但读取出错时页面仍会下发而内联脚本被拦，会白屏，以错误日志为准排查
 */
private fun Application.loadAppCsp(): String {
    val html = try {
        environment.classLoader.getResourceAsStream("static/index.html")
            ?.use { it.readBytes().toString(Charsets.UTF_8) }
    } catch (e: IOException) {
        Log.e(TAG, "Failed to read static/index.html, serving CSP without inline script hashes", e)
        return buildAppCsp(emptyList())
    }
    if (html == null) {
        Log.e(TAG, "static/index.html is missing, serving CSP without inline script hashes")
        return buildAppCsp(emptyList())
    }
    return buildAppCsp(inlineScriptHashes(html))
}

fun startWebServer(
    port: Int = 8080,
    host: String = "0.0.0.0",
    module: suspend Application.() -> Unit
): EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration> {
    return embeddedServer(CIO, port = port, host = host, module = {
        install(Compression)
        install(ConditionalHeaders)
        install(CORS) {
            allowHeader(HttpHeaders.ContentType)
            allowHeader(HttpHeaders.Authorization)
            allowNonSimpleContentTypes = true
            // MOD r25 (F-RWEB-1)：原来 anyHost() 让任意网页都能跨域读写 API
            // （/api/events 会下发整份设置，含 API Key / WebDAV / S3 凭据）。
            // Web UI 由同一端口提供，本身同源、不需要 CORS；这里只额外放行本机回环，
            // 其余来源一律不返回 CORS 头，浏览器读不到响应，预检写请求也发不出去。
            allowHost("127.0.0.1:$port", schemes = listOf("http"))
            allowHost("localhost:$port", schemes = listOf("http"))
            allowHost("[::1]:$port", schemes = listOf("http"))
            anyMethod()
        }
        install(SSE)
        // 不安装 DefaultHeaders：它会自动补 `Server: Ktor/3.6.2` 暴露服务端版本；
        // 安全头在下面的 SecurityHeaders 插件里统一设置
        // MOD r25：用 ApplicationPlugin 挂安全头（intercept 在 embeddedServer 的 module 里
        // 拿不到 call，改用 onCall 钩子）
        val appCsp = loadAppCsp()
        install(createApplicationPlugin("SecurityHeaders") {
            onCall { call ->
                if (call.request.path() == CODE_PREVIEW_PATH) {
                    call.response.header("Content-Security-Policy", CODE_PREVIEW_CSP)
                    call.response.header("X-Frame-Options", "SAMEORIGIN")
                } else {
                    call.response.header("Content-Security-Policy", appCsp)
                    call.response.header("X-Frame-Options", "DENY")
                }
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header("Referrer-Policy", "no-referrer")
            }
        })
        routing {
            staticResources("/", "static") {
                default("index.html")
                enableAutoHeadResponse()
                etag(ETagProvider.StrongSha256)
                modify { resource, call ->
                    val resourcePath = resource.path
                    val cacheControl = when {
                        resourcePath.endsWith(".html") -> "no-cache"
                        resourcePath.contains("/assets/") -> "public, max-age=31536000, immutable"
                        else -> "public, max-age=3600"
                    }
                    call.response.header(HttpHeaders.CacheControl, cacheControl)
                }
                singlePageApplication()
            }
        }
        module()
    })
}
