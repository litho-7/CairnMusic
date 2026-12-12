package com.litho.cairn.ui.discover

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.FragmentDiscoverBinding
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.TrackAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Aggregated online search powered by enabled QuickJS plugins (`full` flavor).
 * Results can be played immediately or added seamlessly into Cairn's unified playlists.
 */
class DiscoverFragment : Fragment() {

    private var _binding: FragmentDiscoverBinding? = null
    private val binding get() = _binding!!

    private var searchJob: Job? = null
    private var lastResults: List<Track> = emptyList()
    private lateinit var adapter: TrackAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDiscoverBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val locator = CairnServiceLocator.get(requireContext())

        adapter = TrackAdapter(
            artworkLoader = locator.artworkLoader,
            onTrackClick = { _, index ->
                locator.playbackController.playTracks(lastResults, index)
            },
            onTrackMoreClick = { anchor, track ->
                TrackActionsHelper.showTrackOverflowMenu(
                    context = requireContext(),
                    anchor = anchor,
                    scope = viewLifecycleOwner.lifecycleScope,
                    track = track
                )
            }
        )

        binding.recyclerResults.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerResults.adapter = adapter

        binding.btnManagePlugins.setOnClickListener {
            locator.flavorCapabilities.openPluginManager(requireContext())
        }

        binding.btnSearch.setOnClickListener { performSearch(locator) }
        binding.editSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                performSearch(locator)
                true
            } else false
        }

        viewLifecycleOwner.lifecycleScope.launch {
            locator.flavorCapabilities.onlineSourceEngine.reloadPlugins()
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.flavorCapabilities.onlineSourceEngine.plugins.collect { plugins ->
                        val enabledCount = plugins.count { it.enabled }
                        binding.textPluginStatus.text = "已启用 $enabledCount / ${plugins.size} 个 JS 音源插件"
                    }
                }
                launch {
                    locator.playbackController.state.collect { state ->
                        adapter.setActiveTrackId(state.currentTrack?.id)
                    }
                }
            }
        }
    }

    private fun performSearch(locator: CairnServiceLocator) {
        val keyword = binding.editSearchQuery.text?.toString()?.trim().orEmpty()
        if (keyword.isEmpty()) return

        val enabledPlugins = locator.flavorCapabilities.onlineSourceEngine.plugins.value.count { it.enabled }
        if (enabledPlugins == 0) {
            Toast.makeText(requireContext(), "请先点击「管理插件」安装并启用 JS 音源", Toast.LENGTH_SHORT).show()
            return
        }

        searchJob?.cancel()
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            binding.searchProgress.visibility = View.VISIBLE
            binding.textEmptySearch.visibility = View.GONE
            val report = locator.flavorCapabilities.onlineSourceEngine.searchWithReport(keyword)
            val results = report.tracks
            lastResults = results
            adapter.submitList(results)
            binding.searchProgress.visibility = View.GONE
            if (report.errors.isNotEmpty()) {
                val firstErr = report.errors.first()
                Toast.makeText(
                    requireContext(),
                    "${firstErr.pluginName}：${firstErr.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
            if (results.isEmpty()) {
                binding.textEmptySearch.text = "未找到「$keyword」的相关在线曲目"
                binding.textEmptySearch.visibility = View.VISIBLE
            }
        }
    }

    override fun onDestroyView() {
        searchJob?.cancel()
        _binding = null
        super.onDestroyView()
    }
}
