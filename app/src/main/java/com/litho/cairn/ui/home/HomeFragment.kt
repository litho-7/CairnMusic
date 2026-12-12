package com.litho.cairn.ui.home

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.FragmentHomeBinding
import com.litho.cairn.databinding.ItemChartCardBinding
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.TrackAdapter
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * Home tab: quick actions (Favorites / Shuffle All), local "For You" recommendations,
 * optional plugin charts, and a subtle centered source footer when plugins are active.
 */
class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private lateinit var recommendAdapter: TrackAdapter
    private var recommendedTracks: List<Track> = emptyList()
    private var allLocalTracks: List<Track> = emptyList()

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
        val locator = CairnServiceLocator.get(requireContext())

        recommendAdapter = TrackAdapter(
            artworkLoader = locator.artworkLoader,
            onTrackClick = { _, index ->
                locator.playbackController.playTracks(recommendedTracks, index)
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

        binding.recyclerRecommend.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerRecommend.adapter = recommendAdapter

        val chartsAdapter = ChartCardAdapter { chart ->
            TrackActionsHelper.showTrackListSheet(
                context = requireContext(),
                scope = viewLifecycleOwner.lifecycleScope,
                title = chart.title,
                tracks = chart.tracks
            )
        }
        binding.recyclerCharts.layoutManager = LinearLayoutManager(
            requireContext(),
            LinearLayoutManager.HORIZONTAL,
            false
        )
        binding.recyclerCharts.adapter = chartsAdapter

        binding.textGreeting.text = buildGreeting()

        binding.btnFavorites.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                val favTracks = locator.repository.getTracksInPlaylist(Playlist.FAVORITES_ID)
                TrackActionsHelper.showTrackListSheet(
                    context = requireContext(),
                    scope = viewLifecycleOwner.lifecycleScope,
                    title = getString(R.string.home_favorites),
                    tracks = favTracks,
                    playlistId = Playlist.FAVORITES_ID
                )
            }
        }

        binding.btnShuffleAll.setOnClickListener {
            if (allLocalTracks.isEmpty()) {
                Toast.makeText(requireContext(), "本地曲库暂无可播放歌曲", Toast.LENGTH_SHORT).show()
            } else {
                locator.playbackController.playTracks(allLocalTracks.shuffled(), 0)
            }
        }

        binding.btnRefreshRecommend.setOnClickListener {
            refreshRecommendations()
        }

        if (locator.flavorCapabilities.isOnlineEnabled) {
            viewLifecycleOwner.lifecycleScope.launch {
                locator.flavorCapabilities.onlineSourceEngine.reloadPlugins()
                val charts = locator.flavorCapabilities.onlineSourceEngine.getCharts()
                if (charts.isNotEmpty() && _binding != null) {
                    binding.chartsSection.visibility = View.VISIBLE
                    chartsAdapter.submitList(charts)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.repository.localTracks.collect { tracks ->
                        allLocalTracks = tracks
                        if (recommendedTracks.isEmpty() || tracks.isEmpty()) {
                            refreshRecommendations()
                        }
                    }
                }
                launch {
                    locator.repository.favoriteIds.collect { favIds ->
                        binding.btnFavorites.text = if (favIds.isEmpty()) {
                            getString(R.string.home_favorites)
                        } else {
                            "${getString(R.string.home_favorites)} (${favIds.size})"
                        }
                    }
                }
                launch {
                    locator.playbackController.state.collect { state ->
                        recommendAdapter.setActiveTrackId(state.currentTrack?.id)
                    }
                }
                if (locator.flavorCapabilities.isOnlineEnabled) {
                    launch {
                        locator.flavorCapabilities.onlineSourceEngine.plugins.collect { plugins ->
                            val enabledNames = plugins.filter { it.enabled }.map { it.name }
                            if (enabledNames.isNotEmpty()) {
                                binding.textSourceFooter.visibility = View.VISIBLE
                                binding.textSourceFooter.text = "在线音源来自 ${enabledNames.joinToString(" · ")}"
                            } else {
                                binding.textSourceFooter.visibility = View.GONE
                            }
                        }
                    }
                }
            }
        }
    }

    private fun refreshRecommendations() {
        recommendedTracks = if (allLocalTracks.isEmpty()) {
            emptyList()
        } else {
            allLocalTracks.shuffled().take(MAX_RECOMMEND_COUNT)
        }
        recommendAdapter.submitList(recommendedTracks)
        binding.textEmptyRecommend.visibility =
            if (recommendedTracks.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun buildGreeting(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when (hour) {
            in 5..8 -> "早上好"
            in 9..11 -> "上午好"
            in 12..13 -> "中午好"
            in 14..17 -> "下午好"
            in 18..22 -> "晚上好"
            else -> "夜深了"
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class ChartCardAdapter(
        private val onClick: (PluginChart) -> Unit
    ) : RecyclerView.Adapter<ChartCardAdapter.VH>() {

        private var items: List<PluginChart> = emptyList()

        fun submitList(list: List<PluginChart>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemChartCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val chart = items[position]
            holder.binding.chartTitle.text = chart.title
            holder.binding.chartSubtitle.text = "${chart.pluginName} · ${chart.tracks.size} 首"
            holder.binding.root.setOnClickListener { onClick(chart) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemChartCardBinding) : RecyclerView.ViewHolder(binding.root)
    }

    companion object {
        private const val MAX_RECOMMEND_COUNT = 8
    }
}
