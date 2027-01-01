// SPDX-License-Identifier: AGPL-3.0-or-later
package app.concat.editor.material

import android.webkit.CookieManager
import java.io.File
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Safe Netscape cookies.txt & header codec scoped strictly to each MaterialSite's permitted domains.
 * Never logs cookie values and guarantees temporary export files stay inside app-private cache.
 */
object PlatformCookieCodec {
    data class CookieEntry(
        val domain: String,
        val includeSubdomains: Boolean,
        val path: String,
        val secure: Boolean,
        val expires: Long,
        val name: String,
        val value: String,
    )

    private val INVALID_CHARS = Regex("[\\r\\n\\t\\u0000]")
    private val VALID_NAME = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")
    private val VALID_DOMAIN = Regex("^[a-z0-9.-]{3,180}$")
    private const val DEFAULT_PERSIST_SECONDS = 30L * 24L * 3600L

    /**
     * Parses either a Netscape cookies.txt block or a raw `name=value; name2=value2` Cookie header.
     * Drops comments, expired entries, control/tab characters, and any domain outside `site.loginDomains`.
     * Netscape input never falls through to header parsing (prevents foreign cookie injection).
     */
    fun parseForSite(
        site: MaterialSite,
        raw: String,
        nowSeconds: Long = System.currentTimeMillis() / 1000L,
    ): List<CookieEntry> {
        if (site == MaterialSite.LOCAL) return emptyList()
        val text = raw.trim()
        if (text.isEmpty() || text.length > 256 * 1024) return emptyList()
        if (isNetscapeInput(text)) {
            return parseNetscape(site, text, nowSeconds)
        }
        return parseHeaderString(site, text)
    }

    internal fun isNetscapeInput(text: String): Boolean {
        if (text.startsWith("# Netscape", ignoreCase = true) ||
            text.startsWith("# HTTP Cookie File", ignoreCase = true) ||
            text.startsWith("#HttpOnly_", ignoreCase = true)) {
            return true
        }
        return text.lineSequence().any { line ->
            val trimmed = line.trim()
            trimmed.isNotEmpty() && !trimmed.startsWith("#") && trimmed.count { it == '\t' } >= 6
        }
    }

    private fun parseNetscape(site: MaterialSite, text: String, nowSeconds: Long): List<CookieEntry> {
        val out = linkedMapOf<Pair<String, String>, CookieEntry>()
        for (rawLine in text.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val line = when {
                trimmed.startsWith("#HttpOnly_", ignoreCase = true) -> trimmed.substring("#HttpOnly_".length)
                trimmed.startsWith("#") -> continue
                else -> trimmed
            }
            val parts = line.split('\t')
            if (parts.size != 7) continue
            val rawDomain = parts[0].trim().lowercase(Locale.ROOT)
            val cleanHost = rawDomain.trimStart('.')
            if (!isPermittedDomain(site, cleanHost)) continue
            val includeSub = parts[1].trim().equals("TRUE", ignoreCase = true) || rawDomain.startsWith(".")
            val path = sanitizePath(parts[2].trim()) ?: continue
            val secure = parts[3].trim().equals("TRUE", ignoreCase = true)
            val expires = parts[4].trim().toLongOrNull() ?: 0L
            if (expires > 0L && expires <= nowSeconds) continue
            val name = parts[5].trim()
            val value = parts[6].trim()
            if (!isValidCookie(name, value)) continue
            val domain = if (includeSub) ".$cleanHost" else cleanHost
            out[cleanHost to name] = CookieEntry(domain, includeSub, path, secure, expires, name, value)
        }
        return out.values.toList()
    }

    private fun parseHeaderString(site: MaterialSite, text: String): List<CookieEntry> {
        val cleanedLines = text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .joinToString("; ")
        val singleLine = cleanedLines.replaceFirst(Regex("(?i)^cookie\\s*:\\s*"), "")
        val host = runCatching { URL(site.loginOrigin).host.lowercase(Locale.ROOT) }.getOrNull() ?: return emptyList()
        if (!isPermittedDomain(site, host)) return emptyList()
        val rootDomain = site.loginDomains.firstOrNull()?.lowercase(Locale.ROOT) ?: host
        val out = linkedMapOf<String, CookieEntry>()
        for (pair in singleLine.split(';')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val name = pair.substring(0, eq).trim()
            val value = pair.substring(eq + 1).trim()
            if (!isValidCookie(name, value)) continue
            val hostOnly = name.startsWith("__Host-")
            out[name] = CookieEntry(
                domain = if (hostOnly) host else ".$rootDomain",
                includeSubdomains = !hostOnly,
                path = "/",
                secure = true,
                expires = 0L,
                name = name,
                value = value,
            )
        }
        return out.values.toList()
    }

    /** Formats WebView `origin -> cookieHeader` pairs into a standard Netscape cookies.txt string. */
    fun toNetscape(site: MaterialSite, originCookies: Map<String, String>): String {
        if (site == MaterialSite.LOCAL) return ""
        val entries = linkedMapOf<Pair<String, String>, CookieEntry>()
        for ((origin, header) in originCookies) {
            if (header.isBlank()) continue
            val url = runCatching { URL(origin) }.getOrNull() ?: continue
            val host = url.host.lowercase(Locale.ROOT)
            if (!MaterialSite.permitted(url, site.loginDomains)) continue
            val rootDomain = site.loginDomains.firstOrNull { d -> host == d || host.endsWith(".$d") } ?: host
            for (pair in header.split(';')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val name = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (!isValidCookie(name, value)) continue
                entries[rootDomain to name] = CookieEntry(
                    domain = ".$rootDomain",
                    includeSubdomains = true,
                    path = "/",
                    secure = true,
                    expires = 0L,
                    name = name,
                    value = value,
                )
            }
        }
        if (entries.isEmpty()) return ""
        return buildString {
            append("# Netscape HTTP Cookie File\n")
            for (c in entries.values) {
                append(c.domain).append('\t')
                append(if (c.includeSubdomains) "TRUE" else "FALSE").append('\t')
                append(c.path).append('\t')
                append(if (c.secure) "TRUE" else "FALSE").append('\t')
                append(c.expires).append('\t')
                append(c.name).append('\t')
                append(c.value).append('\n')
            }
        }
    }

    internal fun buildSetCookieHeader(entry: CookieEntry, nowSeconds: Long = System.currentTimeMillis() / 1000L): String {
        val host = entry.domain.trimStart('.')
        val hostOnly = entry.name.startsWith("__Host-")
        val path = if (hostOnly) "/" else entry.path
        val secure = entry.secure || hostOnly || entry.name.startsWith("__Secure-")
        val persistUntil = if (entry.expires > nowSeconds) entry.expires else (nowSeconds + DEFAULT_PERSIST_SECONDS)
        val expiresHttp = formatHttpDate(persistUntil * 1000L)
        return buildString {
            append(entry.name).append('=').append(entry.value)
            append("; Path=").append(path)
            if (entry.includeSubdomains && !hostOnly) append("; Domain=").append(host)
            if (secure) append("; Secure")
            append("; Expires=").append(expiresHttp)
        }
    }

    fun importIntoWebView(site: MaterialSite, raw: String): Int {
        val parsed = parseForSite(site, raw)
        if (parsed.isEmpty()) {
            throw MaterialReasonException("未识别到属于${site.labelZh}的有效 Cookie，请检查粘贴内容")
        }
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        val nowSeconds = System.currentTimeMillis() / 1000L
        for (entry in parsed) {
            val host = entry.domain.trimStart('.')
            manager.setCookie("https://$host/", buildSetCookieHeader(entry, nowSeconds))
        }
        manager.flush()
        MaterialDiagnostics.event("cookie.import", "${site.code} count=${parsed.size} session=${PlatformSession.hasSession(site)}")
        return parsed.size
    }

    /** All origins that may hold cookies for `site`, including SSO loginDomains and non-root login paths. */
    internal fun allCookieOrigins(site: MaterialSite): List<String> {
        if (site == MaterialSite.LOCAL) return emptyList()
        val origins = linkedSetOf<String>()
        origins.addAll(site.cookieOrigins)
        if (site.loginOrigin.isNotBlank()) origins.add(site.loginOrigin)
        if (site.loginPage.isNotBlank()) origins.add(site.loginPage)
        if (site.homePage.isNotBlank()) origins.add(site.homePage)
        for (domain in site.loginDomains) {
            val d = domain.lowercase(Locale.ROOT)
            origins.add("https://$d/")
            origins.add("https://www.$d/")
        }
        if (site == MaterialSite.IG) origins.add("https://accountscenter.meta.com/")
        if (site == MaterialSite.DY) origins.add("https://sso.douyin.com/")
        return origins.toList()
    }

    /** Exports cookies for `site` into a private cache temp Netscape file for yt-dlp. Caller must delete it. */
    fun exportSiteCookiesFile(site: MaterialSite, cookieDir: File): File? {
        if (site == MaterialSite.LOCAL) return null
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return null
        val originCookies = linkedMapOf<String, String>()
        for (origin in allCookieOrigins(site)) {
            val header = runCatching { manager.getCookie(origin) }.getOrNull().orEmpty()
            if (header.isNotBlank()) originCookies[origin] = header
        }
        val content = toNetscape(site, originCookies)
        if (content.isBlank()) return null
        cookieDir.mkdirs()
        val file = File(cookieDir, "bkcut-cookies-${site.code.lowercase(Locale.ROOT)}-${UUID.randomUUID()}.txt")
        file.writeText(content, Charsets.UTF_8)
        return file
    }

    /** Deletes any leftover temporary cookie files from prior killed runs. */
    fun sweepTempCookies(cookieDir: File) {
        if (!cookieDir.isDirectory) return
        cookieDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith("bkcut-cookies-") && file.name.endsWith(".txt")) {
                file.delete()
            }
        }
    }

    fun hasAnyCookies(site: MaterialSite): Boolean {
        if (site == MaterialSite.LOCAL) return false
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return false
        return allCookieOrigins(site).any { !manager.getCookie(it).isNullOrBlank() }
    }

    fun clearSiteCookies(site: MaterialSite) {
        if (site == MaterialSite.LOCAL) return
        val manager = runCatching { CookieManager.getInstance() }.getOrNull() ?: return
        val origins = allCookieOrigins(site)
        val hosts = linkedSetOf<String>()
        val paths = linkedSetOf("/")
        val names = linkedSetOf<String>()
        for (origin in origins) {
            runCatching { URL(origin) }.getOrNull()?.let { u ->
                hosts.add(u.host.lowercase(Locale.ROOT))
                val p = u.path.orEmpty()
                if (p.length > 1 && p.startsWith("/")) paths.add(p)
            }
            val raw = runCatching { manager.getCookie(origin) }.getOrNull().orEmpty()
            for (part in raw.split(';')) {
                val name = part.substringBefore('=').trim()
                if (name.isNotEmpty()) names.add(name)
            }
        }
        hosts.addAll(site.loginDomains.map { it.lowercase(Locale.ROOT) })
        for (host in hosts) {
            val targetUrl = "https://$host/"
            for (name in names) {
                for (path in paths) {
                    manager.setCookie(targetUrl, "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=$path; Secure")
                    if (!name.startsWith("__Host-")) {
                        manager.setCookie(targetUrl, "$name=; Domain=$host; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=$path; Secure")
                        manager.setCookie(targetUrl, "$name=; Domain=.$host; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=$path; Secure")
                    }
                }
            }
        }
        manager.flush()
        MaterialDiagnostics.event("cookie.clear", "${site.code} cleared=${names.size}")
    }

    private fun sanitizePath(raw: String): String? {
        if (!raw.startsWith("/") || raw.length > 512) return null
        if (INVALID_CHARS.containsMatchIn(raw) || ';' in raw || raw.any(Char::isWhitespace)) return null
        return raw
    }

    private fun formatHttpDate(epochMillis: Long): String {
        val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("GMT")
        return fmt.format(Date(epochMillis))
    }

    private fun isPermittedDomain(site: MaterialSite, host: String): Boolean {
        if (!VALID_DOMAIN.matches(host)) return false
        val url = runCatching { URL("https://$host/") }.getOrNull() ?: return false
        return MaterialSite.permitted(url, site.loginDomains)
    }

    private fun isValidCookie(name: String, value: String): Boolean {
        if (name.isEmpty() || name.length > 256 || value.isEmpty() || value.length > 8192) return false
        if (!VALID_NAME.matches(name)) return false
        if (INVALID_CHARS.containsMatchIn(value) || ';' in value) return false
        return true
    }
}
