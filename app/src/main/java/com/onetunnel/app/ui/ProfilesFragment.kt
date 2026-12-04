package com.onetunnel.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.onetunnel.app.R
import com.onetunnel.app.databinding.FragmentProfilesBinding
import com.onetunnel.app.databinding.ItemProfileBinding
import com.onetunnel.app.model.TunnelProfile
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class ProfilesFragment : Fragment() {

    private var _binding: FragmentProfilesBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel by activityViewModels()

    private val openJsonFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch {
            val content = runCatching {
                requireContext().contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
            if (!content.isNullOrBlank()) {
                handleImportText(content)
            }
        }
    }

    private val createJsonFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        viewLifecycleOwner.lifecycleScope.launch {
            val json = viewModel.exportProfilesJson()
            runCatching {
                requireContext().contentResolver.openOutputStream(uri)?.bufferedWriter()?.use {
                    it.write(json)
                }
            }.onSuccess {
                Snackbar.make(binding.root, "Profil diekspor ke file", Snackbar.LENGTH_SHORT).show()
            }
        }
    }

    private lateinit var adapter: ProfileAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentProfilesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = ProfileAdapter(
            onSelect = { viewModel.selectActiveProfile(it.id) },
            onPing = { viewModel.pingProfile(it) },
            onDuplicate = {
                viewModel.duplicateProfile(it.id)
                Snackbar.make(binding.root, R.string.profile_duplicated, Snackbar.LENGTH_SHORT).show()
            },
            onEdit = { (activity as? MainActivity)?.openProfileEditor(it.id) },
            onDelete = { profile ->
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle("Hapus Profil?")
                    .setMessage("Hapus '${profile.name.ifBlank { profile.host }}'?")
                    .setPositiveButton("Hapus") { _, _ ->
                        viewModel.deleteProfile(profile.id)
                        Snackbar.make(binding.root, R.string.profile_deleted, Snackbar.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        )

        binding.rvProfiles.layoutManager = LinearLayoutManager(requireContext())
        binding.rvProfiles.adapter = adapter

        binding.fabAddProfile.setOnClickListener {
            (activity as? MainActivity)?.openProfileEditor(null)
        }

        binding.btnImportProfiles.setOnClickListener { showImportOptions() }
        binding.btnExportProfiles.setOnClickListener { showExportOptions() }

        observeProfiles()
    }

    private fun observeProfiles() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    viewModel.profiles,
                    viewModel.activeProfileId,
                    viewModel.pingResults
                ) { list, activeId, pings ->
                    Triple(list, activeId ?: list.firstOrNull()?.id, pings)
                }.collect { (list, activeId, pings) ->
                    binding.tvProfilesEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    adapter.submitList(list.map { ProfileRow(it, it.id == activeId, pings[it.id], pings.containsKey(it.id)) })
                }
            }
        }
    }

    private fun showImportOptions() {
        val options = arrayOf(getString(R.string.import_clipboard), getString(R.string.import_file))
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.import_profile)
            .setItems(options) { _, which ->
                if (which == 0) {
                    val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                    if (text.isNullOrBlank()) {
                        Snackbar.make(binding.root, "Clipboard kosong", Snackbar.LENGTH_SHORT).show()
                    } else {
                        viewLifecycleOwner.lifecycleScope.launch { handleImportText(text) }
                    }
                } else {
                    openJsonFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                }
            }
            .show()
    }

    private fun showExportOptions() {
        val options = arrayOf(getString(R.string.export_clipboard), getString(R.string.export_file))
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.export_all)
            .setItems(options) { _, which ->
                if (which == 0) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        val json = viewModel.exportProfilesJson()
                        val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("One Tunnel Profiles", json))
                        Snackbar.make(binding.root, "JSON disalin ke clipboard", Snackbar.LENGTH_SHORT).show()
                    }
                } else {
                    createJsonFileLauncher.launch("onetunnel-profiles.json")
                }
            }
            .show()
    }

    private suspend fun handleImportText(rawText: String) {
        val count = runCatching { viewModel.importProfiles(rawText) }.getOrDefault(0)
        val msg = if (count > 0) "$count profil berhasil diimpor" else "Format JSON profil tidak valid"
        Snackbar.make(binding.root, msg, Snackbar.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private data class ProfileRow(
        val profile: TunnelProfile,
        val isActive: Boolean,
        val pingMs: Long?,
        val hasPingResult: Boolean
    )

    private class ProfileAdapter(
        private val onSelect: (TunnelProfile) -> Unit,
        private val onPing: (TunnelProfile) -> Unit,
        private val onDuplicate: (TunnelProfile) -> Unit,
        private val onEdit: (TunnelProfile) -> Unit,
        private val onDelete: (TunnelProfile) -> Unit
    ) : ListAdapter<ProfileRow, ProfileAdapter.Holder>(Diff) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val binding = ItemProfileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(binding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(getItem(position))
        }

        inner class Holder(private val b: ItemProfileBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(row: ProfileRow) {
                val p = row.profile
                val ctx = b.root.context
                b.tvItemName.text = p.name.ifBlank { p.host }
                b.tvItemMode.text = p.mode.displayName
                b.tvItemEndpoint.text = p.endpointSummary()
                b.tvItemActiveBadge.visibility = if (row.isActive) View.VISIBLE else View.GONE

                b.cardProfileItem.strokeColor = ContextCompat.getColor(
                    ctx,
                    if (row.isActive) R.color.ot_gold else R.color.ot_surface_stroke
                )
                b.cardProfileItem.strokeWidth = if (row.isActive) 3 else 2

                b.tvItemPing.text = when {
                    !row.hasPingResult -> "-- ms"
                    row.pingMs != null -> "${row.pingMs} ms"
                    else -> "Timeout"
                }

                b.cardProfileItem.setOnClickListener { onSelect(p) }
                b.btnItemPing.setOnClickListener {
                    b.tvItemPing.text = "…"
                    onPing(p)
                }
                b.btnItemDuplicate.setOnClickListener { onDuplicate(p) }
                b.btnItemEdit.setOnClickListener { onEdit(p) }
                b.btnItemDelete.setOnClickListener { onDelete(p) }
            }
        }

        private object Diff : DiffUtil.ItemCallback<ProfileRow>() {
            override fun areItemsTheSame(oldItem: ProfileRow, newItem: ProfileRow): Boolean =
                oldItem.profile.id == newItem.profile.id

            override fun areContentsTheSame(oldItem: ProfileRow, newItem: ProfileRow): Boolean =
                oldItem == newItem
        }
    }
}
