package com.chessscreenanalyzer.android.core.controller

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.ScreenRect
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import java.io.IOException

private val Context.chessAnalyzerDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "chess_screen_analyzer_prefs",
)

/**
 * Preferences DataStore persistence for [ChessConfig] and the saved [ScreenRect] board region.
 */
class PreferencesRepository(
    private val dataStore: DataStore<Preferences>,
    private val json: Json = defaultJson,
) {
    constructor(context: Context) : this(context.applicationContext.chessAnalyzerDataStore)

    val configFlow: Flow<ChessConfig> = dataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs ->
            decodeConfig(prefs[KEY_CONFIG_JSON])
        }

    val boardRegionFlow: Flow<ScreenRect?> = dataStore.data
        .catch { err ->
            if (err is IOException) emit(emptyPreferences()) else throw err
        }
        .map { prefs ->
            decodeRegion(prefs[KEY_BOARD_REGION_JSON])
        }

    suspend fun getConfig(): ChessConfig = configFlow.first()

    suspend fun saveConfig(config: ChessConfig): ChessConfig {
        val sanitized = config.sanitized()
        dataStore.edit { prefs ->
            prefs[KEY_CONFIG_JSON] = json.encodeToString(ChessConfig.serializer(), sanitized)
        }
        return sanitized
    }

    suspend fun updateConfig(transform: (ChessConfig) -> ChessConfig): ChessConfig {
        var result = ChessConfig()
        dataStore.edit { prefs ->
            val current = decodeConfig(prefs[KEY_CONFIG_JSON])
            val updated = transform(current).sanitized()
            result = updated
            prefs[KEY_CONFIG_JSON] = json.encodeToString(ChessConfig.serializer(), updated)
        }
        return result
    }

    suspend fun getBoardRegion(): ScreenRect? = boardRegionFlow.first()

    suspend fun saveBoardRegion(region: ScreenRect?) {
        dataStore.edit { prefs ->
            if (region == null || !region.isValid) {
                prefs.remove(KEY_BOARD_REGION_JSON)
            } else {
                prefs[KEY_BOARD_REGION_JSON] = json.encodeToString(ScreenRect.serializer(), region)
            }
        }
    }

    suspend fun clearBoardRegion() {
        saveBoardRegion(null)
    }

    private fun decodeConfig(raw: String?): ChessConfig {
        if (raw.isNullOrBlank()) return ChessConfig()
        return runCatching {
            json.decodeFromString(ChessConfig.serializer(), raw).sanitized()
        }.getOrDefault(ChessConfig())
    }

    private fun decodeRegion(raw: String?): ScreenRect? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            json.decodeFromString(ScreenRect.serializer(), raw).takeIf { it.isValid }
        }.getOrNull()
    }

    companion object {
        private val KEY_CONFIG_JSON = stringPreferencesKey("chess_config_json")
        private val KEY_BOARD_REGION_JSON = stringPreferencesKey("board_region_json")

        val defaultJson: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
