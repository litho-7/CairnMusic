package com.litho.cairn.ui.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.litho.cairn.MainActivity
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.FragmentHomeBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.CairnThemeControls
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.TrackTagResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class HomeFragment : Fragment(R.layout.fragment_home) {
    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private lateinit var locator: CairnServiceLocator
    private lateinit var store: HomeEditionStore
    private var editionSongs: HomeSongs? = null
    private var charts: HomeCharts? = null
    private val day = MutableStateFlow(localDay(System.currentTimeMillis()))
    private val refreshRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val themeListener = CairnTheme.Listener { styleActions() }
    private val clockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = updateMasthead()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentHomeBinding.bind(view)
        locator = CairnServiceLocator.get(requireContext())
        store = HomeEditionStore(requireContext())
        val scope = viewLifecycleOwner.lifecycleScope
        editionSongs = HomeSongs(binding.songs, locator, scope)
        if (locator.flavorCapabilities.isOnlineEnabled) {
            charts = HomeCharts(binding.charts, locator, scope)
        }
        with(binding) {
            listOf(
                textGreeting, textRecommendedHeader, lead.title, memory.header, album.header,
                charts.header
            ).forEach {
                CairnTypography.markRole(it, CairnTypography.Role.SERIF_DISPLAY)
                ViewCompat.setAccessibilityHeading(it, true)
            }
            listOf(memory.title, album.title).forEach {
                CairnTypography.markRole(it, CairnTypography.Role.SERIF_DISPLAY)
            }
            listOf(
                textIssue, textEditionName, lead.kicker, lead.btnPlayLead,
                btnPlayEdition, btnToggleSongs, btnScan, album.btnPlayAlbum, charts.open
            ).forEach {
                CairnTypography.markRole(it, CairnTypography.Role.SANS_MEDIUM)
            }
            CairnTypography.applyToHierarchy(root)
        }
        CairnTheme.addListener(themeListener)
        styleActions()
        updateMasthead()
        store.loadSnapshot()?.let { snapshot ->
            renderEdition(snapshot.edition, snapshot.localCount)
        }
        if (savedInstanceState == null) binding.textGreeting.prepareEntranceReveal()
        bindActions()
        scope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                val repository = locator.repository
                launch {
                    repository.statsOverview.map { it.firstOpenAtMs }.distinctUntilChanged().collect {
                        updateIssue(it)
                    }
                }
                launch {
                    repository.favoriteIds.collect { editionSongs?.updateFavorite() }
                }
                launch {
                    locator.playbackController.state
                        .map { Triple(it.currentTrack?.id, it.resolvingTrack?.id, it.isPlaying) }
                        .distinctUntilChanged().collect { updatePlayback() }
                }
                launch {
                    repository.libraryReady.first { it }
                    val updates = combine(day, repository.localTracks, repository.albums, repository.favoriteIds) {
                        _, _, _, _ -> false
                    }
                    merge(updates, refreshRequests.map { true }).collectLatest { refresh ->
                        val today = day.value
                        val edition = withContext(Dispatchers.Default) {
                            store.prepare(repository, locator.flavorCapabilities.isOnlineEnabled, today, refresh)
                        }
                        if (today != day.value) return@collectLatest
                        val localCount = repository.localTracks.value.size
                        store.save(edition, localCount)
                        renderEdition(edition, localCount)
                        if (refresh) CairnMotion.pulseContentCrossfade(binding.edition)
                    }
                }
                charts?.let { column ->
                    launch { day.collectLatest { column.refresh(it) } }
                    launch {
                        val engine = locator.flavorCapabilities.onlineSourceEngine
                        engine.reloadPlugins()
                        engine.plugins.collect { plugins ->
                            val names = plugins.filter { it.enabled }.map { it.name }.filter { it.isNotBlank() }
                            binding.textSourceFooter.isVisible = names.isNotEmpty()
                            binding.textSourceFooter.text = getString(R.string.home_sources, names.joinToString(" · "))
                            updateFooter()
                        }
                    }
                }
            }
        }
    }

    private fun bindActions() {
        TooltipCompat.setTooltipText(binding.textLibraryCount, getString(R.string.home_shuffle_library))
        binding.textLibraryCount.setOnClickListener {
            val allLocalTracks = locator.repository.localTracks.value
            if (allLocalTracks.isEmpty()) {
                CairnFeedback.show(requireContext(), "本地曲库暂无可播放歌曲")
            } else {
                locator.playbackController.playTracks(allLocalTracks.shuffled(), 0)
                TrackActionsHelper.openPlayer(requireContext())
            }
        }

        TooltipCompat.setTooltipText(binding.lead.playNext, getString(R.string.action_play_next))
        TooltipCompat.setTooltipText(binding.btnRefreshRecommend, getString(R.string.home_refresh))
        binding.btnRefreshRecommend.setOnClickListener { refreshRequests.tryEmit(Unit) }
        binding.btnScan.setOnClickListener { (activity as? MainActivity)?.requestScanFromChild() }
        binding.btnToggleSongs.setOnClickListener {
            val songs = editionSongs ?: return@setOnClickListener
            songs.isExpanded = !songs.isExpanded
            updateToggleSongsButton()
        }
    }

    private fun updateToggleSongsButton() = with(binding) {
        val songs = editionSongs ?: return@with
        val hidden = songs.hiddenPickCount
        btnToggleSongs.isVisible = hidden > 0
        if (hidden > 0) {
            btnToggleSongs.text = if (songs.isExpanded) {
                getString(R.string.home_collapse_songs)
            } else {
                getString(R.string.home_expand_songs, hidden)
            }
            btnToggleSongs.contentDescription = btnToggleSongs.text
        }
    }

    private fun renderEdition(edition: HomeEdition, localCount: Int) = with(binding) {
        val picks = edition.songs
        emptyEdition.isVisible = picks.isEmpty()
        binding.edition.isVisible = picks.isNotEmpty()
        editionSongs?.bind(picks, lead)
        updateToggleSongsButton()
        if (picks.isNotEmpty()) {
            btnPlayEdition.setOnClickListener {
                locator.playbackController.playTracks(picks, 0)
                TrackActionsHelper.openPlayer(requireContext(), lead.cover)
            }
        }
        val recall = edition.memory
        val stats = edition.memoryStats
        memory.root.isVisible = recall != null && stats != null
        if (recall != null && stats != null) {
            memory.title.text = recall.title
            val recallTags = TrackTagResolver.resolveTags(recall, emptySet(), locator.flavorCapabilities.isOnlineEnabled)
            memory.trackMetadata.root.bind(recallTags, recall.artist)
            locator.artworkLoader.loadInto(memory.cover, recall, sizePx = 160)
            val gap = edition.day - localDay(stats.lastPlayedAtMs)
            memory.gap.text = if (gap > 0) {
                getString(R.string.home_memory_gap, gap)
            } else {
                getString(R.string.home_memory_today)
            }
            memory.date.text = if (stats.firstListenAtMs > 0L) {
                getString(R.string.home_memory_first, formatDate(stats.firstListenAtMs))
            } else {
                getString(R.string.home_memory_last, formatDate(stats.lastPlayedAtMs))
            }
            memory.memoryCard.setOnClickListener {
                locator.playbackController.playTracks(listOf(recall))
                TrackActionsHelper.openPlayer(requireContext(), memory.cover)
            }
        }

        val tracks = edition.album
        album.root.isVisible = tracks.size >= 2
        if (tracks.size >= 2) {
            val first = tracks.first()
            album.title.text = first.album
            album.artist.text = getString(R.string.home_album_info, first.artist, tracks.size)
            album.selection.text = getString(
                if (tracks.size == 2) R.string.home_album_pair else R.string.home_album_tracks,
                first.title, tracks[1].title
            )
            locator.artworkLoader.loadInto(
                album.cover,
                tracks.firstOrNull { !it.artworkUri.isNullOrBlank() } ?: first,
                sizePx = 320
            )
            album.albumCard.setOnClickListener {
                TrackActionsHelper.showTrackListSheet(
                    requireContext(), viewLifecycleOwner.lifecycleScope,
                    first.album, tracks
                )
            }
            album.btnPlayAlbum.setOnClickListener {
                locator.playbackController.playTracks(tracks, 0)
                TrackActionsHelper.openPlayer(requireContext(), album.cover)
            }
        }
        textLibraryCount.isVisible = localCount > 0
        textLibraryCount.text = getString(R.string.home_library_count, localCount)
        textLibraryCount.contentDescription = getString(R.string.home_shuffle_count, localCount)
        updateFooter()
    }

    private fun formatDate(timeMs: Long): String =
        SimpleDateFormat("yyyy年M月d日", Locale.CHINA).format(Date(timeMs))

    private fun updateFooter() = with(binding) {
        footer.isVisible = textLibraryCount.isVisible || textSourceFooter.isVisible
    }

    private fun updatePlayback() {
        editionSongs?.updatePlayback()
        charts?.updatePlayback()
    }

    private fun styleActions() = with(binding) {
        val ctx = root.context
        val accent = CairnTheme.colorStateList(ctx, R.color.cairn_secondary_text)
        val secondary = CairnTheme.colorStateList(ctx, R.color.cairn_text_secondary)
        val ripple = ColorStateList.valueOf(
            ColorUtils.setAlphaComponent(CairnTheme.color(ctx, R.color.cairn_primary), 0x24)
        )
        listOf(btnPlayEdition, btnScan, textLibraryCount).forEach {
            val tint = if (it == textLibraryCount) secondary else accent
            it.setTextColor(tint)
            it.iconTint = tint
            it.rippleColor = ripple
        }
        CairnThemeControls.applyContainedButtonStyle(lead.btnPlayLead, ctx)
        CairnThemeControls.applyContainedButtonStyle(album.btnPlayAlbum, ctx)
        CairnThemeControls.applyOutlinedButtonStyle(btnToggleSongs, ctx)
        CairnThemeControls.applyOutlinedButtonStyle(charts.open, ctx)
        btnRefreshRecommend.imageTintList = accent
        lead.playNext.imageTintList = secondary
        memory.playIcon.imageTintList = accent
        memory.date.setTextColor(accent)
        this@HomeFragment.charts?.restyleTabs()
        editionSongs?.updateFavorite()
        updatePlayback()
    }

    override fun onStart() {
        super.onStart()
        updateMasthead()
        updatePlayback()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(requireContext(), clockReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStop() {
        editionSongs?.stopAnimations()
        requireContext().unregisterReceiver(clockReceiver)
        super.onStop()
    }

    private fun updateMasthead() {
        val now = Calendar.getInstance()
        day.value = localDay(now.timeInMillis)
        val hour = now.get(Calendar.HOUR_OF_DAY)
        val greeting = when (hour) {
            in 5..8 -> "早上好"
            in 9..11 -> "上午好"
            in 12..13 -> "中午好"
            in 14..17 -> "下午好"
            in 18..22 -> "晚上好"
            else -> "夜深了"
        }
        if (binding.textGreeting.text.toString() != greeting) binding.textGreeting.setTextImmediate(greeting)
        binding.textEditionName.setText(
            when (hour) {
                in 5..11 -> R.string.home_morning
                in 12..17 -> R.string.home_day
                in 18..22 -> R.string.home_evening
                else -> R.string.home_night
            }
        )
        binding.textEditionDate.text = SimpleDateFormat("yyyy年M月d日  EEEE", Locale.CHINA).format(now.time)
        updateIssue(locator.repository.statsOverview.value.firstOpenAtMs)
    }

    private fun updateIssue(firstOpen: Long) {
        val number = store.issueNumber(day.value, firstOpen)
        binding.textIssue.text = getString(R.string.home_number, number)
        binding.textIssue.contentDescription = getString(R.string.home_issue_description, number)
    }

    override fun onDestroyView() {
        editionSongs?.stopAnimations()
        CairnTheme.removeListener(themeListener)
        binding.textGreeting.cancelReveal()
        binding.edition.animate().cancel()
        editionSongs = null
        charts = null
        _binding = null
        super.onDestroyView()
    }
}
