package com.chessscreenanalyzer.android.core.controller

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.chessscreenanalyzer.android.core.model.AppMode
import com.chessscreenanalyzer.android.core.model.AppThemeMode
import com.chessscreenanalyzer.android.core.model.BoardOrientation
import com.chessscreenanalyzer.android.core.model.ChessConfig
import com.chessscreenanalyzer.android.core.model.GestureStyle
import com.chessscreenanalyzer.android.core.model.PromotionProfile
import com.chessscreenanalyzer.android.core.model.ScreenRect
import com.chessscreenanalyzer.android.core.model.SpeedProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PreferencesRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        dsScope.cancel()
    }

    /** Avoids Windows NTFS `File.renameTo` contention across rapid multi-write tests on JVM. */
    private class InMemoryPreferencesDataStore(
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        private val mutex = Mutex()
        private val state = MutableStateFlow(initial)
        override val data: Flow<Preferences> = state

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock {
                val updated = transform(state.value)
                state.value = updated
                updated
            }
    }

    @Test
    fun `empty datastore emits defaults and null region`() = runTest {
        val file = File(tempFolder.newFolder(), "empty.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(scope = dsScope) { file }
        val repo = PreferencesRepository(ds)
        assertEquals(ChessConfig(), repo.getConfig())
        assertNull(repo.getBoardRegion())
    }

    @Test
    fun `config roundtrip persists to datastore file and sanitizes fields`() = runTest {
        val file = File(tempFolder.newFolder(), "roundtrip.preferences_pb")
        val ds = PreferenceDataStoreFactory.create(scope = dsScope) { file }
        val repo = PreferencesRepository(ds)

        val updated = repo.updateConfig {
            it.copy(
                threads = 99, // clamped to 16
                mode = AppMode.AUTOCLICK,
                orientation = BoardOrientation.BLACK_BOTTOM,
                gestureStyle = GestureStyle.DRAG,
                promotionProfile = PromotionProfile.CHESSCOM,
                autoQueen = true,
                fps = 5.0f,
                stabilityFrames = 3,
                confidenceThreshold = 0.72f,
            )
        }
        assertEquals(16, updated.threads)
        val reloaded = repo.getConfig()
        assertEquals(16, reloaded.threads)
        assertEquals(AppMode.AUTOCLICK, reloaded.mode)
        assertEquals(BoardOrientation.BLACK_BOTTOM, reloaded.orientation)
        assertEquals(GestureStyle.DRAG, reloaded.gestureStyle)
        assertEquals(PromotionProfile.CHESSCOM, reloaded.promotionProfile)
        assertEquals(true, reloaded.autoQueen)
        assertEquals(5.0f, reloaded.fps, 1e-4f)
        assertEquals(3, reloaded.stabilityFrames)
        assertEquals(0.72f, reloaded.confidenceThreshold, 1e-4f)
    }

    @Test
    fun `board region save and clear works and rejects invalid rects`() = runTest {
        val repo = PreferencesRepository(InMemoryPreferencesDataStore())
        val rect = ScreenRect(100, 220, 880, 880)
        repo.saveBoardRegion(rect)
        assertEquals(rect, repo.getBoardRegion())

        repo.saveBoardRegion(ScreenRect(0, 0, 0, 100))
        assertNull(repo.getBoardRegion())

        repo.saveBoardRegion(rect)
        assertEquals(rect, repo.getBoardRegion())

        repo.clearBoardRegion()
        assertNull(repo.getBoardRegion())
    }

    @Test
    fun `corrupt json falls back gracefully to default config`() = runTest {
        val ds = InMemoryPreferencesDataStore()
        ds.edit {
            it[stringPreferencesKey("chess_config_json")] = "{not valid json"
            it[stringPreferencesKey("board_region_json")] = "bad"
        }
        val repo = PreferencesRepository(ds)
        assertEquals(ChessConfig(), repo.getConfig())
        assertNull(repo.getBoardRegion())
    }

    @Test
    fun `speedProfile persists across FAST NORMAL AUTO_CLOCK and legacy json defaults to AUTO_CLOCK`() = runTest {
        val ds = InMemoryPreferencesDataStore()
        val repo = PreferencesRepository(ds)

        ds.edit {
            it[stringPreferencesKey("chess_config_json")] = """{"threads":4,"mode":"autoclick"}"""
        }
        assertEquals(SpeedProfile.AUTO_CLOCK, repo.getConfig().speedProfile)

        repo.updateConfig { it.copy(speedProfile = SpeedProfile.FAST) }
        assertEquals(SpeedProfile.FAST, repo.getConfig().speedProfile)

        repo.updateConfig { it.copy(speedProfile = SpeedProfile.NORMAL) }
        assertEquals(SpeedProfile.NORMAL, repo.getConfig().speedProfile)

        repo.updateConfig { it.copy(speedProfile = SpeedProfile.AUTO_CLOCK) }
        assertEquals(SpeedProfile.AUTO_CLOCK, repo.getConfig().speedProfile)
    }

    @Test
    fun `themeMode defaults to LIGHT, persists across SYSTEM LIGHT DARK, and legacy json defaults to LIGHT`() = runTest {
        val ds = InMemoryPreferencesDataStore()
        val repo = PreferencesRepository(ds)

        assertEquals(AppThemeMode.LIGHT, repo.getConfig().themeMode)

        ds.edit {
            it[stringPreferencesKey("chess_config_json")] = """{"threads":2,"mode":"overlay"}"""
        }
        assertEquals(AppThemeMode.LIGHT, repo.getConfig().themeMode)

        repo.updateConfig { it.copy(themeMode = AppThemeMode.DARK) }
        assertEquals(AppThemeMode.DARK, repo.getConfig().themeMode)

        repo.updateConfig { it.copy(themeMode = AppThemeMode.SYSTEM) }
        assertEquals(AppThemeMode.SYSTEM, repo.getConfig().themeMode)

        repo.updateConfig { it.copy(themeMode = AppThemeMode.LIGHT) }
        assertEquals(AppThemeMode.LIGHT, repo.getConfig().themeMode)
    }
}
