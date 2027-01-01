package com.litho.cairn.ui.home

import android.view.View
import androidx.core.view.isVisible
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.PluginChart
import com.litho.cairn.databinding.ItemChartCardBinding
import com.litho.cairn.flavor.PluginExecutionException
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

    init {
        binding.previous.setOnClickListener { select((index + charts.size - 1) % charts.size) }
        binding.next.setOnClickListener { select((index + 1) % charts.size) }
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
            return
        }
        val savedIndex = charts.indexOfFirst { it.platform == previous?.platform && it.id == previous.id }
        select(savedIndex.coerceAtLeast(0))
    }

    fun clear() {
        detailJob?.cancel()
        locator.artworkLoader.cancelLoad(binding.chartCover)
        binding.chartCover.isVisible = false
        songs.bind(emptyList())
    }

    private fun select(position: Int): Unit = with(binding) {
        clear()
        index = position
        val chart = charts[position]
        previous.isVisible = charts.size > 1
        next.isVisible = charts.size > 1
        binding.position.isVisible = charts.size > 1
        binding.position.text = context.getString(R.string.home_chart_position, index + 1, charts.size)
        chartTitle.text = chart.title
        chartSubtitle.text = chart.platformName
        if (!chart.coverUrl.isNullOrBlank()) {
            chartCover.isVisible = true
            locator.artworkLoader.loadInto(chartCover, chart.coverUrl, sizePx = 128, onBitmapLoaded = {
                chartCover.isVisible = it != null
            })
        }
        open.visibility = View.INVISIBLE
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
                    TrackActionsHelper.showTrackListSheet(context, scope, chart.title, tracks,
                        allowSaveAsLocalPlaylist = true)
                }
            }
            songs.bind(tracks, limit = 3)
        }
    }

    fun updatePlayback() = songs.updatePlayback()
}
