package com.litho.cairn.ui.me

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.imageview.ShapeableImageView
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.ArtistPlayRank
import com.litho.cairn.data.model.ListeningStatsDetail
import com.litho.cairn.data.model.ListeningStatsFormatter
import com.litho.cairn.data.model.ListeningStatsOverview
import com.litho.cairn.data.model.TrackPlayRank
import com.litho.cairn.databinding.ActivityListeningStatsBinding
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnBlockRevealTextView
import com.litho.cairn.ui.common.CairnBlockRevealTextView.BlockTone
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Editorial listening chronicle screen showing cumulative duration, ledger metrics,
 * ranked top tracks, and ranked top artists with proportional share hairlines.
 */
class ListeningStatsActivity : AppCompatActivity() {

    private enum class BarEntranceMode {
        SETTLED,
        HOLD,
        ANIMATE
    }

    private lateinit var binding: ActivityListeningStatsBinding
    private lateinit var locator: CairnServiceLocator
    private var currentDetail: ListeningStatsDetail? = null
    private var statsEntrancePending = false
    private var enterAnimationComplete = false
    private var barsEntrancePending = false
    private var skipNextResumeReload = false
    private var loadStatsJob: Job? = null

    private val themeListener = CairnTheme.Listener {
        currentDetail?.let {
            val mode = if (barsEntrancePending && !enterAnimationComplete) {
                BarEntranceMode.HOLD
            } else {
                BarEntranceMode.SETTLED
            }
            renderThemedDetail(it, barMode = mode)
        }
    }

    private val statMetrics get() = with(binding) {
        listOf(tvStatDuration, tvStatCompleted, tvStatUniqueTracks, tvStatAppOpens)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityListeningStatsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootListeningStats)
        CairnTheme.addListener(themeListener)

        configureTypography()

        val shouldAnimateEntrance = savedInstanceState == null && CairnMotion.areAnimatorsEnabled(this)
        statsEntrancePending = shouldAnimateEntrance
        barsEntrancePending = shouldAnimateEntrance
        if (statsEntrancePending) {
            statMetrics.forEach { it.holdHiddenForEntrance() }
        }

        locator = CairnServiceLocator.get(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootListeningStats) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.scrollListeningStats.updatePadding(bottom = bars.bottom)
            insets
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.setOnMenuItemClickListener { item ->
            if (item.itemId == R.id.action_stats_more) {
                val anchor = binding.toolbar.findViewById<View>(R.id.action_stats_more) ?: binding.toolbar
                TrackActionsHelper.createOverflowMenu(this, anchor)
                    .addItem(R.string.stats_action_reset, iconRes = R.drawable.ic_delete, destructive = true) {
                        confirmResetStats()
                    }
                    .show()
                true
            } else {
                false
            }
        }

        skipNextResumeReload = true
        loadStats()
    }

    private fun configureTypography() = with(binding) {
        listOf(
            tvStatDuration,
            tvStatCompleted,
            tvStatUniqueTracks,
            tvStatAppOpens,
            tvTopTracksHeader,
            tvTopArtistsHeader,
            tvStatsEmptyTitle
        ).forEach {
            CairnTypography.markRole(it, CairnTypography.Role.SERIF_DISPLAY)
        }
        listOf(tvTopTracksHeader, tvTopArtistsHeader).forEach {
            ViewCompat.setAccessibilityHeading(it, true)
        }
        listOf(tvDurationKicker, tvTopTracksCount, tvTopArtistsCount).forEach {
            CairnTypography.markRole(it, CairnTypography.Role.SANS_MEDIUM)
        }
    }

    override fun onResume() {
        super.onResume()
        if (skipNextResumeReload) {
            skipNextResumeReload = false
            return
        }
        loadStats()
    }

    override fun onEnterAnimationComplete() {
        super.onEnterAnimationComplete()
        enterAnimationComplete = true
        if (statsEntrancePending) {
            currentDetail?.let { renderOverview(it.overview) }
        }
        if (barsEntrancePending && currentDetail != null) {
            barsEntrancePending = false
            playShareBarsEntrance()
        }
    }

    override fun onStop() {
        statsEntrancePending = false
        barsEntrancePending = false
        statMetrics.forEach { it.cancelReveal() }
        settleShareBars(binding.containerTopTracks)
        settleShareBars(binding.containerTopArtists)
        super.onStop()
    }

    override fun onDestroy() {
        loadStatsJob?.cancel()
        settleShareBars(binding.containerTopTracks)
        settleShareBars(binding.containerTopArtists)
        CairnTheme.removeListener(themeListener)
        super.onDestroy()
    }

    private fun loadStats(forceReveal: Boolean = false) {
        loadStatsJob?.cancel()
        loadStatsJob = lifecycleScope.launch {
            val detail = locator.repository.loadListeningStatsDetail()
            if (!isFinishing && !isDestroyed) {
                currentDetail = detail
                val barMode = when {
                    forceReveal -> {
                        barsEntrancePending = false
                        BarEntranceMode.ANIMATE
                    }
                    barsEntrancePending && enterAnimationComplete -> {
                        barsEntrancePending = false
                        BarEntranceMode.ANIMATE
                    }
                    barsEntrancePending -> BarEntranceMode.HOLD
                    else -> BarEntranceMode.SETTLED
                }
                renderOverview(detail.overview, forceReveal)
                renderThemedDetail(detail, barMode = barMode)
            }
        }
    }

    private fun renderOverview(overview: ListeningStatsOverview, forceReveal: Boolean = false) {
        val revealEntrance = statsEntrancePending && enterAnimationComplete
        if (revealEntrance || forceReveal) statsEntrancePending = false

        bindChronicleSince(overview.firstOpenAtMs)

        binding.colStatCompleted.contentDescription =
            getString(R.string.stats_editorial_cd_completed, overview.totalCompleteCount)
        binding.colStatUnique.contentDescription =
            getString(R.string.stats_editorial_cd_unique, overview.uniqueTracksPlayed)
        binding.colStatOpens.contentDescription =
            getString(R.string.stats_editorial_cd_opens, overview.appOpenCount)

        fun updateMetric(
            view: CairnBlockRevealTextView,
            text: String,
            tone: BlockTone,
            delayMs: Long,
            durationMs: Long
        ) {
            when {
                forceReveal -> view.revealText(text, tone, startDelayMs = delayMs, durationMs = durationMs)
                revealEntrance -> {
                    view.text = text
                    if (view.getLocalVisibleRect(Rect())) {
                        view.revealHeldEntrance(durationMs, tone, startDelayMs = delayMs)
                    } else {
                        view.cancelReveal()
                    }
                }
                statsEntrancePending -> view.text = text
                else -> view.setTextImmediate(text)
            }
        }

        updateMetric(
            binding.tvStatDuration,
            ListeningStatsFormatter.formatDetailedDuration(overview.totalListenMs),
            BlockTone.ACCENT,
            0L,
            380L
        )
        updateMetric(
            binding.tvStatCompleted,
            overview.totalCompleteCount.toString(),
            BlockTone.ACCENT,
            60L,
            340L
        )
        updateMetric(
            binding.tvStatUniqueTracks,
            overview.uniqueTracksPlayed.toString(),
            BlockTone.SUBTLE,
            110L,
            320L
        )
        updateMetric(
            binding.tvStatAppOpens,
            overview.appOpenCount.toString(),
            BlockTone.SUBTLE,
            160L,
            320L
        )
    }

    private fun bindChronicleSince(firstOpenAtMs: Long) {
        if (firstOpenAtMs <= 0L) {
            binding.tvChronicleSince.visibility = View.GONE
            return
        }
        val dateText = formatEditorialDate(firstOpenAtMs)
        val days = computeInclusiveDays(firstOpenAtMs, System.currentTimeMillis())
        binding.tvChronicleSince.text = if (days > 0) {
            getString(R.string.stats_editorial_since_days, dateText, days)
        } else {
            getString(R.string.stats_editorial_since_only, dateText)
        }
        binding.tvChronicleSince.visibility = View.VISIBLE
    }

    private fun renderThemedDetail(detail: ListeningStatsDetail, barMode: BarEntranceMode) {
        val primaryColor = CairnTheme.color(this, R.color.cairn_primary)
        val secondaryText = CairnTheme.color(this, R.color.cairn_text_secondary)
        val accentText = CairnTheme.color(this, R.color.cairn_secondary_text)

        binding.tvDurationKicker.setTextColor(accentText)
        binding.tvStatCompleted.setTextColor(primaryColor)
        binding.ruleMastheadThick.setBackgroundColor(primaryColor)
        binding.ruleMastheadThin.setBackgroundColor(primaryColor)

        val tracksAnimatedCount = detail.topTracks.size.coerceAtMost(MAX_ANIMATED_BAR_ROWS)
        val artistsBaseDelayMs = if (tracksAnimatedCount > 0) {
            BAR_BASE_DELAY_MS + tracksAnimatedCount * BAR_STAGGER_MS + BAR_SECTION_GAP_MS
        } else {
            BAR_BASE_DELAY_MS
        }

        renderTopTracks(detail.topTracks, primaryColor, secondaryText, accentText, barMode)
        renderTopArtists(detail.topArtists, primaryColor, secondaryText, accentText, barMode, artistsBaseDelayMs)

        val hasAnyList = detail.topTracks.isNotEmpty() || detail.topArtists.isNotEmpty()
        binding.layoutStatsEmpty.visibility = if (hasAnyList) View.GONE else View.VISIBLE

        val lastOpenAtMs = detail.overview.lastOpenAtMs
        if (hasAnyList && lastOpenAtMs > 0L) {
            binding.tvStatsColophon.text = getString(
                R.string.stats_editorial_colophon_updated,
                formatEditorialTimestamp(lastOpenAtMs)
            )
            binding.layoutStatsColophon.visibility = View.VISIBLE
        } else {
            binding.layoutStatsColophon.visibility = View.GONE
        }
    }

    private fun renderTopTracks(
        tracks: List<TrackPlayRank>,
        primaryColor: Int,
        secondaryText: Int,
        accentText: Int,
        barMode: BarEntranceMode
    ) {
        val container = binding.containerTopTracks
        settleShareBars(container)
        container.removeAllViews()
        binding.sectionTopTracks.visibility = if (tracks.isEmpty()) View.GONE else View.VISIBLE
        if (tracks.isEmpty()) return

        binding.tvTopTracksCount.text = getString(R.string.stats_editorial_rank_count, tracks.size)

        val maxComplete = tracks.maxOf { it.stats.completeCount }
        val maxPlay = tracks.maxOf { it.stats.playCount }
        val maxListenMs = tracks.maxOf { it.stats.totalListenMs }

        val queue = tracks.map { it.track }
        val inflater = LayoutInflater.from(this)
        tracks.forEachIndexed { index, rankItem ->
            val row = inflater.inflate(R.layout.item_stats_rank_row, container, false)
            val tvRank = row.findViewById<TextView>(R.id.tvRank)
            val ivCover = row.findViewById<ShapeableImageView>(R.id.ivCover)
            val tvTitle = row.findViewById<TextView>(R.id.tvTitle)
            val tvSubtitle = row.findViewById<TextView>(R.id.tvSubtitle)
            val tvMetric = row.findViewById<TextView>(R.id.tvMetric)
            val shareBar = row.findViewById<StatsShareBarView>(R.id.shareBar)

            bindRankBadge(tvRank, index, primaryColor, secondaryText)
            if (index == 0) {
                CairnTypography.markRole(tvTitle, CairnTypography.Role.SANS_MEDIUM)
            }
            tvTitle.text = rankItem.track.title
            bindTrackSubtitle(tvSubtitle, rankItem.track.artist, rankItem.stats.firstListenAtMs)
            tvMetric.text = if (rankItem.stats.completeCount > 0) {
                getString(R.string.stats_editorial_rank_complete, rankItem.stats.completeCount)
            } else {
                getString(R.string.stats_editorial_rank_play, rankItem.stats.playCount)
            }
            CairnTypography.markRole(tvMetric, CairnTypography.Role.SANS_MEDIUM)
            tvMetric.setTextColor(accentText)

            val share = computeRankShare(
                completeCount = rankItem.stats.completeCount,
                playCount = rankItem.stats.playCount,
                listenMs = rankItem.stats.totalListenMs,
                maxComplete = maxComplete,
                maxPlay = maxPlay,
                maxListenMs = maxListenMs
            )
            bindShareBar(
                shareBar = shareBar,
                fraction = share,
                tier = rankTier(index),
                index = index,
                barMode = barMode,
                baseDelayMs = BAR_BASE_DELAY_MS
            )

            locator.artworkLoader.loadInto(ivCover, rankItem.track, sizePx = 144)

            row.setOnClickListener {
                locator.playbackController.playTracks(queue, index)
                TrackActionsHelper.openPlayer(this, ivCover)
            }
            CairnTypography.applyToHierarchy(row)
            container.addView(row)
        }
    }

    private fun bindTrackSubtitle(view: TextView, artist: String, firstListenMs: Long) {
        val name = artist.ifBlank { getString(R.string.stats_editorial_unknown_artist) }
        view.text = name
        if (firstListenMs <= 0L) return

        val timestamp = ListeningStatsFormatter.formatTimestamp(firstListenMs)
        val full = getString(R.string.stats_first_listen_inline, timestamp)
        val date = getString(R.string.stats_first_listen_inline, timestamp.substringBefore(' '))
        view.contentDescription = name + full
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val width = view.width - view.compoundPaddingLeft - view.compoundPaddingRight
            if (width <= 0) return@addOnLayoutChangeListener
            val paint = view.paint
            val artistWidth = minOf(paint.measureText(name), paint.textSize * 4)
            val suffix = if (artistWidth + paint.measureText(full) <= width) full else date
            val available = width - paint.measureText(suffix)
            val text = if (available >= paint.textSize * 2) {
                TextUtils.ellipsize(name, paint, available, TextUtils.TruncateAt.END).toString() + suffix
            } else {
                name + date
            }
            if (view.text.toString() != text) view.text = text
        }
    }

    private fun renderTopArtists(
        artists: List<ArtistPlayRank>,
        primaryColor: Int,
        secondaryText: Int,
        accentText: Int,
        barMode: BarEntranceMode,
        baseDelayMs: Long
    ) {
        val container = binding.containerTopArtists
        settleShareBars(container)
        container.removeAllViews()
        binding.sectionTopArtists.visibility = if (artists.isEmpty()) View.GONE else View.VISIBLE
        if (artists.isEmpty()) return

        binding.tvTopArtistsCount.text = getString(R.string.stats_editorial_rank_count, artists.size)

        val maxComplete = artists.maxOf { it.completeCount }
        val maxPlay = artists.maxOf { it.playCount }
        val maxListenMs = artists.maxOf { it.totalListenMs }

        val inflater = LayoutInflater.from(this)
        artists.forEachIndexed { index, artistRank ->
            val row = inflater.inflate(R.layout.item_stats_rank_row, container, false)
            val tvRank = row.findViewById<TextView>(R.id.tvRank)
            val ivCover = row.findViewById<ShapeableImageView>(R.id.ivCover)
            val tvTitle = row.findViewById<TextView>(R.id.tvTitle)
            val tvSubtitle = row.findViewById<TextView>(R.id.tvSubtitle)
            val tvMetric = row.findViewById<TextView>(R.id.tvMetric)
            val shareBar = row.findViewById<StatsShareBarView>(R.id.shareBar)

            bindRankBadge(tvRank, index, primaryColor, secondaryText)
            if (index == 0) {
                CairnTypography.markRole(tvTitle, CairnTypography.Role.SANS_MEDIUM)
            }
            tvTitle.text = artistRank.artist
            val subParts = buildList {
                add(getString(R.string.stats_editorial_artist_tracks, artistRank.trackCount))
                if (artistRank.totalListenMs >= 60_000L) {
                    add(ListeningStatsFormatter.formatCompactDuration(artistRank.totalListenMs))
                }
            }
            tvSubtitle.text = subParts.joinToString(" · ")
            tvMetric.text = if (artistRank.completeCount > 0) {
                getString(R.string.stats_editorial_rank_complete, artistRank.completeCount)
            } else {
                getString(R.string.stats_editorial_rank_play, artistRank.playCount)
            }
            CairnTypography.markRole(tvMetric, CairnTypography.Role.SANS_MEDIUM)
            tvMetric.setTextColor(accentText)

            val share = computeRankShare(
                completeCount = artistRank.completeCount,
                playCount = artistRank.playCount,
                listenMs = artistRank.totalListenMs,
                maxComplete = maxComplete,
                maxPlay = maxPlay,
                maxListenMs = maxListenMs
            )
            bindShareBar(
                shareBar = shareBar,
                fraction = share,
                tier = rankTier(index),
                index = index,
                barMode = barMode,
                baseDelayMs = baseDelayMs
            )

            if (artistRank.sampleTrack != null) {
                locator.artworkLoader.loadInto(ivCover, artistRank.sampleTrack, sizePx = 144)
            } else {
                ivCover.setImageResource(R.drawable.ic_album_placeholder)
            }

            row.setOnClickListener {
                val matchedTracks = locator.repository.localTracks.value.filter {
                    it.artist.trim().equals(artistRank.artist, ignoreCase = true)
                }.ifEmpty {
                    listOfNotNull(artistRank.sampleTrack)
                }
                if (matchedTracks.isNotEmpty()) {
                    TrackActionsHelper.showTrackListSheet(
                        context = this,
                        scope = lifecycleScope,
                        title = artistRank.artist,
                        tracks = matchedTracks
                    )
                }
            }
            CairnTypography.applyToHierarchy(row)
            container.addView(row)
        }
    }

    private fun bindRankBadge(
        tvRank: TextView,
        index: Int,
        primaryColor: Int,
        secondaryText: Int
    ) {
        tvRank.text = String.format(Locale.US, "%02d", index + 1)
        if (index < 3) {
            CairnTypography.markRole(tvRank, CairnTypography.Role.SERIF_DISPLAY)
            tvRank.setTextColor(primaryColor)
        } else {
            CairnTypography.markRole(tvRank, CairnTypography.Role.SANS_MEDIUM)
            tvRank.setTextColor(secondaryText)
        }
    }

    private fun rankTier(index: Int): StatsShareBarView.Tier = when {
        index == 0 -> StatsShareBarView.Tier.LEAD
        index < 3 -> StatsShareBarView.Tier.PODIUM
        else -> StatsShareBarView.Tier.STANDARD
    }

    private fun computeRankShare(
        completeCount: Int,
        playCount: Int,
        listenMs: Long,
        maxComplete: Int,
        maxPlay: Int,
        maxListenMs: Long
    ): Float {
        val raw = when {
            maxComplete > 0 -> {
                if (completeCount > 0) {
                    completeCount.toFloat() / maxComplete.toFloat()
                } else {
                    0.45f / maxComplete.toFloat()
                }
            }
            maxPlay > 0 -> playCount.toFloat() / maxPlay.toFloat()
            maxListenMs > 0L -> listenMs.toFloat() / maxListenMs.toFloat()
            else -> 0f
        }
        return if (raw <= 0f) 0f else raw.coerceIn(MIN_VISIBLE_SHARE, 1f)
    }

    private fun bindShareBar(
        shareBar: StatsShareBarView,
        fraction: Float,
        tier: StatsShareBarView.Tier,
        index: Int,
        barMode: BarEntranceMode,
        baseDelayMs: Long
    ) {
        val shouldAnimateRow = index < MAX_ANIMATED_BAR_ROWS
        when {
            barMode == BarEntranceMode.HOLD && shouldAnimateRow -> {
                shareBar.holdForEntrance(fraction = fraction, tier = tier)
            }
            barMode == BarEntranceMode.ANIMATE && shouldAnimateRow -> {
                shareBar.setShare(
                    fraction = fraction,
                    tier = tier,
                    animate = true,
                    startDelayMs = baseDelayMs + index * BAR_STAGGER_MS
                )
            }
            else -> {
                shareBar.setShare(fraction = fraction, tier = tier, animate = false)
            }
        }
    }

    private fun playShareBarsEntrance() {
        var nextDelayMs = BAR_BASE_DELAY_MS
        val tracksAnimated = minOf(binding.containerTopTracks.childCount, MAX_ANIMATED_BAR_ROWS)
        for (i in 0 until tracksAnimated) {
            binding.containerTopTracks.getChildAt(i)
                .findViewById<StatsShareBarView>(R.id.shareBar)
                ?.playHeldEntrance(startDelayMs = nextDelayMs + i * BAR_STAGGER_MS)
        }
        if (tracksAnimated > 0) {
            nextDelayMs += tracksAnimated * BAR_STAGGER_MS + BAR_SECTION_GAP_MS
        }
        val artistsAnimated = minOf(binding.containerTopArtists.childCount, MAX_ANIMATED_BAR_ROWS)
        for (i in 0 until artistsAnimated) {
            binding.containerTopArtists.getChildAt(i)
                .findViewById<StatsShareBarView>(R.id.shareBar)
                ?.playHeldEntrance(startDelayMs = nextDelayMs + i * BAR_STAGGER_MS)
        }
    }

    private fun settleShareBars(container: ViewGroup) {
        for (i in 0 until container.childCount) {
            container.getChildAt(i)
                .findViewById<StatsShareBarView>(R.id.shareBar)
                ?.cancelAndSettle()
        }
    }

    private fun formatEditorialDate(timeMs: Long): String =
        SimpleDateFormat("yyyy.MM.dd", Locale.US).format(Date(timeMs))

    private fun formatEditorialTimestamp(timeMs: Long): String =
        SimpleDateFormat("yyyy.MM.dd HH:mm", Locale.US).format(Date(timeMs))

    private fun computeInclusiveDays(startMs: Long, nowMs: Long): Int {
        if (startMs <= 0L || nowMs < startMs) return 0
        fun localNoonMs(ts: Long): Long = Calendar.getInstance().apply {
            timeInMillis = ts
            set(Calendar.HOUR_OF_DAY, 12)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val diffDays = TimeUnit.MILLISECONDS.toDays(localNoonMs(nowMs) - localNoonMs(startMs))
        return (diffDays + 1L).coerceAtLeast(1L).toInt()
    }

    private fun confirmResetStats() {
        CairnAlertDialogBuilder(this)
            .setTitle(R.string.stats_action_reset)
            .setMessage(R.string.stats_reset_confirm)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                lifecycleScope.launch {
                    locator.repository.resetListeningStats()
                    loadStats(forceReveal = true)
                    CairnFeedback.show(
                        this@ListeningStatsActivity,
                        getString(R.string.stats_editorial_reset_done)
                    )
                }
            }
            .show()
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    companion object {
        private const val MIN_VISIBLE_SHARE = 0.06f
        private const val MAX_ANIMATED_BAR_ROWS = 8
        private const val BAR_BASE_DELAY_MS = 240L
        private const val BAR_STAGGER_MS = 32L
        private const val BAR_SECTION_GAP_MS = 48L

        fun createIntent(context: Context): Intent =
            Intent(context, ListeningStatsActivity::class.java)
    }
}
