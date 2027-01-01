package com.litho.cairn.ui.home

import android.content.res.ColorStateList
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import com.google.android.material.tabs.TabLayout
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.databinding.ItemChartCardBinding
import com.litho.cairn.flavor.PluginExecutionException
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.theme.CairnTypography
import com.litho.cairn.ui.common.TrackActionsHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Only load the selected chart, including when a provider returns titles without tracks. */
internal class HomeCharts(
    private val binding: ItemChartCardBinding,
    private val locator: CairnServiceLocator,
    private val scope: CoroutineScope
) {
    private val context = binding.root.context
    private val engine = locator.flavorCapabilities.onlineSourceEngine
    private val songs = HomeSongs(binding.tracks, locator, scope)
    private var charts = emptyList<PluginChart>()
    private var index = 0
    private var loadedDay: Long? = null
    private var detailJob: Job? = null
    private var suppressingTabEvents = false

    private val tabListener = object : TabLayout.OnTabSelectedListener {
        override fun onTabSelected(tab: TabLayout.Tab) {
            if (suppressingTabEvents) return
            val pos = tab.position
            if (pos in charts.indices && pos != index) {
                select(pos)
            }
        }

        override fun onTabUnselected(tab: TabLayout.Tab) = Unit
        override fun onTabReselected(tab: TabLayout.Tab) = Unit
    }

    init {
        binding.chartTabLayout.addOnTabSelectedListener(tabListener)
        restyleTabs()
    }

    suspend fun refresh(day: Long) {
        val result = try {
            engine.getCharts()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        currentCoroutineContext().ensureActive()
        val previous = charts.getOrNull(index)
        val available = result.filter { it.title.isNotBlank() }
        if (loadedDay == day && available == charts && binding.tracks.childCount > 0) return
        loadedDay = day
        charts = available
        binding.root.isVisible = charts.isNotEmpty()
        if (charts.isEmpty()) {
            clear()
            suppressingTabEvents = true
            binding.chartTabLayout.removeAllTabs()
            suppressingTabEvents = false
            return
        }
        val savedIndex = charts.indexOfFirst { it.platform == previous?.platform && it.id == previous.id }
            .coerceAtLeast(0)
        rebuildTabs(savedIndex)
        select(savedIndex)
    }

    private fun rebuildTabs(selectedPosition: Int) {
        val tabs = binding.chartTabLayout
        suppressingTabEvents = true
        tabs.removeAllTabs()
        charts.forEachIndexed { pos, chart ->
            tabs.addTab(tabs.newTab().setText(chart.title), pos == selectedPosition)
        }
        suppressingTabEvents = false
        tabs.isVisible = charts.isNotEmpty()
        restyleTabs()
        CairnTypography.applyToHierarchy(tabs)
    }

    fun restyleTabs() {
        val tabs = binding.chartTabLayout
        val primary = CairnTheme.color(context, R.color.cairn_primary)
        val secondary = CairnTheme.color(context, R.color.cairn_text_secondary)
        tabs.setSelectedTabIndicatorColor(primary)
        tabs.setTabTextColors(secondary, primary)
        tabs.tabRippleColor = ColorStateList.valueOf(ColorUtils.setAlphaComponent(primary, 0x24))
    }

    fun clear() {
        detailJob?.cancel()
        songs.bind(emptyList())
    }

    private fun select(position: Int): Unit = with(binding) {
        clear()
        index = position
        val chart = charts[position]
        if (chartTabLayout.selectedTabPosition != position) {
            suppressingTabEvents = true
            chartTabLayout.getTabAt(position)?.select()
            suppressingTabEvents = false
        }
        open.isVisible = false
        status.setText(R.string.home_chart_loading)
        status.isVisible = true
        detailJob = scope.launch {
            var message = context.getString(R.string.home_chart_empty)
            val tracks = try {
                chart.tracks.ifEmpty { engine.getChartDetail(chart) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = (e as? PluginExecutionException)?.userMessage ?: context.getString(R.string.home_chart_failure)
                emptyList()
            }
            ensureActive()
            status.isVisible = tracks.isEmpty()
            status.text = message
            open.isVisible = true
            open.setText(if (tracks.isEmpty()) R.string.home_chart_retry else R.string.home_chart_open)
            open.contentDescription = open.text
            open.setOnClickListener {
                if (tracks.isEmpty()) {
                    select(position)
                } else {
                    TrackActionsHelper.showTrackListSheet(
                        context, scope, chart.title, tracks,
                        allowSaveAsLocalPlaylist = true,
                        showRank = true
                    )
                }
            }
            songs.bind(tracks, limit = 3)
        }
    }

    fun updatePlayback() = songs.updatePlayback()
}
