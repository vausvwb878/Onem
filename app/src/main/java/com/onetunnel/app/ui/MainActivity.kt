package com.onetunnel.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.snackbar.Snackbar
import com.onetunnel.app.OneTunnelApp
import com.onetunnel.app.R
import com.onetunnel.app.data.TunnelStateRepository
import com.onetunnel.app.databinding.ActivityMainBinding
import com.onetunnel.app.model.LogLevel
import com.onetunnel.app.model.TunnelStatus
import com.onetunnel.app.vpn.ServiceVpn
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()

    private var pendingProfileIdToConnect: String? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            startVpnService(pendingProfileIdToConnect)
        } else {
            Snackbar.make(binding.root, R.string.vpn_permission_denied, Snackbar.LENGTH_LONG).show()
            TunnelStateRepository.appendLog(LogLevel.WARN, "VPN", "Izin VPN tidak diberikan oleh pengguna")
        }
        pendingProfileIdToConnect = null
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Snackbar.make(binding.root, R.string.notif_permission_hint, Snackbar.LENGTH_SHORT).show()
        }
        proceedWithVpnPermissionCheck(pendingProfileIdToConnect)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        applyEdgeToEdgeInsets()
        setupBottomNavigation(savedInstanceState == null)
        observeThemeChanges()

        if (intent?.getBooleanExtra(EXTRA_AUTO_CONNECT, false) == true) {
            requestToggleVpn()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_CONNECT, false)) {
            requestToggleVpn()
        }
    }

    private fun applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainRoot) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.fragmentContainer.updatePadding(top = systemBars.top)
            binding.bottomNav.updatePadding(bottom = systemBars.bottom)
            insets
        }
    }

    private fun setupBottomNavigation(isInitialLaunch: Boolean) {
        binding.bottomNav.setOnItemSelectedListener { item ->
            val fragment: Fragment = when (item.itemId) {
                R.id.nav_home -> HomeFragment()
                R.id.nav_profiles -> ProfilesFragment()
                R.id.nav_logs -> LogsFragment()
                R.id.nav_settings -> SettingsFragment()
                else -> return@setOnItemSelectedListener false
            }
            supportFragmentManager.popBackStack(null, androidx.fragment.app.FragmentManager.POP_BACK_STACK_INCLUSIVE)
            supportFragmentManager.commit {
                replace(R.id.fragment_container, fragment)
            }
            true
        }

        supportFragmentManager.addOnBackStackChangedListener {
            val isEditing = supportFragmentManager.backStackEntryCount > 0
            binding.bottomNav.visibility = if (isEditing) View.GONE else View.VISIBLE
            binding.bottomNavDivider.visibility = if (isEditing) View.GONE else View.VISIBLE
        }

        if (isInitialLaunch) {
            binding.bottomNav.selectedItemId = R.id.nav_home
        }
    }

    private fun observeThemeChanges() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.settings.collect { settings ->
                    OneTunnelApp.applyTheme(settings.themeMode)
                }
            }
        }
    }

    fun openProfileEditor(profileId: String?) {
        supportFragmentManager.commit {
            replace(R.id.fragment_container, ProfileEditorFragment.newInstance(profileId))
            addToBackStack("profile_editor")
        }
    }

    fun navigateToProfilesTab() {
        binding.bottomNav.selectedItemId = R.id.nav_profiles
    }

    fun requestToggleVpn() {
        val status = TunnelStateRepository.status.value
        val isActive = status is TunnelStatus.Connected ||
            status is TunnelStatus.Connecting ||
            status is TunnelStatus.Reconnecting

        if (isActive) {
            val stopIntent = Intent(this, ServiceVpn::class.java).apply {
                action = ServiceVpn.ACTION_DISCONNECT
            }
            startService(stopIntent)
            return
        }

        val activeProfile = viewModel.activeProfile.value
        if (activeProfile == null) {
            Snackbar.make(binding.root, R.string.no_profile_selected, Snackbar.LENGTH_SHORT).show()
            navigateToProfilesTab()
            return
        }

        pendingProfileIdToConnect = activeProfile.id

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        proceedWithVpnPermissionCheck(activeProfile.id)
    }

    private fun proceedWithVpnPermissionCheck(profileId: String?) {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startVpnService(profileId)
            pendingProfileIdToConnect = null
        }
    }

    private fun startVpnService(profileId: String?) {
        val intent = Intent(this, ServiceVpn::class.java).apply {
            action = ServiceVpn.ACTION_CONNECT
            if (profileId != null) {
                putExtra(ServiceVpn.EXTRA_PROFILE_ID, profileId)
            }
        }
        ContextCompat.startForegroundService(this, intent)
    }

    companion object {
        const val EXTRA_AUTO_CONNECT = "extra_auto_connect"
    }
}
