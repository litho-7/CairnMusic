package com.litho.cairn.ui.me

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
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

/**
 * Full listening statistics screen showing app opens, completed plays, cumulative listen duration,
 * top tracks, and top artists.
 */
class ListeningStatsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityListeningStatsBinding
    private lateinit var locator: CairnServiceLocator
    private var currentDetail: ListeningStatsDetail? = null
    private var statsEntrancePending = false
    private var enterAnimationComplete = false
    private var skipNextResumeReload = false
    private var loadStatsJob: Job? = null

    private val themeListener = CairnTheme.Listener {
        currentDetail?.let(::renderThemedDetail)
    }

    private val statMetrics get() = with(binding) {
        listOf(tvStatAppOpens, tvStatCompleted, tvStatDuration, tvStatUniqueTracks)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityListeningStatsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.rootListeningStats)
        CairnTheme.addListener(themeListener)
        CairnTypography.markRole(binding.tvStatAppOpens, CairnTypography.Role.SERIF_DISPLAY)
        CairnTypography.markRole(binding.tvStatCompleted, CairnTypography.Role.SERIF_DISPLAY)
        statsEntrancePending = savedInstanceState == null && CairnMotion.areAnimatorsEnabled(this)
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
    }

    override fun onStop() {
        statsEntrancePending = false
        statMetrics.forEach { it.cancelReveal() }
        super.onStop()
    }

    override fun onDestroy() {
        loadStatsJob?.cancel()
        CairnTheme.removeListener(themeListener)
        super.onDestroy()
    }

    private fun loadStats(forceReveal: Boolean = false) {
        loadStatsJob?.cancel()
        loadStatsJob = lifecycleScope.launch {
            val detail = locator.repository.loadListeningStatsDetail()
            if (!isFinishing && !isDestroyed) {
                currentDetail = detail
                renderOverview(detail.overview, forceReveal)
                renderThemedDetail(detail)
            }
        }
    }

    private fun renderOverview(overview: ListeningStatsOverview, forceReveal: Boolean = false) {
        val revealEntrance = statsEntrancePending && enterAnimationComplete
        if (revealEntrance || forceReveal) statsEntrancePending = false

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

        updateMetric(binding.tvStatAppOpens, overview.appOpenCount.toString(), BlockTone.ACCENT, 0L, 380L)
        updateMetric(binding.tvStatCompleted, overview.totalCompleteCount.toString(), BlockTone.ACCENT, 60L, 380L)
        updateMetric(
            binding.tvStatDuration,
            ListeningStatsFormatter.formatDetailedDuration(overview.totalListenMs),
            BlockTone.SUBTLE,
            110L,
            340L
        )
        updateMetric(binding.tvStatUniqueTracks, "${overview.uniqueTracksPlayed} 首", BlockTone.SUBTLE, 160L, 340L)
    }

    private fun renderThemedDetail(detail: ListeningStatsDetail) {
        val primaryColor = CairnTheme.color(this, R.color.cairn_primary)
        val secondaryText = CairnTheme.color(this, R.color.cairn_text_secondary)
        val accentText = CairnTheme.color(this, R.color.cairn_secondary_text)
        binding.tvStatAppOpens.setTextColor(primaryColor)
        binding.tvStatCompleted.setTextColor(primaryColor)

        renderTopTracks(detail.topTracks, primaryColor, secondaryText, accentText)
        renderTopArtists(detail.topArtists, primaryColor, secondaryText, accentText)

        val hasAnyList = detail.topTracks.isNotEmpty() || detail.topArtists.isNotEmpty()
        binding.tvStatsEmpty.visibility = if (hasAnyList) View.GONE else View.VISIBLE
    }

    private fun renderTopTracks(
        tracks: List<TrackPlayRank>,
        primaryColor: Int,
        secondaryText: Int,
        accentText: Int
    ) {
        val container = binding.containerTopTracks
        container.removeAllViews()
        binding.tvTopTracksHeader.visibility = if (tracks.isEmpty()) View.GONE else View.VISIBLE
        if (tracks.isEmpty()) return

        val queue = tracks.map { it.track }
        val inflater = LayoutInflater.from(this)
        tracks.forEachIndexed { index, rankItem ->
            val row = inflater.inflate(R.layout.item_stats_rank_row, container, false)
            val tvRank = row.findViewById<TextView>(R.id.tvRank)
            val ivCover = row.findViewById<ShapeableImageView>(R.id.ivCover)
            val tvTitle = row.findViewById<TextView>(R.id.tvTitle)
            val tvSubtitle = row.findViewById<TextView>(R.id.tvSubtitle)
            val tvMetric = row.findViewById<TextView>(R.id.tvMetric)

            tvRank.text = (index + 1).toString()
            tvRank.setTextColor(if (index < 3) primaryColor else secondaryText)
            tvTitle.text = rankItem.track.title
            bindTrackSubtitle(tvSubtitle, rankItem.track.artist, rankItem.stats.firstListenAtMs)
            tvMetric.text = if (rankItem.stats.completeCount > 0) {
                "完播 ${rankItem.stats.completeCount} 次"
            } else {
                "播放 ${rankItem.stats.playCount} 次"
            }
            tvMetric.setTextColor(accentText)
            locator.artworkLoader.loadInto(ivCover, rankItem.track, sizePx = 128)

            row.setOnClickListener {
                locator.playbackController.playTracks(queue, index)
                TrackActionsHelper.openPlayer(this, ivCover)
            }
            CairnTypography.applyToHierarchy(row)
            container.addView(row)
        }
    }

    private fun bindTrackSubtitle(view: TextView, artist: String, firstListenMs: Long) {
        val name = artist.ifBlank { "未知艺术家" }
        view.text = name
        if (firstListenMs <= 0L) return

        val timestamp = ListeningStatsFormatter.formatTimestamp(firstListenMs)
        val full = getString(R.string.stats_first_listen_inline, timestamp)
        val date = getString(R.string.stats_first_listen_inline, timestamp.substringBefore(' '))
        view.contentDescription = name + full
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val width = view.width - view.compoundPaddingLeft - view.compoundPaddingRight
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
        accentText: Int
    ) {
        val container = binding.containerTopArtists
        container.removeAllViews()
        binding.tvTopArtistsHeader.visibility = if (artists.isEmpty()) View.GONE else View.VISIBLE
        if (artists.isEmpty()) return

        val inflater = LayoutInflater.from(this)
        artists.forEachIndexed { index, artistRank ->
            val row = inflater.inflate(R.layout.item_stats_rank_row, container, false)
            val tvRank = row.findViewById<TextView>(R.id.tvRank)
            val ivCover = row.findViewById<ShapeableImageView>(R.id.ivCover)
            val tvTitle = row.findViewById<TextView>(R.id.tvTitle)
            val tvSubtitle = row.findViewById<TextView>(R.id.tvSubtitle)
            val tvMetric = row.findViewById<TextView>(R.id.tvMetric)

            tvRank.text = (index + 1).toString()
            tvRank.setTextColor(if (index < 3) primaryColor else secondaryText)
            tvTitle.text = artistRank.artist
            val subParts = buildList {
                add("${artistRank.trackCount} 首")
                if (artistRank.totalListenMs >= 60_000L) {
                    add(ListeningStatsFormatter.formatCompactDuration(artistRank.totalListenMs))
                }
            }
            tvSubtitle.text = subParts.joinToString(" · ")
            tvMetric.text = if (artistRank.completeCount > 0) {
                "完播 ${artistRank.completeCount} 次"
            } else {
                "播放 ${artistRank.playCount} 次"
            }
            tvMetric.setTextColor(accentText)
            if (artistRank.sampleTrack != null) {
                locator.artworkLoader.loadInto(ivCover, artistRank.sampleTrack, sizePx = 128)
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

    private fun confirmResetStats() {
        CairnAlertDialogBuilder(this)
            .setTitle(R.string.stats_action_reset)
            .setMessage(R.string.stats_reset_confirm)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                lifecycleScope.launch {
                    locator.repository.resetListeningStats()
                    loadStats(forceReveal = true)
                    CairnFeedback.show(this@ListeningStatsActivity, "已重置听歌统计")
                }
            }
            .show()
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    companion object {
        fun createIntent(context: Context): Intent =
            Intent(context, ListeningStatsActivity::class.java)
    }
}
