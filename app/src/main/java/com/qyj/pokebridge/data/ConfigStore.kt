package com.qyj.pokebridge.data

import android.content.Context
import android.content.SharedPreferences

class ConfigStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): PokeConfig {
        val nodeId = prefs.getString(KEY_NODE_ID, PresetNode.XIAOXIN_AIR.id)
            ?: PresetNode.XIAOXIN_AIR.id
        val preset = PresetNode.fromId(nodeId)
        val customAddr = prefs.getString(KEY_CUSTOM_ADDR, "") ?: ""
        val addr = prefs.getString(KEY_NODE_ADDR, null)?.takeIf { it.isNotBlank() }
            ?: if (preset == PresetNode.CUSTOM) customAddr else preset.defaultAddress
        val sendFile = prefs.getBoolean(KEY_SEND_FILE_ENABLED, false)
        val mailEnabled = prefs.getBoolean(KEY_MAIL_ENABLED, false) || sendFile
        return PokeConfig(
            nodeId = preset.id,
            nodeAddress = addr,
            customAddress = customAddr,
            token = prefs.getString(KEY_TOKEN, DEFAULT_TOKEN) ?: DEFAULT_TOKEN,
            selectedProject = prefs.getString(KEY_PROJECT, DEFAULT_PROJECT) ?: DEFAULT_PROJECT,
            customRelPath = prefs.getString(KEY_CUSTOM_REL_PATH, "") ?: "",
            mailEnabled = mailEnabled,
            sendFileEnabled = sendFile,
            dispatchMode = DispatchMode.fromWire(prefs.getString(KEY_DISPATCH_MODE, null)),
            lastQuickPrompt = prefs.getString(KEY_LAST_QUICK_PROMPT, "") ?: ""
        )
    }

    fun save(config: PokeConfig) {
        val effectiveMail = config.mailEnabled || config.sendFileEnabled
        prefs.edit()
            .putString(KEY_NODE_ID, config.nodeId)
            .putString(KEY_NODE_ADDR, config.nodeAddress)
            .putString(KEY_CUSTOM_ADDR, config.customAddress)
            .putString(KEY_TOKEN, config.token)
            .putString(KEY_PROJECT, config.selectedProject)
            .putString(KEY_CUSTOM_REL_PATH, config.customRelPath)
            .putBoolean(KEY_MAIL_ENABLED, effectiveMail)
            .putBoolean(KEY_SEND_FILE_ENABLED, config.sendFileEnabled)
            .putString(KEY_DISPATCH_MODE, config.dispatchMode.wireValue)
            .putString(KEY_LAST_QUICK_PROMPT, config.lastQuickPrompt)
            .apply()
    }

    fun saveLastQuickPrompt(prompt: String) {
        prefs.edit().putString(KEY_LAST_QUICK_PROMPT, prompt).apply()
    }

    fun isMailEnabled(): Boolean = prefs.getBoolean(KEY_MAIL_ENABLED, false) || isSendFileEnabled()

    fun saveMailEnabled(enabled: Boolean) {
        prefs.edit().apply {
            putBoolean(KEY_MAIL_ENABLED, enabled)
            if (!enabled) putBoolean(KEY_SEND_FILE_ENABLED, false)
        }.apply()
    }

    fun isSendFileEnabled(): Boolean = prefs.getBoolean(KEY_SEND_FILE_ENABLED, false)

    fun saveSendFileEnabled(enabled: Boolean) {
        prefs.edit().apply {
            putBoolean(KEY_SEND_FILE_ENABLED, enabled)
            if (enabled) putBoolean(KEY_MAIL_ENABLED, true)
        }.apply()
    }

    fun saveCachedProjects(names: List<String>) {
        if (names.isEmpty()) return
        prefs.edit().putString(KEY_CACHED_PROJECTS, names.joinToString(",")).apply()
    }

    fun loadCachedProjects(): List<String> {
        val raw = prefs.getString(KEY_CACHED_PROJECTS, null)
        if (raw.isNullOrBlank()) return listOf("NanoMaw", "PokeBridge")
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .ifEmpty { listOf("NanoMaw", "PokeBridge") }
    }

    companion object {
        private const val PREFS_NAME = "pokebridge_config_v3"
        private const val KEY_NODE_ID = "node_id"
        private const val KEY_NODE_ADDR = "node_address"
        private const val KEY_CUSTOM_ADDR = "custom_address"
        private const val KEY_TOKEN = "token"
        private const val KEY_PROJECT = "selected_project"
        private const val KEY_CUSTOM_REL_PATH = "custom_rel_path"
        private const val KEY_CACHED_PROJECTS = "cached_projects"
        private const val KEY_MAIL_ENABLED = "mail_enabled"
        private const val KEY_SEND_FILE_ENABLED = "send_file_enabled"
        private const val KEY_DISPATCH_MODE = "dispatch_mode"
        private const val KEY_LAST_QUICK_PROMPT = "last_quick_prompt"

        const val DEFAULT_TOKEN = "pokebridge-secret"
        const val DEFAULT_PROJECT = "NanoMaw"
    }
}
