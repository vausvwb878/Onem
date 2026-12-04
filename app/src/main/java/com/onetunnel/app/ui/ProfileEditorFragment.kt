package com.onetunnel.app.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.onetunnel.app.R
import com.onetunnel.app.databinding.DialogAppPickerBinding
import com.onetunnel.app.databinding.FragmentProfileEditorBinding
import com.onetunnel.app.databinding.ItemAppPickerBinding
import com.onetunnel.app.model.AuthType
import com.onetunnel.app.model.PerAppMode
import com.onetunnel.app.model.TunnelMode
import com.onetunnel.app.model.TunnelProfile
import java.util.UUID

class ProfileEditorFragment : Fragment() {

    private var _binding: FragmentProfileEditorBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel by activityViewModels()

    private var editingProfileId: String? = null
    private var selectedMode: TunnelMode = TunnelMode.SSH_TLS
    private var selectedPerAppMode: PerAppMode = PerAppMode.ALL
    private val selectedPackages = linkedSetOf<String>()

    private val loadKeyFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val keyText = runCatching {
            requireContext().contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        if (!keyText.isNullOrBlank()) {
            binding.etPrivateKey.setText(keyText)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        editingProfileId = arguments?.getString(ARG_PROFILE_ID)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentProfileEditorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        setupDropdowns()
        setupAuthToggle()
        populateInitialValues()

        binding.btnLoadKeyFile.setOnClickListener {
            loadKeyFileLauncher.launch(arrayOf("text/plain", "application/x-pem-file", "*/*"))
        }

        binding.btnSelectApps.setOnClickListener {
            showPerAppPickerDialog()
        }

        binding.btnCancelEdit.setOnClickListener {
            parentFragmentManager.popBackStack()
        }

        binding.btnSaveProfile.setOnClickListener {
            saveAndClose()
        }
    }

    private fun setupDropdowns() {
        val modes = TunnelMode.entries
        val modeAdapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_dropdown_item_1line,
            modes.map { it.displayName }
        )
        binding.actvMode.setAdapter(modeAdapter)
        binding.actvMode.setOnItemClickListener { _, _, position, _ ->
            selectedMode = modes[position]
            if (binding.etPort.text.isNullOrBlank()) {
                binding.etPort.setText(selectedMode.defaultPort.toString())
            }
            updateModeFieldVisibility()
        }

        val perAppModes = PerAppMode.entries
        val perAppAdapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_dropdown_item_1line,
            perAppModes.map { it.displayName }
        )
        binding.actvPerAppMode.setAdapter(perAppAdapter)
        binding.actvPerAppMode.setOnItemClickListener { _, _, position, _ ->
            selectedPerAppMode = perAppModes[position]
            updatePerAppButtonState()
        }
    }

    private fun setupAuthToggle() {
        binding.toggleAuthType.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isKey = checkedId == R.id.btn_auth_key
            binding.tilPassword.visibility = if (isKey) View.GONE else View.VISIBLE
            binding.groupPrivateKey.visibility = if (isKey) View.VISIBLE else View.GONE
        }
    }

    private fun populateInitialValues() {
        val existing = editingProfileId?.let { id ->
            viewModel.profiles.value.firstOrNull { it.id == id }
        }

        if (existing != null) {
            binding.tvEditorTitle.setText(R.string.editor_title_edit)
            binding.etProfileName.setText(existing.name)
            selectedMode = existing.mode
            binding.actvMode.setText(existing.mode.displayName, false)
            binding.etHost.setText(existing.host)
            binding.etPort.setText(existing.port.toString())
            binding.etUsername.setText(existing.username)

            if (existing.authType == AuthType.PRIVATE_KEY) {
                binding.toggleAuthType.check(R.id.btn_auth_key)
                binding.etPrivateKey.setText(existing.privateKey)
                binding.etKeyPassphrase.setText(existing.keyPassphrase)
            } else {
                binding.toggleAuthType.check(R.id.btn_auth_password)
                binding.etPassword.setText(existing.password)
            }

            binding.etSni.setText(existing.sni)
            binding.etPayloadHost.setText(existing.payloadOrHost)
            binding.etWsPath.setText(existing.wsPath)
            binding.etCustomHeaders.setText(existing.customHeaders)
            binding.etProxyHost.setText(existing.proxyHost)
            binding.etProxyPort.setText(existing.proxyPort.toString())
            binding.etUdpgwPort.setText(existing.udpgwPort.toString())
            binding.etKeepalive.setText(existing.keepaliveIntervalSec.toString())
            binding.etDnsPrimary.setText(existing.dnsServer)
            binding.etDnsSecondary.setText(existing.secondaryDns)
            binding.switchCompression.isChecked = existing.compressionEnabled
            selectedPerAppMode = existing.perAppMode
            binding.actvPerAppMode.setText(existing.perAppMode.displayName, false)
            selectedPackages.clear()
            selectedPackages.addAll(existing.perAppPackages)
        } else {
            binding.tvEditorTitle.setText(R.string.editor_title_new)
            selectedMode = TunnelMode.SSH_TLS
            binding.actvMode.setText(selectedMode.displayName, false)
            binding.etPort.setText("443")
            binding.etWsPath.setText("/ssh")
            binding.etProxyPort.setText("8080")
            binding.etUdpgwPort.setText("7300")
            binding.etKeepalive.setText("25")
            binding.etDnsPrimary.setText("1.1.1.1")
            binding.etDnsSecondary.setText("8.8.8.8")
            selectedPerAppMode = PerAppMode.ALL
            binding.actvPerAppMode.setText(selectedPerAppMode.displayName, false)
        }

        updateModeFieldVisibility()
        updatePerAppButtonState()
    }

    private fun updateModeFieldVisibility() {
        when (selectedMode) {
            TunnelMode.SSH_TLS -> {
                binding.tilSni.visibility = View.VISIBLE
                binding.tilPayloadHost.visibility = View.GONE
                binding.tilWsPath.visibility = View.GONE
                binding.tilCustomHeaders.visibility = View.GONE
                binding.groupProxy.visibility = View.GONE
            }
            TunnelMode.SSH_PROXY_SNI -> {
                binding.tilSni.visibility = View.VISIBLE
                binding.tilPayloadHost.visibility = View.VISIBLE
                binding.tilPayloadHost.hint = "Payload HTTP (opsional, dukung [host_port][crlf])"
                binding.tilWsPath.visibility = View.GONE
                binding.tilCustomHeaders.visibility = View.GONE
                binding.groupProxy.visibility = View.VISIBLE
            }
            TunnelMode.SSH_SNI_SPOOF -> {
                binding.tilSni.visibility = View.VISIBLE
                binding.tilPayloadHost.visibility = View.VISIBLE
                binding.tilPayloadHost.hint = "Host Header / Payload Terpisah"
                binding.tilWsPath.visibility = View.GONE
                binding.tilCustomHeaders.visibility = View.VISIBLE
                binding.groupProxy.visibility = View.GONE
            }
            TunnelMode.SSH_WS -> {
                binding.tilSni.visibility = View.GONE
                binding.tilPayloadHost.visibility = View.VISIBLE
                binding.tilPayloadHost.hint = "Host Header / Payload WS"
                binding.tilWsPath.visibility = View.VISIBLE
                binding.tilCustomHeaders.visibility = View.VISIBLE
                binding.groupProxy.visibility = View.GONE
            }
            TunnelMode.SSH_WSS -> {
                binding.tilSni.visibility = View.VISIBLE
                binding.tilPayloadHost.visibility = View.VISIBLE
                binding.tilPayloadHost.hint = "Host Header WebSocket"
                binding.tilWsPath.visibility = View.VISIBLE
                binding.tilCustomHeaders.visibility = View.VISIBLE
                binding.groupProxy.visibility = View.GONE
            }
            TunnelMode.SSH_CF_WS -> {
                binding.tilSni.visibility = View.VISIBLE
                binding.tilPayloadHost.visibility = View.VISIBLE
                binding.tilPayloadHost.hint = "Cloudflare Host Header (terpisah dari SNI)"
                binding.tilWsPath.visibility = View.VISIBLE
                binding.tilCustomHeaders.visibility = View.VISIBLE
                binding.groupProxy.visibility = View.GONE
            }
        }
    }

    private fun updatePerAppButtonState() {
        binding.btnSelectApps.visibility =
            if (selectedPerAppMode == PerAppMode.ALL) View.GONE else View.VISIBLE
        binding.btnSelectApps.text = "${getString(R.string.select_apps)} (${selectedPackages.size})"
    }

    private fun showPerAppPickerDialog() {
        val pm = requireContext().packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            .map { resolveInfo ->
                val pkg = resolveInfo.activityInfo.packageName
                val label = resolveInfo.loadLabel(pm).toString()
                AppItem(label = label, packageName = pkg)
            }
            .distinctBy { it.packageName }
            .filter { it.packageName != requireContext().packageName }
            .sortedBy { it.label.lowercase() }

        val dialogBinding = DialogAppPickerBinding.inflate(layoutInflater)
        val tempSelected = selectedPackages.toMutableSet()
        val adapter = AppPickerAdapter(apps, tempSelected)
        dialogBinding.rvApps.layoutManager = LinearLayoutManager(requireContext())
        dialogBinding.rvApps.adapter = adapter

        dialogBinding.etSearchApps.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                adapter.filter(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.select_apps)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.save_profile) { _, _ ->
                selectedPackages.clear()
                selectedPackages.addAll(tempSelected)
                updatePerAppButtonState()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun saveAndClose() {
        val host = binding.etHost.text?.toString()?.trim().orEmpty()
        val username = binding.etUsername.text?.toString()?.trim().orEmpty()
        if (host.isBlank() || username.isBlank()) {
            Snackbar.make(binding.root, "Host SSH dan Username wajib diisi", Snackbar.LENGTH_SHORT).show()
            return
        }

        val authType = if (binding.toggleAuthType.checkedButtonId == R.id.btn_auth_key) {
            AuthType.PRIVATE_KEY
        } else {
            AuthType.PASSWORD
        }

        if (authType == AuthType.PRIVATE_KEY && binding.etPrivateKey.text.isNullOrBlank()) {
            Snackbar.make(binding.root, "Masukkan Private Key SSH", Snackbar.LENGTH_SHORT).show()
            return
        }

        val name = binding.etProfileName.text?.toString()?.trim().orEmpty().ifBlank { host }
        val port = binding.etPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535)
            ?: selectedMode.defaultPort
        val proxyPort = binding.etProxyPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535) ?: 8080
        val udpgwPort = binding.etUdpgwPort.text?.toString()?.toIntOrNull()?.coerceIn(1, 65535) ?: 7300
        val keepalive = binding.etKeepalive.text?.toString()?.toIntOrNull()?.coerceIn(0, 300) ?: 25

        val profile = TunnelProfile(
            id = editingProfileId ?: UUID.randomUUID().toString(),
            name = name,
            mode = selectedMode,
            host = host,
            port = port,
            username = username,
            authType = authType,
            password = binding.etPassword.text?.toString().orEmpty(),
            privateKey = binding.etPrivateKey.text?.toString().orEmpty(),
            keyPassphrase = binding.etKeyPassphrase.text?.toString().orEmpty(),
            sni = binding.etSni.text?.toString()?.trim().orEmpty(),
            payloadOrHost = binding.etPayloadHost.text?.toString()?.trim().orEmpty(),
            wsPath = binding.etWsPath.text?.toString()?.trim().orEmpty().ifBlank { "/ssh" },
            customHeaders = binding.etCustomHeaders.text?.toString()?.trim().orEmpty(),
            proxyHost = binding.etProxyHost.text?.toString()?.trim().orEmpty(),
            proxyPort = proxyPort,
            udpgwPort = udpgwPort,
            dnsServer = binding.etDnsPrimary.text?.toString()?.trim().orEmpty().ifBlank { "1.1.1.1" },
            secondaryDns = binding.etDnsSecondary.text?.toString()?.trim().orEmpty().ifBlank { "8.8.8.8" },
            keepaliveIntervalSec = keepalive,
            compressionEnabled = binding.switchCompression.isChecked,
            perAppMode = selectedPerAppMode,
            perAppPackages = selectedPackages.toList()
        )

        viewModel.saveProfile(profile)
        Snackbar.make(binding.root, R.string.profile_saved, Snackbar.LENGTH_SHORT).show()
        parentFragmentManager.popBackStack()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private data class AppItem(val label: String, val packageName: String)

    private class AppPickerAdapter(
        private val allItems: List<AppItem>,
        private val selected: MutableSet<String>
    ) : RecyclerView.Adapter<AppPickerAdapter.Holder>() {

        private var filtered: List<AppItem> = allItems

        fun filter(query: String) {
            val q = query.trim().lowercase()
            filtered = if (q.isEmpty()) allItems else {
                allItems.filter {
                    it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
                }
            }
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val binding = ItemAppPickerBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(binding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(filtered[position])
        }

        override fun getItemCount(): Int = filtered.size

        inner class Holder(private val b: ItemAppPickerBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(item: AppItem) {
                b.tvAppLabel.text = item.label
                b.tvAppPackage.text = item.packageName
                b.cbAppSelected.setOnCheckedChangeListener(null)
                b.cbAppSelected.isChecked = selected.contains(item.packageName)
                b.cbAppSelected.setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) selected.add(item.packageName) else selected.remove(item.packageName)
                }
                b.root.setOnClickListener { b.cbAppSelected.toggle() }
            }
        }
    }

    companion object {
        private const val ARG_PROFILE_ID = "arg_profile_id"

        fun newInstance(profileId: String?): ProfileEditorFragment {
            return ProfileEditorFragment().apply {
                arguments = bundleOf(ARG_PROFILE_ID to profileId)
            }
        }
    }
}
