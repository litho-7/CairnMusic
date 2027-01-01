package com.litho.cairn.ui.me

import android.content.Context
import android.content.Intent
import android.os.Bundle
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
import com.litho.cairn.data.model.TrackPlayRank
import com.litho.cairn.databinding.ActivityListeningStatsBinding
import com.litho.cairn.theme.CairnAlertDialogBuilder
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.CairnBlockRevealTextView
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
    private var hasPlayedStatsReveal = false
    private var skipNextResumeReload = false
    private var loadStatsJob: Job? = null

    private val themeListener = CairnTheme.Listener {
        currentDetail?.let { renderDetail(it, animateReveal = false) }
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
        if (savedInstanceState == null) {
            binding.tvStatAppOpens.holdHiddenForEntrance()
            binding.tvStatCompleted.holdHiddenForEntrance()
            binding.tvStatDuration.holdHiddenForEntrance()
            binding.tvStatUniqueTracks.holdHiddenForEntrance()
        } else {
            hasPlayedStatsReveal = true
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
                val shouldReveal = forceReveal || !hasPlayedStatsReveal
                hasPlayedStatsReveal = true
                renderDetail(detail, animateReveal = shouldReveal)
            }
        }
    }

    private fun renderDetail(detail: ListeningStatsDetail, animateReveal: Boolean) {
        val overview = detail.overview
        val opensText = overview.appOpenCount.toString()
        val completedText = overview.totalCompleteCount.toString()
        val durationText = ListeningStatsFormatter.formatDetailedDuration(overview.totalListenMs)
        val uniqueText = "${overview.uniqueTracksPlayed} 首"

        if (animateReveal) {
            binding.tvStatAppOpens.revealText(
                newText = opensText,
                tone = CairnBlockRevealTextView.BlockTone.ACCENT,
                startDelayMs = 0L,
                durationMs = 380L
            )
            binding.tvStatCompleted.revealText(
                newText = completedText,
                tone = CairnBlockRevealTextView.BlockTone.ACCENT,
                startDelayMs = 60L,
                durationMs = 380L
            )
            binding.tvStatDuration.revealText(
                newText = durationText,
                tone = CairnBlockRevealTextView.BlockTone.SUBTLE,
                startDelayMs = 110L,
                durationMs = 340L
            )
            binding.tvStatUniqueTracks.revealText(
                newText = uniqueText,
                tone = CairnBlockRevealTextView.BlockTone.SUBTLE,
                startDelayMs = 160L,
                durationMs = 340L
            )
        } else {
            binding.tvStatAppOpens.setTextImmediate(opensText)
            binding.tvStatCompleted.setTextImmediate(completedText)
            binding.tvStatDuration.setTextImmediate(durationText)
            binding.tvStatUniqueTracks.setTextImmediate(uniqueText)
        }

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
            tvSubtitle.text = rankItem.track.artist.ifBlank { "未知艺术家" }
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
