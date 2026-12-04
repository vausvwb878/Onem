package com.onetunnel.app.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.onetunnel.app.R
import com.onetunnel.app.databinding.FragmentSettingsBinding
import com.onetunnel.app.model.ThemeMode
import kotlinx.coroutines.launch

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel by activityViewModels()

    private var isBindingState = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.rgTheme.setOnCheckedChangeListener { _, checkedId ->
            if (isBindingState) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.rb_theme_light -> ThemeMode.LIGHT_CLASSIC
                R.id.rb_theme_system -> ThemeMode.SYSTEM
                else -> ThemeMode.DARK_NAVY
            }
            viewModel.updateSettings { it.copy(themeMode = mode) }
        }

        binding.switchAutoReconnect.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingState) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(autoReconnect = isChecked) }
        }

        binding.switchForceDns.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingState) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(forceTunnelDns = isChecked) }
        }

        binding.switchBlockIpv6.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingState) return@setOnCheckedChangeListener
            viewModel.updateSettings { it.copy(blockIpv6Leak = isChecked) }
        }

        binding.etMtu.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveNumericInputs()
        }
        binding.etSocksPort.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveNumericInputs()
        }

        binding.btnOpenVpnSettings.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.settings.collect { settings ->
                    isBindingState = true
                    when (settings.themeMode) {
                        ThemeMode.DARK_NAVY -> binding.rgTheme.check(R.id.rb_theme_dark)
                        ThemeMode.LIGHT_CLASSIC -> binding.rgTheme.check(R.id.rb_theme_light)
                        ThemeMode.SYSTEM -> binding.rgTheme.check(R.id.rb_theme_system)
                    }
                    binding.switchAutoReconnect.isChecked = settings.autoReconnect
                    binding.switchForceDns.isChecked = settings.forceTunnelDns
                    binding.switchBlockIpv6.isChecked = settings.blockIpv6Leak
                    if (!binding.etMtu.hasFocus()) {
                        binding.etMtu.setText(settings.mtu.toString())
                    }
                    if (!binding.etSocksPort.hasFocus()) {
                        binding.etSocksPort.setText(settings.localSocksPort.toString())
                    }
                    isBindingState = false
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        saveNumericInputs()
    }

    private fun saveNumericInputs() {
        val b = _binding ?: return
        val mtu = b.etMtu.text?.toString()?.toIntOrNull()?.coerceIn(1280, 1500) ?: 1500
        val socksPort = b.etSocksPort.text?.toString()?.toIntOrNull()?.coerceIn(1024, 65535) ?: 10808
        viewModel.updateSettings {
            it.copy(mtu = mtu, localSocksPort = socksPort)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
