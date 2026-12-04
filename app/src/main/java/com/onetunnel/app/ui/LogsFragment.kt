package com.onetunnel.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.snackbar.Snackbar
import com.onetunnel.app.R
import com.onetunnel.app.databinding.FragmentLogsBinding
import com.onetunnel.app.databinding.ItemLogEntryBinding
import com.onetunnel.app.model.LogEntry
import com.onetunnel.app.model.LogLevel
import kotlinx.coroutines.launch

class LogsFragment : Fragment() {

    private var _binding: FragmentLogsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel by activityViewModels()

    private var selectedFilter: LogLevel? = null
    private lateinit var adapter: LogAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentLogsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = LogAdapter()
        val lm = LinearLayoutManager(requireContext()).apply { stackFromEnd = true }
        binding.rvLogs.layoutManager = lm
        binding.rvLogs.adapter = adapter

        binding.chipGroupLogFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            selectedFilter = when (checkedIds.firstOrNull()) {
                R.id.chip_filter_info -> LogLevel.INFO
                R.id.chip_filter_warn -> LogLevel.WARN
                R.id.chip_filter_error -> LogLevel.ERROR
                else -> null
            }
            applyFilter(viewModel.logs.value)
        }

        binding.btnClearLogs.setOnClickListener {
            viewModel.clearLogs()
        }

        binding.btnCopyLogs.setOnClickListener {
            val text = viewModel.logs.value.joinToString("\n") {
                "[${it.timestamp}] [${it.level.label}] ${it.tag}: ${it.message}"
            }
            val clipboard = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("One Tunnel Logs", text))
            Snackbar.make(binding.root, R.string.logs_copied, Snackbar.LENGTH_SHORT).show()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.logs.collect { list ->
                    applyFilter(list)
                }
            }
        }
    }

    private fun applyFilter(list: List<LogEntry>) {
        val filtered = selectedFilter?.let { filter -> list.filter { it.level == filter } } ?: list
        binding.tvLogsEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        adapter.submitList(filtered) {
            if (filtered.isNotEmpty()) {
                binding.rvLogs.scrollToPosition(filtered.size - 1)
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class LogAdapter : ListAdapter<LogEntry, LogAdapter.Holder>(Diff) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val binding = ItemLogEntryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(binding)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            holder.bind(getItem(position))
        }

        inner class Holder(private val b: ItemLogEntryBinding) : RecyclerView.ViewHolder(b.root) {
            fun bind(entry: LogEntry) {
                val ctx = b.root.context
                b.tvLogLine.text = "[${entry.timestamp}] [${entry.level.label}] ${entry.tag}: ${entry.message}"
                val colorRes = when (entry.level) {
                    LogLevel.ERROR -> R.color.ot_status_error
                    LogLevel.WARN -> R.color.ot_status_connecting
                    LogLevel.INFO -> R.color.ot_log_text
                    LogLevel.DEBUG -> R.color.ot_text_muted
                }
                b.tvLogLine.setTextColor(ContextCompat.getColor(ctx, colorRes))
            }
        }

        private object Diff : DiffUtil.ItemCallback<LogEntry>() {
            override fun areItemsTheSame(oldItem: LogEntry, newItem: LogEntry): Boolean = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: LogEntry, newItem: LogEntry): Boolean = oldItem == newItem
        }
    }
}
