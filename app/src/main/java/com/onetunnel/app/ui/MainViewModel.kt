package com.onetunnel.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.onetunnel.app.OneTunnelApp
import com.onetunnel.app.data.TunnelStateRepository
import com.onetunnel.app.model.AppSettings
import com.onetunnel.app.model.LogEntry
import com.onetunnel.app.model.LogLevel
import com.onetunnel.app.model.TrafficStats
import com.onetunnel.app.model.TunnelProfile
import com.onetunnel.app.model.TunnelStatus
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = (application as OneTunnelApp).profileRepository

    val profiles: StateFlow<List<TunnelProfile>> = repo.profilesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeProfileId: StateFlow<String?> = repo.activeProfileIdFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val activeProfile: StateFlow<TunnelProfile?> = combine(profiles, activeProfileId) { list, id ->
        list.firstOrNull { it.id == id } ?: list.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val settings: StateFlow<AppSettings> = repo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    val tunnelStatus: StateFlow<TunnelStatus> = TunnelStateRepository.status
    val trafficStats: StateFlow<TrafficStats> = TunnelStateRepository.stats
    val logs: StateFlow<List<LogEntry>> = TunnelStateRepository.logs
    val pingResults: StateFlow<Map<String, Long?>> = TunnelStateRepository.pingResults

    fun selectActiveProfile(profileId: String) {
        viewModelScope.launch {
            repo.setActiveProfile(profileId)
        }
    }

    fun saveProfile(profile: TunnelProfile) {
        viewModelScope.launch {
            repo.upsertProfile(profile)
            TunnelStateRepository.appendLog(LogLevel.INFO, "Profil", "Profil '${profile.name}' disimpan")
        }
    }

    fun deleteProfile(profileId: String) {
        viewModelScope.launch {
            repo.deleteProfile(profileId)
        }
    }

    fun duplicateProfile(profileId: String) {
        viewModelScope.launch {
            repo.duplicateProfile(profileId)
        }
    }

    fun pingProfile(profile: TunnelProfile) {
        viewModelScope.launch {
            val latency = repo.pingProfile(profile)
            TunnelStateRepository.setPingResult(profile.id, latency)
            val label = profile.name.ifBlank { profile.host }
            if (latency != null) {
                TunnelStateRepository.appendLog(LogLevel.INFO, "Ping", "$label → ${latency} ms")
            } else {
                TunnelStateRepository.appendLog(LogLevel.WARN, "Ping", "$label → Timeout / Gagal")
            }
        }
    }

    suspend fun exportProfilesJson(): String = repo.exportProfilesJson()

    suspend fun importProfiles(rawText: String): Int = repo.importProfilesFromText(rawText)

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            repo.updateSettings(transform)
        }
    }

    fun clearLogs() {
        TunnelStateRepository.clearLogs()
    }
}
