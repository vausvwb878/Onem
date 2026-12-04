package com.onetunnel.app.data

import com.onetunnel.app.model.LogEntry
import com.onetunnel.app.model.LogLevel
import com.onetunnel.app.model.TrafficStats
import com.onetunnel.app.model.TunnelStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

object TunnelStateRepository {
    private const val MAX_LOGS = 500
    private val logSeq = AtomicLong(1L)
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss", Locale.US)
    }

    private val _status = MutableStateFlow<TunnelStatus>(TunnelStatus.Disconnected)
    val status: StateFlow<TunnelStatus> = _status.asStateFlow()

    private val _stats = MutableStateFlow(TrafficStats())
    val stats: StateFlow<TrafficStats> = _stats.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _pingResults = MutableStateFlow<Map<String, Long?>>(emptyMap())
    val pingResults: StateFlow<Map<String, Long?>> = _pingResults.asStateFlow()

    private var lastTxBytes = 0L
    private var lastRxBytes = 0L
    private var lastSampleTimeMs = 0L

    fun updateStatus(newStatus: TunnelStatus) {
        _status.value = newStatus
        if (newStatus is TunnelStatus.Disconnected || newStatus is TunnelStatus.Error) {
            lastTxBytes = 0L
            lastRxBytes = 0L
            lastSampleTimeMs = 0L
            _stats.value = TrafficStats()
        }
    }

    fun updateStats(txBytes: Long, rxBytes: Long) {
        val now = System.currentTimeMillis()
        val elapsedMs = if (lastSampleTimeMs == 0L) 1000L else (now - lastSampleTimeMs).coerceAtLeast(250L)
        val txSpeed = if (lastSampleTimeMs == 0L) 0L else ((txBytes - lastTxBytes).coerceAtLeast(0L) * 1000L) / elapsedMs
        val rxSpeed = if (lastSampleTimeMs == 0L) 0L else ((rxBytes - lastRxBytes).coerceAtLeast(0L) * 1000L) / elapsedMs
        lastTxBytes = txBytes
        lastRxBytes = rxBytes
        lastSampleTimeMs = now
        _stats.value = TrafficStats(
            txBytes = txBytes,
            rxBytes = rxBytes,
            txBytesPerSec = txSpeed,
            rxBytesPerSec = rxSpeed
        )
    }

    fun appendLog(level: LogLevel, tag: String, message: String) {
        val ts = timeFormat.get()?.format(Date()) ?: "--:--:--"
        val entry = LogEntry(
            id = logSeq.getAndIncrement(),
            timestamp = ts,
            level = level,
            tag = tag,
            message = message
        )
        _logs.update { current ->
            val updated = current + entry
            if (updated.size > MAX_LOGS) updated.takeLast(MAX_LOGS) else updated
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    fun setPingResult(profileId: String, latencyMs: Long?) {
        _pingResults.update { it + (profileId to latencyMs) }
    }
}
