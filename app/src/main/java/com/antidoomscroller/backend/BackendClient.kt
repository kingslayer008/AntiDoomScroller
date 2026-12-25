package com.antidoomscroller.backend

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

class BackendApiException(val statusCode: Int, message: String) : Exception(message)

/**
 * Talks to the AntiDoomscroller Cloudflare Worker (free plan) instead of Firebase Cloud
 * Functions. Every request carries the signed-in user's Firebase ID token; the Worker
 * verifies it and performs privileged Firestore/FCM operations with its own service account.
 */
object BackendClient {
    /**
     * Production Worker URL. Keep this in sync with `worker/wrangler.toml` + the deployed
     * workers.dev hostname. No secret lives here — the service account is a Worker secret.
     */
    const val BASE_URL = "https://antidoomscroller-api.dinesh21a.workers.dev"

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 35_000

    /**
     * Blocking network call; invoke from Dispatchers.IO.
     * Returns the `result` object on success. Throws [BackendApiException] for API errors and
     * [IOException] for connectivity errors.
     */
    fun call(name: String, data: Map<String, Any>, idToken: String): Map<*, *> {
        val body = JSONObject().put("data", toJsonValue(data)).toString()
        val connection = (URL("$BASE_URL/v1/$name").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = false
            useCaches = false
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer $idToken")
        }
        try {
            connection.outputStream.use { out -> out.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val json = if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (status !in 200..299) {
                val message = json.optJSONObject("error")?.optString("message")
                    ?.takeIf { it.isNotBlank() }
                    ?: "The backend returned HTTP $status."
                throw BackendApiException(status, message)
            }
            val result = json.opt("result")
            @Suppress("UNCHECKED_CAST")
            return (fromJsonValue(result) as? Map<*, *>) ?: emptyMap<String, Any>()
        } finally {
            connection.disconnect()
        }
    }

    private fun toJsonValue(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is JSONObject, is JSONArray -> value
        is Map<*, *> -> JSONObject().apply {
            for ((key, item) in value) {
                if (item != null) put(key.toString(), toJsonValue(item))
            }
        }
        is Iterable<*> -> JSONArray().apply { for (item in value) put(toJsonValue(item)) }
        is Array<*> -> JSONArray().apply { for (item in value) put(toJsonValue(item)) }
        is Number, is Boolean, is String -> value
        else -> value.toString()
    }

    private fun fromJsonValue(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> buildMap<String, Any?> {
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                put(key, fromJsonValue(value.opt(key)))
            }
        }
        is JSONArray -> buildList<Any?> {
            for (i in 0 until value.length()) add(fromJsonValue(value.opt(i)))
        }
        else -> value
    }
}
