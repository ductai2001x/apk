package com.autumatic.autopass

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object SrvResolver {
    /**
     * Android không có javax.naming nên mongodb-driver-sync sẽ lỗi nếu dùng trực tiếp mongodb+srv://.
     * Hàm này phân giải SRV + TXT qua DNS-over-HTTPS (dns.google) thành chuỗi mongodb:// chuẩn.
     */
    fun resolveIfNeeded(rawUri: String): String {
        val trimmed = rawUri.trim()
        if (!trimmed.startsWith("mongodb+srv://")) {
            return trimmed
        }

        val withoutScheme = trimmed.removePrefix("mongodb+srv://")
        val slashIndex = withoutScheme.indexOf('/')
        val authority = if (slashIndex >= 0) withoutScheme.substring(0, slashIndex) else withoutScheme
        val pathAndQuery = if (slashIndex >= 0) withoutScheme.substring(slashIndex) else "/"

        val atIndex = authority.lastIndexOf('@')
        val authPart = if (atIndex >= 0) authority.substring(0, atIndex + 1) else ""
        val host = if (atIndex >= 0) authority.substring(atIndex + 1) else authority

        val srvHosts = queryDns("_mongodb._tcp.$host", 33) { data ->
            // SRV format: priority weight port target
            val parts = data.trim().split(Regex("\\s+"))
            if (parts.size >= 4) {
                val port = parts[2]
                val target = parts[3].trimEnd('.')
                "$target:$port"
            } else null
        }

        if (srvHosts.isEmpty()) {
            throw IllegalStateException("Không phân giải được SRV DNS cho $host. Kiểm tra lại kết nối mạng hoặc MONGODB_URI.")
        }

        val txtOptions = queryDns(host, 16) { data ->
            data.replace("\"", "").replace(" ", "").trim()
        }.filter { it.isNotEmpty() }.joinToString("&")

        val pathPart = pathAndQuery.substringBefore('?')
        val existingQuery = pathAndQuery.substringAfter('?', "")

        val params = mutableListOf<String>()
        if (txtOptions.isNotEmpty()) params.add(txtOptions)
        if (existingQuery.isNotEmpty()) params.add(existingQuery)
        val combined = params.joinToString("&")
        val finalParams = if ("ssl=" !in combined.lowercase() && "tls=" !in combined.lowercase()) {
            if (combined.isEmpty()) "tls=true" else "$combined&tls=true"
        } else {
            combined
        }

        val normalizedPath = if (pathPart.isEmpty()) "/" else pathPart
        return "mongodb://$authPart${srvHosts.joinToString(",")}$normalizedPath?$finalParams"
    }

    private fun queryDns(name: String, type: Int, mapper: (String) -> String?): List<String> {
        val url = URL("https://dns.google/resolve?name=$name&type=$type")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("DNS query thất bại ($code) cho $name")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val answers = json.optJSONArray("Answer") ?: return emptyList()
            val results = mutableListOf<String>()
            for (i in 0 until answers.length()) {
                val item = answers.getJSONObject(i)
                val data = item.optString("data", "")
                mapper(data)?.let { results.add(it) }
            }
            return results
        } finally {
            conn.disconnect()
        }
    }
}
