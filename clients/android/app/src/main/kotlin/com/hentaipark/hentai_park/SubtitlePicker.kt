package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import android.net.Uri
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SubtitlePicker(
    title: String,
    dismiss: () -> Unit,
    onLoaded: (Uri) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var apiKey by remember { mutableStateOf("") }
    var hasKey by remember { mutableStateOf(OpenSubtitles.hasApiKey(context)) }
    var results by remember { mutableStateOf(emptyList<RemoteSubtitle>()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selectedName by remember { mutableStateOf<String?>(null) }
    var originalFile by remember { mutableStateOf<File?>(null) }
    var translatedFile by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(hasKey, title) {
        if (hasKey && title.isNotBlank() && results.isEmpty()) {
            busy = true
            error = null
            try { results = OpenSubtitles.search(context, title) }
            catch (e: Exception) { error = e.message ?: "字幕搜索失败" }
            finally { busy = false }
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("智能字幕") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!hasKey) {
                    Text("填写 OpenSubtitles.com API Key。密钥使用 Android Keystore 加密保存在本机。")
                    OutlinedTextField(
                        value = apiKey, onValueChange = { apiKey = it },
                        label = { Text("API Key") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(enabled = apiKey.isNotBlank(), onClick = {
                        try {
                            OpenSubtitles.saveApiKey(context, apiKey)
                            apiKey = ""
                            hasKey = true
                            error = null
                        } catch (e: Exception) { error = e.message ?: "密钥保存失败" }
                    }) { Text("安全保存密钥") }
                } else {
                    Text("搜索：$title")
                    TextButton(enabled = !busy, onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            try { results = OpenSubtitles.search(context, title) }
                            catch (e: Exception) { error = e.message ?: "字幕搜索失败" }
                            finally { busy = false }
                        }
                    }) { Text("自动搜索字幕") }
                    if (results.isNotEmpty()) {
                        LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(results) { item ->
                                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                    Text("${item.languageName} · ${item.release.ifBlank { item.format }}",
                                        style = MaterialTheme.typography.bodyMedium)
                                    Text("下载量：${item.downloads}", style = MaterialTheme.typography.bodySmall)
                                    TextButton(enabled = !busy, onClick = {
                                        busy = true
                                        scope.launch {
                                            try {
                                                val data = OpenSubtitles.download(context, item.fileId)
                                                val ext = data.fileName.substringAfterLast('.', "srt")
                                                    .lowercase().takeIf { it in setOf("srt", "vtt", "ass", "ssa") } ?: "srt"
                                                val file = File(context.cacheDir, "subtitle_original_${item.fileId}.$ext")
                                                withContext(Dispatchers.IO) { file.writeBytes(data.bytes) }
                                                originalFile = file
                                                translatedFile = null
                                                selectedName = data.fileName
                                                onLoaded(Uri.fromFile(file))
                                            } catch (e: Exception) { error = e.message ?: "字幕下载失败" }
                                            finally { busy = false }
                                        }
                                    }) { Text("选择并加载") }
                                }
                            }
                        }
                    }
                }
                if (selected != null) {
                    Text("已加载：${selected!!.fileName}")
                    TextButton(enabled = !busy && originalFile != null && (originalFile?.extension?.lowercase()?.let { it == "srt" || it == "vtt" } == true), onClick = {
                        busy = true
                        scope.launch {
                            try {
                                val source = withContext(Dispatchers.IO) { originalFile!!.readText(Charsets.UTF_8) }
                                val converted = translateSubtitleText(context, source)
                                val target = File(context.cacheDir, "${originalFile!!.nameWithoutExtension}_zh.${originalFile!!.extension.lowercase()}")
                                withContext(Dispatchers.IO) { target.writeText(converted, Charsets.UTF_8) }
                                translatedFile = target
                                onLoaded(Uri.fromFile(target))
                            } catch (e: Exception) { error = e.message ?: "字幕翻译失败" }
                            finally { busy = false }
                        }
                    }) { Text("一键翻译成简体中文") }
                    translatedFile?.let {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = { originalFile?.let { f -> onLoaded(Uri.fromFile(f)) } }) { Text("原文") }
                            TextButton(onClick = { onLoaded(Uri.fromFile(it)) }) { Text("简体中文译文") }
                        }
                    }
                }
                if (busy) CircularProgressIndicator()
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("完成") } },
        dismissButton = {
            if (hasKey) TextButton(onClick = {
                OpenSubtitles.clearApiKey(context)
                hasKey = false
                results = emptyList()
            }) { Text("清除密钥") }
        }
    )
}

/** Translate cue text only; SRT sequence numbers and timestamps remain untouched. */
private suspend fun translateSubtitleText(context: android.content.Context, input: String): String {
    val normalized = input.replace("\r\n", "\n").replace('\r', '\n')
    val blocks = normalized.split(Regex("\n\\s*\n"))
    val output = ArrayList<String>(blocks.size)
    for (block in blocks) {
        val lines = block.split('\n')
        val timing = lines.indexOfFirst { it.contains("-->") }
        if (timing < 0 || timing == lines.lastIndex) {
            output += block
            continue
        }
        val prefix = lines.take(timing + 1)
        val text = lines.drop(timing + 1).joinToString("\n").trim()
        if (text.isBlank()) output += block
        else output += (prefix + translate(context, text, "zh-CN")).joinToString("\n")
    }
    return output.joinToString("\n\n")
}
