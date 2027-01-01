package com.hentaipark.hentai_park

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class RemoteSubtitle(
    val fileId: Long,
    val language: String,
    val languageName: String,
    val release: String,
    val format: String,
    val downloads: Int,
    val hearingImpaired: Boolean,
)

internal data class DownloadedSubtitle(val fileName: String, val bytes: ByteArray)

/**
 * OpenSubtitles.com REST client. API credentials are user-configured and never
 * embedded in the APK or written to logs. Network methods run on Dispatchers.IO.
 */
internal object OpenSubtitles {
    private const val BASE = "https://api.opensubtitles.com/api/v1"
    private const val KEY_ALIAS = "hent Park OpenSubtitles API key"
    private const val PREFS = "opensubtitles_credentials"
    private const val PREF_KEY = "encrypted_api_key"
    private const val USER_AGENT = "HentaiPark Android/0.20.0"

    fun hasApiKey(context: Context): Boolean = readApiKey(context).isNotBlank()

    fun saveApiKey(context: Context, value: String) {
        val key = value.trim()
        require(key.length in 8..512 && key.none { it.code < 32 || it.code == 127 }) {
            "API Key 格式不正确"
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(key.toByteArray(StandardCharsets.UTF_8))
        val packed = cipher.iv + encrypted
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREF_KEY, Base64.encodeToString(packed, Base64.NO_WRAP))
            .apply()
    }

    fun clearApiKey(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PREF_KEY).apply()
    }

    private fun readApiKey(context: Context): String {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(PREF_KEY, null) ?: return ""
        return try {
            val bytes = Base64.decode(packed, Base64.NO_WRAP)
            require(bytes.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    suspend fun search(context: Context, title: String): List<RemoteSubtitle> = withContext(Dispatchers.IO) {
        require(title.isNotBlank()) { "缺少视频标题" }
        val key = readApiKey(context)
        require(key.isNotBlank()) { "请先在字幕设置中填写 OpenSubtitles API Key" }

        fun parse(json: JSONObject): List<RemoteSubtitle> {
            val rows = json.optJSONArray("data") ?: JSONArray()
            return buildList {
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONObject(i) ?: continue
                    val attrs = row.optJSONObject("attributes") ?: continue
                    val files = attrs.optJSONArray("files") ?: JSONArray()
                    val file = files.optJSONObject(0) ?: continue
                    val id = file.optLong("file_id", -1L)
                    if (id <= 0) continue
                    val lang = attrs.optString("language").lowercase()
                    val details = attrs.optJSONObject("feature_details")
                    add(
                        RemoteSubtitle(
                            fileId = id,
                            language = lang,
                            languageName = when (lang) {
                                "zh-cn", "zh" -> "简体中文"
                                "zh-tw" -> "繁体中文"
                                "en" -> "English"
                                else -> lang
                            },
                            release = attrs.optString("release").ifBlank {
                                details?.optString("title").orEmpty()
                            },
                            format = file.optString("file_name").substringAfterLast('.', "srt"),
                            downloads = attrs.optInt("download_count"),
                            hearingImpaired = attrs.optBoolean("hearing_impaired"),
                        )
                    )
                }
            }
        }

        fun query(languages: String): String =
            "languages=" + encode(languages) + "&query=" + encode(title.trim().lowercase())

        // Search simplified Chinese first. Only broaden to traditional Chinese and
        // English when no simplified-Chinese result exists.
        val simplified = parse(request("$BASE/subtitles?${query("zh-cn")}", "GET", key, null))
        val results = if (simplified.isNotEmpty()) simplified else
            parse(request("$BASE/subtitles?${query("en,zh-tw")}", "GET", key, null))
        results.sortedWith(
            compareBy<RemoteSubtitle> {
                when (it.language) {
                    "zh-cn", "zh" -> 0
                    "zh-tw" -> 1
                    "en" -> 2
                    else -> 3
                }
            }.thenByDescending { it.downloads }
        )
    }

    suspend fun download(context: Context, fileId: Long): DownloadedSubtitle = withContext(Dispatchers.IO) {
        require(fileId > 0)
        val key = readApiKey(context)
        require(key.isNotBlank()) { "请先配置 OpenSubtitles API Key" }
        val body = JSONObject().put("file_id", fileId).put("sub_format", "srt").toString().toByteArray(StandardCharsets.UTF_8)
        val response = request("$BASE/download", "POST", key, body)
        val link = response.optString("link")
        val downloadUri = java.net.URI(link)
        require(downloadUri.scheme == "https" &&
            (downloadUri.host == "opensubtitles.com" || downloadUri.host?.endsWith(".opensubtitles.com") == true)) {
            "字幕下载地址不安全"
        }
        val name = response.optString("file_name").ifBlank { "subtitle.srt" }
        val connection = (URL(link).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            check(connection.responseCode in 200..299) { "字幕下载失败（HTTP ${connection.responseCode}）" }
            val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= 8 * 1024 * 1024) { "字幕文件超过 8 MB 限制" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            require(bytes.isNotEmpty()) { "字幕文件为空" }
            DownloadedSubtitle(name, bytes)
        } finally {
            connection.disconnect()
        }
    }

    private fun request(url: String, method: String, key: String, body: ByteArray?, retry: Int = 0): JSONObject {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15000
            readTimeout = 20000
            setRequestProperty("Api-Key", key)
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
            instanceFollowRedirects = true
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status == 429 && retry < 1) {
                connection.disconnect()
                Thread.sleep(2000)
                return request(url, method, key, body, retry + 1)
            }
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            check(status in 200..299) {
                when (status) {
                    401, 403 -> "OpenSubtitles API Key 无效或未获授权"
                    429 -> "字幕搜索过于频繁，请稍后再试"
                    else -> "OpenSubtitles 请求失败（HTTP $status）"
                }
            }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}
