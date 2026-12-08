package com.qyj.pokebridge.net

import com.qyj.pokebridge.data.DispatchMode
import com.qyj.pokebridge.data.HealthInfo
import com.qyj.pokebridge.data.PokeConfig
import com.qyj.pokebridge.data.PokeResponse
import com.qyj.pokebridge.data.PreviewInfo
import com.qyj.pokebridge.data.ProjectItem
import com.qyj.pokebridge.data.SnapshotInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

object PokeClient {

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3500, TimeUnit.MILLISECONDS)
        .readTimeout(9000, TimeUnit.MILLISECONDS)
        .writeTimeout(5000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun health(config: PokeConfig): HealthInfo = withContext(Dispatchers.IO) {
        val url = "${config.baseUrl()}/health"
        val startNs = System.nanoTime()
        try {
            val req = Request.Builder()
                .url(url)
                .header("X-Poke-Token", config.token)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext HealthInfo(
                        online = false,
                        rttMs = rttMs,
                        errorMessage = diagnoseHttpError(resp.code, bodyStr)
                    )
                }
                val json = JSONObject(bodyStr)
                val projectsArr = json.optJSONArray("projects")
                val projects = buildList {
                    if (projectsArr != null) {
                        for (i in 0 until projectsArr.length()) {
                            val obj = projectsArr.optJSONObject(i) ?: continue
                            add(
                                ProjectItem(
                                    name = obj.optString("name"),
                                    hasTask = obj.optBoolean("has_task", false),
                                    fileAgeSec = obj.optLong("file_age_sec", -1),
                                    sizeBytes = obj.optLong("size_bytes", 0),
                                    latestTaskFile = obj.optString("latest_task_file", "")
                                )
                            )
                        }
                    }
                }
                val armedArr = json.optJSONArray("armed_mail_projects")
                val armedProjects = buildList {
                    if (armedArr != null) {
                        for (i in 0 until armedArr.length()) {
                            val name = armedArr.optString(i).trim()
                            if (name.isNotEmpty()) add(name)
                        }
                    }
                }
                HealthInfo(
                    online = true,
                    rttMs = rttMs,
                    hostname = json.optString("hostname"),
                    bridgeRoot = json.optString("bridge_root"),
                    bridgeExists = json.optBoolean("bridge_exists", false),
                    dispatchMode = json.optString("dispatch_mode", "gui_hotkey"),
                    antigravityRunning = json.optBoolean("antigravity_running", false),
                    antigravityWindow = json.optString("antigravity_window"),
                    projects = projects,
                    armedMailProjects = armedProjects,
                    supportsFileAttach = json.optBoolean("supports_file_attach", false),
                    maxAttachMb = json.optInt("max_attach_mb", 20)
                )
            }
        } catch (e: Exception) {
            HealthInfo(
                online = false,
                rttMs = 0,
                errorMessage = diagnoseException(e)
            )
        }
    }

    suspend fun preview(config: PokeConfig, project: String): PreviewInfo = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(project, "UTF-8")
        val url = "${config.baseUrl()}/preview?project=$encoded"
        try {
            val req = Request.Builder()
                .url(url)
                .header("X-Poke-Token", config.token)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext PreviewInfo(
                        ok = false,
                        project = project,
                        errorMessage = diagnoseHttpError(resp.code, bodyStr)
                    )
                }
                val json = JSONObject(bodyStr)
                PreviewInfo(
                    ok = true,
                    project = json.optString("project", project),
                    filename = json.optString("filename", ""),
                    title = json.optString("title", "未命名施工单"),
                    sha256 = json.optString("sha256", "--------"),
                    sizeBytes = json.optLong("size_bytes", 0),
                    fileAgeSec = json.optLong("file_age_sec", -1),
                    isGdocStub = json.optBoolean("is_gdoc_stub", false),
                    alreadyCompleted = json.optBoolean("already_completed", false)
                )
            }
        } catch (e: Exception) {
            PreviewInfo(
                ok = false,
                project = project,
                errorMessage = diagnoseException(e)
            )
        }
    }

    suspend fun snapshot(config: PokeConfig, project: String): SnapshotInfo = withContext(Dispatchers.IO) {
        val encoded = URLEncoder.encode(project, "UTF-8")
        val url = "${config.baseUrl()}/snapshot?project=$encoded"
        try {
            val req = Request.Builder()
                .url(url)
                .header("X-Poke-Token", config.token)
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext SnapshotInfo(
                        ok = false,
                        errorMessage = diagnoseHttpError(resp.code, bodyStr)
                    )
                }
                val json = JSONObject(bodyStr)
                SnapshotInfo(
                    ok = true,
                    exists = json.optBoolean("exists", false),
                    sizeBytes = json.optLong("size_bytes", 0),
                    fileAgeSec = json.optLong("file_age_sec", -1),
                    preview = json.optString("preview", "")
                )
            }
        } catch (e: Exception) {
            SnapshotInfo(
                ok = false,
                errorMessage = diagnoseException(e)
            )
        }
    }

    suspend fun poke(config: PokeConfig, force: Boolean = false): PokeResponse = withContext(Dispatchers.IO) {
        val url = "${config.baseUrl()}/poke"
        val isNewChat = config.dispatchMode != DispatchMode.WORKSPACE
        val effectiveProject = if (config.dispatchMode == DispatchMode.LIGHTWEIGHT) {
            "General"
        } else {
            config.selectedProject
        }
        val payload = JSONObject().apply {
            put("project", effectiveProject)
            put("dispatch_type", config.dispatchMode.wireValue)
            put("quick_prompt", config.lastQuickPrompt.trim())
            put("new_chat", isNewChat)
            put("task_rel_path", if (config.dispatchMode == DispatchMode.WORKSPACE) config.resolvedTaskRelPath() else "")
            put("force", force)
            put("mail_enabled", config.mailEnabled || config.sendFileEnabled)
            put("send_file", config.sendFileEnabled)
            put("requested_files", if (config.sendFileEnabled) config.requestedFiles.trim() else "")
            put("dual_pool", true)
            put("timestamp", System.currentTimeMillis())
        }
        val startNs = System.nanoTime()
        try {
            val req = Request.Builder()
                .url(url)
                .header("X-Poke-Token", config.token)
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                val elapsed = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
                val bodyStr = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                if (!resp.isSuccessful) {
                    val serverMsg = json?.optString("message").orEmpty().ifEmpty {
                        diagnoseHttpError(resp.code, bodyStr)
                    }
                    return@withContext PokeResponse(
                        ok = false,
                        httpCode = resp.code,
                        status = "error",
                        message = serverMsg,
                        elapsedMs = elapsed
                    )
                }
                val status = json?.optString("status", "dispatched") ?: "dispatched"
                PokeResponse(
                    ok = true,
                    httpCode = resp.code,
                    status = status,
                    message = json?.optString("message", "已唤醒") ?: "已唤醒",
                    requestId = json?.optString("request_id", "") ?: "",
                    resolvedPath = json?.optString("resolved_path", "") ?: "",
                    taskTitle = json?.optString("task_title", "") ?: "",
                    fileHash = json?.optString("file_hash", "") ?: "",
                    fileAgeSec = json?.optLong("file_age_sec", -1) ?: -1,
                    antigravityFocused = json?.optBoolean("antigravity_focused", false) ?: false,
                    windowTitle = json?.optString("window_title", "") ?: "",
                    dispatchType = json?.optString("dispatch_type", config.dispatchMode.wireValue)
                        ?: config.dispatchMode.wireValue,
                    elapsedMs = json?.optLong("elapsed_ms", elapsed) ?: elapsed
                )
            }
        } catch (e: Exception) {
            val elapsed = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            PokeResponse(
                ok = false,
                httpCode = 0,
                status = "error",
                message = diagnoseException(e),
                elapsedMs = elapsed
            )
        }
    }

    suspend fun syncMailState(
        config: PokeConfig,
        project: String,
        enabled: Boolean,
        sendFile: Boolean = config.sendFileEnabled
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val url = "${config.baseUrl()}/mail_state"
        val payload = JSONObject().apply {
            put("project", project)
            put("mail_enabled", enabled)
            put("send_file", if (enabled) sendFile else false)
        }
        try {
            val req = Request.Builder()
                .url(url)
                .header("X-Poke-Token", config.token)
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                if (!resp.isSuccessful) {
                    return@withContext false to (json?.optString("message").orEmpty().ifEmpty {
                        diagnoseHttpError(resp.code, bodyStr)
                    })
                }
                true to (json?.optString("message").orEmpty().ifEmpty {
                    if (enabled) "邮件布防已同步开启" else "邮件布防已同步关闭"
                })
            }
        } catch (e: Exception) {
            false to diagnoseException(e)
        }
    }

    private fun diagnoseHttpError(code: Int, bodyStr: String): String {
        val serverMsg = runCatching { JSONObject(bodyStr).optString("message") }.getOrNull().orEmpty()
        if (serverMsg.isNotEmpty()) return "HTTP $code · $serverMsg"
        return when (code) {
            401 -> "401 鉴权口令错误 (请核对 X-Poke-Token)"
            404 -> "404 未找到施工单 (等待云盘同步)"
            422 -> "422 检测到 .gdoc 存根文件，无法直接执行"
            else -> "HTTP $code 服务端异常"
        }
    }

    private fun diagnoseException(e: Exception): String {
        return when (e) {
            is ConnectException -> "连接被拒绝 (目标未启动监听或防火墙未放行)"
            is SocketTimeoutException -> "连接超时 (请确认 Tailscale 组网或节点在线)"
            is UnknownHostException -> "节点地址无法解析"
            is IOException -> "网络 I/O 异常: ${e.message ?: "未知"}"
            else -> e.message ?: "请求失败"
        }
    }
}
