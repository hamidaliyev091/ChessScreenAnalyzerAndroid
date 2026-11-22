package com.chessscreenanalyzer.android

import android.app.Application
import com.chessscreenanalyzer.android.di.AppContainer

class ChessAnalyzerApplication : Application() {
    val container: AppContainer by lazy { AppContainer.get(this) }

    override fun onCreate() {
        super.onCreate()
        container.ensureStateMachineRunning()
    }
}
