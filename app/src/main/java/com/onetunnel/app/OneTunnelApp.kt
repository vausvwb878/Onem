package com.onetunnel.app

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.onetunnel.app.data.ProfileRepository
import com.onetunnel.app.model.ThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class OneTunnelApp : Application() {

    lateinit var profileRepository: ProfileRepository
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        profileRepository = ProfileRepository(this)

        // Default to Dark Navy until DataStore emits user preference
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)

        appScope.launch {
            val settings = profileRepository.settingsFlow.first()
            applyTheme(settings.themeMode)
        }
    }

    companion object {
        fun applyTheme(mode: ThemeMode) {
            val nightMode = when (mode) {
                ThemeMode.DARK_NAVY -> AppCompatDelegate.MODE_NIGHT_YES
                ThemeMode.LIGHT_CLASSIC -> AppCompatDelegate.MODE_NIGHT_NO
                ThemeMode.SYSTEM -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            AppCompatDelegate.setDefaultNightMode(nightMode)
        }
    }
}
