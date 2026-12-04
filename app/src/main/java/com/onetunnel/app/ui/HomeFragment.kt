package com.onetunnel.app.ui

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.onetunnel.app.R
import com.onetunnel.app.databinding.FragmentHomeBinding
import com.onetunnel.app.model.TunnelProfile
import com.onetunnel.app.model.TunnelStatus
import com.onetunnel.app.ui.view.ConnectOrbView
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel by activityViewModels()

    private var currentActiveProfile: TunnelProfile? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.btnConnectOrb.setOnClickListener {
            (activity as? MainActivity)?.requestToggleVpn()
        }

        binding.btnSwitchProfile.setOnClickListener {
            showQuickProfileSwitcher()
        }

        binding.btnPingActive.setOnClickListener {
            val profile = currentActiveProfile ?: return@setOnClickListener
            binding.btnPingActive.text = getString(R.string.ping_measuring)
            viewModel.pingProfile(profile)
        }

        observeState()
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.activeProfile.collect { profile ->
                        currentActiveProfile = profile
                        if (profile == null) {
                            binding.tvProfileName.setText(R.string.no_profile_selected)
                            binding.tvProfileMode.text = "—"
                            binding.tvProfileEndpoint.text = "-"
                            binding.btnPingActive.isEnabled = false
                        } else {
                            binding.tvProfileName.text = profile.name.ifBlank { profile.host }
                            binding.tvProfileMode.text = profile.mode.displayName
                            binding.tvProfileEndpoint.text = profile.endpointSummary()
                            binding.btnPingActive.isEnabled = true
                        }
                    }
                }

                launch {
                    viewModel.pingResults.collect { map ->
                        val profile = currentActiveProfile
                        if (profile != null && map.containsKey(profile.id)) {
                            val latency = map[profile.id]
                            binding.btnPingActive.text = if (latency != null) "${latency} ms" else "Timeout"
                        } else {
                            binding.btnPingActive.setText(R.string.ping_test)
                        }
                    }
                }

                launch {
                    viewModel.tunnelStatus.collect { status ->
                        renderStatus(status)
                    }
                }

                launch {
                    viewModel.trafficStats.collect { stats ->
                        binding.tvUploadSpeed.text = formatRate(stats.txBytesPerSec)
                        binding.tvDownloadSpeed.text = formatRate(stats.rxBytesPerSec)
                        binding.tvUploadTotal.text = "Total: ${formatBytes(stats.txBytes)}"
                        binding.tvDownloadTotal.text = "Total: ${formatBytes(stats.rxBytes)}"
                    }
                }

                launch {
                    while (isActive) {
                        val status = viewModel.tunnelStatus.value
                        if (status is TunnelStatus.Connected) {
                            val elapsedSec = ((System.currentTimeMillis() - status.connectedAtMs) / 1000L)
                                .coerceAtLeast(0L)
                            binding.tvTimer.text = formatDuration(elapsedSec)
                        } else if (status is TunnelStatus.Disconnected || status is TunnelStatus.Error) {
                            binding.tvTimer.text = "00:00:00"
                        }
                        delay(1000L)
                    }
                }
            }
        }
    }

    private fun renderStatus(status: TunnelStatus) {
        val ctx = requireContext()
        binding.cardErrorBanner.visibility = View.GONE

        when (status) {
            is TunnelStatus.Disconnected -> {
                binding.btnConnectOrb.setState(ConnectOrbView.OrbState.DISCONNECTED)
                binding.tvStatusBadge.setText(R.string.status_disconnected)
                binding.tvConnectHint.setText(R.string.tap_to_connect)
                setStatusDotColor(ContextCompat.getColor(ctx, R.color.ot_status_idle))
            }
            is TunnelStatus.Connecting -> {
                binding.btnConnectOrb.setState(ConnectOrbView.OrbState.CONNECTING)
                binding.tvStatusBadge.setText(R.string.status_connecting)
                binding.tvConnectHint.setText(R.string.tap_to_disconnect)
                setStatusDotColor(ContextCompat.getColor(ctx, R.color.ot_status_connecting))
            }
            is TunnelStatus.Reconnecting -> {
                binding.btnConnectOrb.setState(ConnectOrbView.OrbState.CONNECTING)
                binding.tvStatusBadge.setText(R.string.status_reconnecting)
                binding.tvConnectHint.setText(R.string.tap_to_disconnect)
                setStatusDotColor(ContextCompat.getColor(ctx, R.color.ot_status_connecting))
            }
            is TunnelStatus.Connected -> {
                binding.btnConnectOrb.setState(ConnectOrbView.OrbState.CONNECTED)
                binding.tvStatusBadge.setText(R.string.status_connected)
                binding.tvConnectHint.setText(R.string.tap_to_disconnect)
                setStatusDotColor(ContextCompat.getColor(ctx, R.color.ot_status_connected))
            }
            is TunnelStatus.Error -> {
                binding.btnConnectOrb.setState(ConnectOrbView.OrbState.ERROR)
                binding.tvStatusBadge.setText(R.string.status_error)
                binding.tvConnectHint.setText(R.string.tap_to_connect)
                setStatusDotColor(ContextCompat.getColor(ctx, R.color.ot_status_error))
                binding.cardErrorBanner.visibility = View.VISIBLE
                binding.tvErrorMessage.text = status.message
            }
        }
    }

    private fun setStatusDotColor(color: Int) {
        binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(color)
    }

    private fun showQuickProfileSwitcher() {
        val list = viewModel.profiles.value
        if (list.isEmpty()) {
            (activity as? MainActivity)?.navigateToProfilesTab()
            return
        }
        val names = list.map { "${it.name.ifBlank { it.host }} (${it.mode.displayName})" }.toTypedArray()
        val checkedIdx = list.indexOfFirst { it.id == currentActiveProfile?.id }.coerceAtLeast(0)
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.quick_switch_profile)
            .setSingleChoiceItems(names, checkedIdx) { dialog, which ->
                viewModel.selectActiveProfile(list[which].id)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun formatRate(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/s"

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
            else -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    private fun formatDuration(totalSec: Long): String {
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return String.format("%02d:%02d:%02d", h, m, s)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
