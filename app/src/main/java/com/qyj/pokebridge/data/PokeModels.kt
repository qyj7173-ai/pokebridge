package com.qyj.pokebridge.data

enum class DispatchMode(val wireValue: String) {
    WORKSPACE("workspace"),
    LIGHTWEIGHT("lightweight"),
    QUICK("quick");

    companion object {
        fun fromWire(value: String?): DispatchMode =
            entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: WORKSPACE
    }
}

enum class PresetNode(
    val id: String,
    val label: String,
    val defaultAddress: String
) {
    XIAOXIN_AIR("xiaoxin", "Node A · 24h", "100.64.0.1:9527"),
    MAIN_5060TI("main_5060ti", "Node B · 主力机", "100.64.0.2:9527"),
    CUSTOM("custom", "自定义", "");

    companion object {
        fun fromId(id: String?): PresetNode =
            entries.firstOrNull { it.id == id } ?: XIAOXIN_AIR
    }
}

data class PokeConfig(
    val nodeId: String = PresetNode.XIAOXIN_AIR.id,
    val nodeAddress: String = PresetNode.XIAOXIN_AIR.defaultAddress,
    val customAddress: String = "",
    val token: String = "pokebridge-secret",
    val selectedProject: String = "NanoMaw",
    val customRelPath: String = "",
    val mailEnabled: Boolean = false,
    val sendFileEnabled: Boolean = false,
    val requestedFiles: String = "",
    val dispatchMode: DispatchMode = DispatchMode.WORKSPACE,
    val lastQuickPrompt: String = ""
) {
    fun baseUrl(): String {
        val raw = nodeAddress.trim().removeSuffix("/")
        if (raw.isEmpty()) return "http://100.64.0.1:9527"
        return if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "http://$raw"
    }

    fun resolvedTaskRelPath(): String {
        val custom = customRelPath.trim()
        if (custom.isNotEmpty()) return custom
        val proj = selectedProject.trim().ifEmpty { "NanoMaw" }
        return "Agent_Bridge/$proj/to_antigravity/current_task.md"
    }
}

data class ProjectItem(
    val name: String,
    val hasTask: Boolean,
    val fileAgeSec: Long,
    val sizeBytes: Long,
    val latestTaskFile: String = ""
)

data class HealthInfo(
    val online: Boolean,
    val rttMs: Long,
    val hostname: String = "",
    val bridgeRoot: String = "",
    val bridgeExists: Boolean = false,
    val dispatchMode: String = "gui_hotkey",
    val antigravityRunning: Boolean = false,
    val antigravityWindow: String = "",
    val projects: List<ProjectItem> = emptyList(),
    val armedMailProjects: List<String> = emptyList(),
    val supportsFileAttach: Boolean = false,
    val maxAttachMb: Int = 20,
    val errorMessage: String = ""
)

data class PreviewInfo(
    val ok: Boolean,
    val project: String,
    val filename: String = "",
    val title: String = "",
    val sha256: String = "",
    val sizeBytes: Long = 0,
    val fileAgeSec: Long = -1,
    val isGdocStub: Boolean = false,
    val alreadyCompleted: Boolean = false,
    val errorMessage: String = ""
)

data class SnapshotInfo(
    val ok: Boolean,
    val exists: Boolean = false,
    val sizeBytes: Long = 0,
    val fileAgeSec: Long = -1,
    val preview: String = "",
    val errorMessage: String = ""
)

data class PokeResponse(
    val ok: Boolean,
    val httpCode: Int,
    val status: String, // dispatched / clipboard_staged / skipped_duplicate / error
    val message: String,
    val requestId: String = "",
    val resolvedPath: String = "",
    val taskTitle: String = "",
    val fileHash: String = "",
    val fileAgeSec: Long = -1,
    val antigravityFocused: Boolean = false,
    val windowTitle: String = "",
    val dispatchType: String = "workspace",
    val elapsedMs: Long = 0
)
