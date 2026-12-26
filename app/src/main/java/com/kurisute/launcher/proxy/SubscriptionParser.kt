package com.kurisute.launcher.proxy

import org.json.JSONObject
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.net.URI
import java.net.URLDecoder
import java.util.Base64

data class ProxyNodeSummary(
    val name: String,
    val type: String,
    val server: String,
    val port: Int,
    val isJapan: Boolean
)

data class ParsedSubscription(
    val rawProxies: List<Map<String, Any?>>,
    val nodes: List<ProxyNodeSummary>
)

/**
 * 3-level subscription parser ported from PC kurisute-launcher:
 * 1. Clash/Mihomo YAML (preserves ALL proxy fields verbatim so anytls/reality-opts/etc. work)
 * 2. Plain URI list (vmess / ss / trojan / vless / hysteria2 / hy2)
 * 3. Base64-decoded URI list (supports URL-safe Base64 and missing '=' padding)
 */
object SubscriptionParser {

    private val JAPAN_REGEX = Regex(
        "(日本|东京|東京|大阪|埼玉|横滨|名古屋|福冈|jp|japan|tokyo|osaka|\uD83C\uDDEF\uD83C\uDDF5|\\btyo\\b|\\bkix\\b|\\bnrt\\b)",
        RegexOption.IGNORE_CASE
    )

    fun isJapanNode(name: String?): Boolean {
        if (name.isNullOrEmpty()) return false
        return JAPAN_REGEX.containsMatchIn(name)
    }

    fun decodeBase64Flexible(str: String): String {
        val cleaned = str.trim().replace('-', '+').replace('_', '/').replace(Regex("\\s+"), "")
        val padLen = (4 - (cleaned.length % 4)) % 4
        val padded = if (padLen == 0) cleaned else cleaned + "=".repeat(padLen)
        return String(Base64.getDecoder().decode(padded), Charsets.UTF_8)
    }

    private fun urlDecodeSafe(raw: String): String {
        return try {
            URLDecoder.decode(raw, Charsets.UTF_8.name())
        } catch (_: Exception) {
            raw
        }
    }

    private fun splitFragment(uriStr: String): Pair<String, String> {
        val hashIdx = uriStr.indexOf('#')
        return if (hashIdx >= 0) {
            uriStr.substring(0, hashIdx) to urlDecodeSafe(uriStr.substring(hashIdx + 1))
        } else {
            uriStr to ""
        }
    }

    private fun parseQueryParams(query: String?): Map<String, String> {
        if (query.isNullOrEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq >= 0) {
                val k = urlDecodeSafe(pair.substring(0, eq))
                val v = urlDecodeSafe(pair.substring(eq + 1))
                map[k] = v
            } else {
                map[urlDecodeSafe(pair)] = ""
            }
        }
        return map
    }

    private fun deepCopyYamlValue(value: Any?): Any? {
        return when (value) {
            is Map<*, *> -> {
                val out = LinkedHashMap<String, Any?>(value.size)
                for ((k, v) in value) {
                    if (k != null) out[k.toString()] = deepCopyYamlValue(v)
                }
                out
            }
            is List<*> -> value.map { deepCopyYamlValue(it) }
            else -> value
        }
    }

    private fun parseVmessUri(uri: String): Map<String, Any?>? {
        val b64 = uri.substring("vmess://".length).trim()
        val obj = JSONObject(decodeBase64Flexible(b64))
        val server = obj.optString("add", "").trim()
        val port = obj.optString("port", "0").toIntOrNull() ?: obj.optInt("port", 0)
        val uuid = obj.optString("id", "").trim()
        if (server.isEmpty() || port <= 0 || uuid.isEmpty()) return null

        val proxy = LinkedHashMap<String, Any?>()
        proxy["name"] = obj.optString("ps", "").ifBlank { "$server:$port" }
        proxy["type"] = "vmess"
        proxy["server"] = server
        proxy["port"] = port
        proxy["uuid"] = uuid
        proxy["alterId"] = obj.optString("aid", "0").toIntOrNull() ?: obj.optInt("aid", 0)
        proxy["cipher"] = obj.optString("scy", "auto").ifBlank { "auto" }
        proxy["udp"] = true

        if (obj.optString("tls", "") == "tls") {
            proxy["tls"] = true
            val sni = obj.optString("sni", "").ifBlank { obj.optString("host", "") }
            if (sni.isNotEmpty()) proxy["servername"] = sni
            proxy["skip-cert-verify"] = true
        }

        val net = obj.optString("net", "")
        val path = obj.optString("path", "")
        val host = obj.optString("host", "")
        if (net == "ws") {
            proxy["network"] = "ws"
            val wsOpts = LinkedHashMap<String, Any?>()
            wsOpts["path"] = path.ifEmpty { "/" }
            if (host.isNotEmpty()) wsOpts["headers"] = linkedMapOf("Host" to host)
            proxy["ws-opts"] = wsOpts
        } else if (net == "grpc") {
            proxy["network"] = "grpc"
            proxy["grpc-opts"] = linkedMapOf("grpc-service-name" to path)
        }
        return proxy
    }

    private fun parseSsUri(uri: String): Map<String, Any?>? {
        val (noHash, fragName) = splitFragment(uri.substring("ss://".length))
        val mainPart = noHash.substringBefore('?')

        val cipher: String
        val password: String
        val server: String
        val port: Int

        if (mainPart.contains('@')) {
            val userInfo = mainPart.substringBefore('@')
            val hostPort = mainPart.substringAfter('@')
            val decodedUser = if (userInfo.contains(':')) urlDecodeSafe(userInfo) else decodeBase64Flexible(userInfo)
            val colon = decodedUser.indexOf(':')
            if (colon <= 0) return null
            cipher = decodedUser.substring(0, colon)
            password = decodedUser.substring(colon + 1)
            val lastColon = hostPort.lastIndexOf(':')
            if (lastColon <= 0) return null
            server = hostPort.substring(0, lastColon).trim('[', ']')
            port = hostPort.substring(lastColon + 1).toIntOrNull() ?: return null
        } else {
            val decoded = decodeBase64Flexible(mainPart)
            val at = decoded.lastIndexOf('@')
            if (at <= 0) return null
            val userInfo = decoded.substring(0, at)
            val hostPort = decoded.substring(at + 1)
            val colon = userInfo.indexOf(':')
            if (colon <= 0) return null
            cipher = userInfo.substring(0, colon)
            password = userInfo.substring(colon + 1)
            val lastColon = hostPort.lastIndexOf(':')
            if (lastColon <= 0) return null
            server = hostPort.substring(0, lastColon).trim('[', ']')
            port = hostPort.substring(lastColon + 1).toIntOrNull() ?: return null
        }

        if (server.isEmpty() || port <= 0 || cipher.isEmpty()) return null
        return linkedMapOf(
            "name" to fragName.ifBlank { "$server:$port" },
            "type" to "ss",
            "server" to server,
            "port" to port,
            "cipher" to cipher,
            "password" to password,
            "udp" to true
        )
    }

    private fun parseTrojanUri(uri: String): Map<String, Any?>? {
        val (base, fragName) = splitFragment(uri)
        val u = URI(base)
        val server = u.host ?: return null
        val port = if (u.port > 0) u.port else 443
        val password = urlDecodeSafe(u.rawUserInfo ?: "")
        val params = parseQueryParams(u.rawQuery)

        val proxy = LinkedHashMap<String, Any?>()
        proxy["name"] = fragName.ifBlank { "$server:$port" }
        proxy["type"] = "trojan"
        proxy["server"] = server
        proxy["port"] = port
        proxy["password"] = password
        proxy["udp"] = true
        proxy["skip-cert-verify"] = true

        val sni = params["sni"]?.takeIf { it.isNotEmpty() } ?: params["peer"]?.takeIf { it.isNotEmpty() }
        if (sni != null) proxy["sni"] = sni

        if (params["type"] == "ws") {
            proxy["network"] = "ws"
            val wsOpts = LinkedHashMap<String, Any?>()
            wsOpts["path"] = params["path"]?.takeIf { it.isNotEmpty() } ?: "/"
            val host = params["host"]
            if (!host.isNullOrEmpty()) wsOpts["headers"] = linkedMapOf("Host" to host)
            proxy["ws-opts"] = wsOpts
        }
        return proxy
    }

    private fun parseVlessUri(uri: String): Map<String, Any?>? {
        val (base, fragName) = splitFragment(uri)
        val u = URI(base)
        val server = u.host ?: return null
        val port = if (u.port > 0) u.port else 443
        val uuid = urlDecodeSafe(u.rawUserInfo ?: "")
        if (uuid.isEmpty()) return null
        val params = parseQueryParams(u.rawQuery)
        val security = params["security"].orEmpty()

        val proxy = LinkedHashMap<String, Any?>()
        proxy["name"] = fragName.ifBlank { "$server:$port" }
        proxy["type"] = "vless"
        proxy["server"] = server
        proxy["port"] = port
        proxy["uuid"] = uuid
        proxy["udp"] = true
        proxy["tls"] = security == "tls" || security == "reality"
        proxy["skip-cert-verify"] = true

        params["flow"]?.takeIf { it.isNotEmpty() }?.let { proxy["flow"] = it }
        params["sni"]?.takeIf { it.isNotEmpty() }?.let { proxy["servername"] = it }
        params["fp"]?.takeIf { it.isNotEmpty() }?.let { proxy["client-fingerprint"] = it }

        if (security == "reality") {
            proxy["reality-opts"] = linkedMapOf(
                "public-key" to params["pbk"].orEmpty(),
                "short-id" to params["sid"].orEmpty()
            )
        }

        when (params["type"]) {
            "ws" -> {
                proxy["network"] = "ws"
                val wsOpts = LinkedHashMap<String, Any?>()
                wsOpts["path"] = params["path"]?.takeIf { it.isNotEmpty() } ?: "/"
                val host = params["host"]
                if (!host.isNullOrEmpty()) wsOpts["headers"] = linkedMapOf("Host" to host)
                proxy["ws-opts"] = wsOpts
            }
            "grpc" -> {
                proxy["network"] = "grpc"
                proxy["grpc-opts"] = linkedMapOf("grpc-service-name" to params["serviceName"].orEmpty())
            }
        }
        return proxy
    }

    private fun parseHysteria2Uri(uri: String): Map<String, Any?>? {
        val normalized = if (uri.startsWith("hy2://", ignoreCase = true)) {
            "hysteria2://" + uri.substring("hy2://".length)
        } else {
            uri
        }
        val (base, fragName) = splitFragment(normalized)
        val u = URI(base)
        val server = u.host ?: return null
        val port = if (u.port > 0) u.port else 443
        val password = urlDecodeSafe(u.rawUserInfo ?: "")
        val params = parseQueryParams(u.rawQuery)

        val proxy = LinkedHashMap<String, Any?>()
        proxy["name"] = fragName.ifBlank { "$server:$port" }
        proxy["type"] = "hysteria2"
        proxy["server"] = server
        proxy["port"] = port
        proxy["password"] = password
        proxy["skip-cert-verify"] = true

        params["sni"]?.takeIf { it.isNotEmpty() }?.let { proxy["sni"] = it }
        params["obfs"]?.takeIf { it.isNotEmpty() }?.let { obfs ->
            proxy["obfs"] = obfs
            params["obfs-password"]?.takeIf { it.isNotEmpty() }?.let { proxy["obfs-password"] = it }
        }
        return proxy
    }

    private fun parseAnyTlsUri(line: String): Map<String, Any?>? {
        val (base, name) = splitFragment(line)
        val uri = URI(base)
        val server = uri.host?.removeSurrounding("[", "]") ?: return null
        val port = if (uri.port == -1) 443 else uri.port
        if (port !in 1..65535) return null
        // URI userInfo decodes percent escapes while preserving literal '+'.
        val password = uri.userInfo?.takeIf { it.isNotEmpty() } ?: return null
        val params = parseQueryParams(uri.rawQuery)
        val proxy = linkedMapOf<String, Any?>(
            "name" to name.ifBlank { "$server:$port" },
            "type" to "anytls", "server" to server, "port" to port, "password" to password
        )
        val sni = params["sni"] ?: params["serverName"]
        if (!sni.isNullOrBlank()) proxy["sni"] = sni
        val insecure = params["insecure"] ?: params["allowInsecure"] ?: params["skip-cert-verify"]
        proxy["skip-cert-verify"] = insecure == "1" || insecure.equals("true", ignoreCase = true)
        val fp = params["fp"] ?: params["client-fingerprint"]
        if (!fp.isNullOrBlank()) proxy["client-fingerprint"] = fp
        params["alpn"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }?.let { proxy["alpn"] = it }
        return proxy
    }

    private fun parseUriLines(text: String): List<Map<String, Any?>> {
        val proxies = ArrayList<Map<String, Any?>>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            try {
                val p = when {
                    line.startsWith("anytls://", ignoreCase = true) -> parseAnyTlsUri(line)
                    line.startsWith("vmess://", ignoreCase = true) -> parseVmessUri(line)
                    line.startsWith("ss://", ignoreCase = true) -> parseSsUri(line)
                    line.startsWith("trojan://", ignoreCase = true) -> parseTrojanUri(line)
                    line.startsWith("vless://", ignoreCase = true) -> parseVlessUri(line)
                    line.startsWith("hysteria2://", ignoreCase = true) ||
                        line.startsWith("hy2://", ignoreCase = true) -> parseHysteria2Uri(line)
                    else -> null
                }
                if (p != null && p["server"] != null && p["port"] != null) {
                    proxies.add(p)
                }
            } catch (_: Exception) {
                // Skip malformed URI line
            }
        }
        return proxies
    }

    private fun deduplicateNames(proxies: List<Map<String, Any?>>): List<Map<String, Any?>> {
        val seen = HashMap<String, Int>()
        return proxies.mapIndexed { idx, p ->
            val base = p["name"]?.toString()?.trim()?.ifEmpty { null } ?: "节点-${idx + 1}"
            val count = seen[base] ?: 0
            seen[base] = count + 1
            val uniqueName = if (count == 0) base else "$base (${count + 1})"
            val copy = LinkedHashMap<String, Any?>(p)
            copy["name"] = uniqueName
            copy
        }
    }

    private fun loadYamlSafe(rawText: String): Any? {
        val loaderOpts = LoaderOptions().apply {
            codePointLimit = 10 * 1024 * 1024
        }
        return Yaml(SafeConstructor(loaderOpts)).load<Any?>(rawText)
    }

    fun parseSubscriptionContent(rawText: String): ParsedSubscription = parseContent(rawText, true)

    private fun parseContent(rawText: String, allowBase64: Boolean): ParsedSubscription {
        val text = rawText.trim()
        if (text.isEmpty()) throw IllegalArgumentException("订阅返回内容为空")

        var proxies: List<Map<String, Any?>> = emptyList()

        // 1. Clash / Mihomo YAML (copy ALL fields verbatim — no field whitelist!)
        try {
            val doc = loadYamlSafe(text)
            if (doc is Map<*, *>) {
                val list = doc["proxies"]
                if (list is List<*> && list.isNotEmpty()) {
                    val parsed = ArrayList<Map<String, Any?>>()
                    for (item in list) {
                        if (item !is Map<*, *>) continue
                        val name = item["name"]?.toString()?.trim().orEmpty()
                        val type = item["type"]?.toString()?.trim().orEmpty()
                        val server = item["server"]?.toString()?.trim().orEmpty()
                        if (name.isEmpty() || type.isEmpty() || server.isEmpty()) continue
                        @Suppress("UNCHECKED_CAST")
                        parsed.add(deepCopyYamlValue(item) as Map<String, Any?>)
                    }
                    proxies = parsed
                }
            }
        } catch (_: Exception) {
            // Fall through to URI list / Base64
        }

        // 2. Plain URI list
        if (proxies.isEmpty()) {
            proxies = parseUriLines(text)
        }

        // Decode only once, accepting either YAML or URI lines.
        if (allowBase64 && proxies.isEmpty()) {
            try {
                return parseContent(decodeBase64Flexible(text), false)
            } catch (_: Exception) {
                // Ignore
            }
        }

        if (proxies.isEmpty()) {
            throw IllegalArgumentException("未能解析出有效节点（支持 Clash YAML 和 Base64/anytls/vmess/ss/trojan/vless/hysteria2）")
        }

        // Deduplicate names, then stable-sort Japan nodes to the top
        val deduped = deduplicateNames(proxies)
        val sorted = deduped.sortedWith(
            compareBy { if (isJapanNode(it["name"]?.toString())) 0 else 1 }
        )

        val summaries = sorted.map { p ->
            val name = p["name"]?.toString().orEmpty()
            val portVal = when (val pv = p["port"]) {
                is Number -> pv.toInt()
                else -> pv?.toString()?.toIntOrNull() ?: 0
            }
            ProxyNodeSummary(
                name = name,
                type = p["type"]?.toString().orEmpty(),
                server = p["server"]?.toString().orEmpty(),
                port = portVal,
                isJapan = isJapanNode(name)
            )
        }

        return ParsedSubscription(rawProxies = sorted, nodes = summaries)
    }

    fun loadCachedProxiesYaml(rawYaml: String): List<Map<String, Any?>> {
        val doc = loadYamlSafe(rawYaml) ?: return emptyList()
        if (doc !is List<*>) return emptyList()
        val result = ArrayList<Map<String, Any?>>()
        for (item in doc) {
            if (item is Map<*, *>) {
                @Suppress("UNCHECKED_CAST")
                result.add(deepCopyYamlValue(item) as Map<String, Any?>)
            }
        }
        return result
    }

    fun dumpYaml(data: Any): String {
        val opts = DumperOptions().apply {
            defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
            isAllowUnicode = true
            width = 4096
        }
        return Yaml(opts).dump(data)
    }
}
