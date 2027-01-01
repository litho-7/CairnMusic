package com.litho.cairn.ui.home

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.litho.cairn.R
import com.litho.cairn.artwork.ArtworkLoader
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Playlist
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.FragmentHomeBinding
import com.litho.cairn.databinding.ItemChartCardBinding
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.player.HomeRecommendationEngine
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnBlockRevealTextView
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.TrackAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private val recentRecommendedIds = LinkedHashSet<String>()
    private var recommendJob: Job? = null
    private var playedEntranceReveal = false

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
            onTrackClick = { _, index, coverView ->
                locator.playbackController.playTracks(recommendedTracks, index)
                TrackActionsHelper.openPlayer(requireContext(), coverView)
            },
            onTrackMoreClick = { anchor, track ->
                TrackActionsHelper.showTrackOverflowMenu(
                    context = requireContext(),
                    anchor = anchor,
                    scope = viewLifecycleOwner.lifecycleScope,
                    track = track
                )
            },
            onCancelResolving = {
                locator.playbackController.cancelResolving()
            }
        )

        binding.recyclerRecommend.layoutManager = LinearLayoutManager(requireContext())
        (binding.recyclerRecommend.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.recyclerRecommend.adapter = recommendAdapter

        val chartsAdapter = ChartCardAdapter(locator.artworkLoader) { chart ->
            if (chart.tracks.isNotEmpty()) {
                TrackActionsHelper.showTrackListSheet(
                    context = requireContext(),
                    scope = viewLifecycleOwner.lifecycleScope,
                    title = chart.title,
                    tracks = chart.tracks,
                    allowSaveAsLocalPlaylist = true
                )
            } else {
                viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val loaded = locator.flavorCapabilities.onlineSourceEngine.getChartDetail(chart)
                        if (_binding == null) return@launch
                        if (loaded.isEmpty()) {
                            CairnFeedback.show(requireContext(), "该榜单暂无可加载曲目")
                        } else {
                            TrackActionsHelper.showTrackListSheet(
                                context = requireContext(),
                                scope = viewLifecycleOwner.lifecycleScope,
                                title = chart.title,
                                tracks = loaded,
                                allowSaveAsLocalPlaylist = true
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (pe: PluginExecutionException) {
                        if (_binding != null) {
                            CairnFeedback.show(requireContext(), pe.userMessage, longDuration = true)
                        }
                    } catch (t: Throwable) {
                        if (_binding != null) {
                            CairnFeedback.show(requireContext(), "加载榜单失败：${t.message}")
                        }
                    }
                }
            }
        }
        binding.recyclerCharts.layoutManager = LinearLayoutManager(
            requireContext(),
            LinearLayoutManager.HORIZONTAL,
            false
        )
        binding.recyclerCharts.adapter = chartsAdapter

        CairnTypography.markRole(binding.textGreeting, CairnTypography.Role.SERIF_DISPLAY)
        val greeting = buildGreeting()
        if (!playedEntranceReveal && savedInstanceState == null) {
            playedEntranceReveal = true
            binding.textGreeting.prepareEntranceReveal(
                targetText = greeting,
                tone = CairnBlockRevealTextView.BlockTone.ACCENT,
                startDelayMs = 80L,
                durationMs = 440L
            )
        } else {
            binding.textGreeting.setTextImmediate(greeting)
        }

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
                CairnFeedback.show(requireContext(), "本地曲库暂无可播放歌曲")
            } else {
                locator.playbackController.playTracks(allLocalTracks.shuffled(), 0)
                TrackActionsHelper.openPlayer(requireContext())
            }
        }

        binding.btnRefreshRecommend.setOnClickListener {
            refreshRecommendations(animate = true)
        }

        if (locator.flavorCapabilities.isOnlineEnabled) {
            viewLifecycleOwner.lifecycleScope.launch {
                locator.flavorCapabilities.onlineSourceEngine.reloadPlugins()
                val charts = runCatching {
                    locator.flavorCapabilities.onlineSourceEngine.getCharts()
                }.getOrDefault(emptyList())
                if (_binding != null && charts.isNotEmpty()) {
                    CairnMotion.setAlphaVisible(binding.chartsSection, visible = true, animate = true)
                    chartsAdapter.submitList(charts)
                }
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.repository.localTracks.collect { tracks ->
                        allLocalTracks = tracks
                        if (recommendedTracks.isEmpty()) {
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
                        if (recommendedTracks.isEmpty() && favIds.isNotEmpty()) {
                            refreshRecommendations()
                        }
                    }
                }
                launch {
                    locator.playbackController.state.collect { state ->
                        recommendAdapter.setActiveTrackId(state.currentTrack?.id)
                        recommendAdapter.setResolvingTrackId(state.resolvingTrack?.id)
                    }
                }
                if (locator.flavorCapabilities.isOnlineEnabled) {
                    launch {
                        locator.flavorCapabilities.onlineSourceEngine.plugins.collect { plugins ->
                            val enabled = plugins.filter { it.enabled }
                            val enabledNames = enabled.map { it.name }
                            if (enabledNames.isNotEmpty()) {
                                binding.textSourceFooter.visibility = View.VISIBLE
                                binding.textSourceFooter.text = "当前 LX 音源：${enabledNames.joinToString(" · ")}"
                            } else {
                                binding.textSourceFooter.visibility = View.GONE
                            }
                        }
                    }
                }
            }
        }
    }

    private fun refreshRecommendations(animate: Boolean = false) {
        val ctx = context ?: return
        val locator = CairnServiceLocator.get(ctx)
        val includeOnline = locator.flavorCapabilities.isOnlineEnabled
        val previousShown = recentRecommendedIds.toSet()

        recommendJob?.cancel()
        recommendJob = viewLifecycleOwner.lifecycleScope.launch {
            val nextList = withContext(Dispatchers.Default) {
                val candidates = locator.repository.getRecommendationCandidates(includeOnline)
                if (candidates.isEmpty()) return@withContext emptyList()
                val statsMap = locator.repository.getAllTrackPlayStats()
                val favoriteIds = locator.repository.favoriteIds.value
                val playlistTrackIds = locator.repository.getAllPlaylistTrackIds()
                HomeRecommendationEngine.recommend(
                    candidates = candidates,
                    statsMap = statsMap,
                    favoriteIds = favoriteIds,
                    playlistTrackIds = playlistTrackIds,
                    limit = MAX_RECOMMEND_COUNT,
                    recentShownIds = previousShown
                )
            }
            if (_binding == null) return@launch
            recommendedTracks = nextList
            if (nextList.isNotEmpty()) {
                for (t in nextList) {
                    recentRecommendedIds.add(t.id)
                }
                while (recentRecommendedIds.size > MAX_RECOMMEND_COUNT * 2) {
                    val first = recentRecommendedIds.firstOrNull() ?: break
                    recentRecommendedIds.remove(first)
                }
            }
            recommendAdapter.submitList(recommendedTracks)
            if (animate && recommendedTracks.isNotEmpty()) {
                CairnMotion.pulseContentCrossfade(binding.recyclerRecommend, fromAlpha = 0.35f, durationMs = 200L)
            }
            binding.textEmptyRecommend.visibility =
                if (recommendedTracks.isEmpty()) View.VISIBLE else View.GONE
        }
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
        binding.chartsSection.animate().cancel()
        binding.recyclerRecommend.animate().cancel()
        super.onDestroyView()
        _binding = null
    }

    private class ChartCardAdapter(
        private val artworkLoader: ArtworkLoader,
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
            CairnTypography.applyToHierarchy(holder.binding.root)
            holder.binding.chartTitle.text = chart.title
            holder.binding.chartSubtitle.text = when {
                chart.tracks.isNotEmpty() -> "${chart.platformName} · ${chart.tracks.size} 首"
                !chart.description.isNullOrBlank() -> "${chart.platformName} · ${chart.description}"
                else -> chart.platformName
            }
            if (!chart.coverUrl.isNullOrBlank()) {
                holder.binding.chartCover.visibility = View.VISIBLE
                artworkLoader.loadInto(holder.binding.chartCover, chart.coverUrl, sizePx = 120)
            } else {
                holder.binding.chartCover.visibility = View.GONE
            }
            holder.binding.root.setOnClickListener { onClick(chart) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemChartCardBinding) : RecyclerView.ViewHolder(binding.root)
    }

    companion object {
        private const val MAX_RECOMMEND_COUNT = 8
    }
}
