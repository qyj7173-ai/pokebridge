package com.qyj.pokebridge.tile

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.qyj.pokebridge.R
import com.qyj.pokebridge.data.ConfigStore
import com.qyj.pokebridge.net.PokeClient
import com.qyj.pokebridge.ui.HapticEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class PokeTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var configStore: ConfigStore
    private lateinit var hapticEngine: HapticEngine

    private var dispatchJob: Job? = null
    private var resetJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        configStore = ConfigStore(this)
        hapticEngine = HapticEngine(this)
    }

    override fun onStartListening() {
        super.onStartListening()
        if (dispatchJob?.isActive != true) {
            renderIdleTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (dispatchJob?.isActive == true) return

        val config = configStore.load()
        resetJob?.cancel()
        hapticEngine.onKeyDown()
        updateTileUi(
            state = Tile.STATE_ACTIVE,
            label = getString(R.string.app_name),
            subtitle = "唤醒中 · ${config.selectedProject}"
        )

        dispatchJob = scope.launch {
            val resp = PokeClient.poke(config, force = false)
            when {
                resp.ok && resp.status == "skipped_duplicate" -> {
                    hapticEngine.onWarning()
                    updateTileUi(
                        state = Tile.STATE_INACTIVE,
                        label = getString(R.string.app_name),
                        subtitle = "已跳过重复"
                    )
                    Toast.makeText(
                        applicationContext,
                        "${config.selectedProject}: ${resp.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                resp.ok -> {
                    if (config.sendFileEnabled) {
                        configStore.saveSendFileEnabled(false)
                    }
                    hapticEngine.onSuccess()
                    updateTileUi(
                        state = Tile.STATE_ACTIVE,
                        label = getString(R.string.app_name),
                        subtitle = "已唤醒 · ${resp.elapsedMs}ms"
                    )
                    Toast.makeText(
                        applicationContext,
                        "${config.selectedProject}: ${resp.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                else -> {
                    hapticEngine.onError()
                    updateTileUi(
                        state = Tile.STATE_INACTIVE,
                        label = getString(R.string.app_name),
                        subtitle = "唤醒失败"
                    )
                    Toast.makeText(
                        applicationContext,
                        "唤醒失败: ${resp.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            resetJob = scope.launch {
                delay(2200L)
                renderIdleTile()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun renderIdleTile() {
        val config = configStore.load()
        updateTileUi(
            state = Tile.STATE_INACTIVE,
            label = getString(R.string.app_name),
            subtitle = config.selectedProject
        )
    }

    private fun updateTileUi(state: Int, label: String, subtitle: String) {
        val tile = qsTile ?: return
        tile.state = state
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.label = label
            tile.subtitle = subtitle
        } else {
            tile.label = if (subtitle.isNotBlank()) "$label · $subtitle" else label
        }
        tile.updateTile()
    }
}
