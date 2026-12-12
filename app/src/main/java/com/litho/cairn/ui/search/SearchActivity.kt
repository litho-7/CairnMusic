package com.litho.cairn.ui.search

import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ActivitySearchBinding
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.TrackAdapter
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import com.litho.cairn.ui.me.MeFragment
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Dedicated search screen: toolbar holds the search input; below shows search history
 * when empty, or live local + plugin results when typing.
 */
class SearchActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySearchBinding
    private lateinit var locator: CairnServiceLocator
    private lateinit var adapter: TrackAdapter

    private var searchJob: Job? = null
    private var currentResults: List<Track> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        locator = CairnServiceLocator.get(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootSearch) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.recyclerResults.updatePadding(bottom = bars.bottom)
            insets
        }

        adapter = TrackAdapter(
            artworkLoader = locator.artworkLoader,
            onTrackClick = { _, index ->
                val keyword = binding.editSearch.text?.toString()?.trim().orEmpty()
                if (keyword.isNotEmpty()) saveHistoryKeyword(keyword)
                locator.playbackController.playTracks(currentResults, index)
            },
            onTrackMoreClick = { anchor, track ->
                TrackActionsHelper.showTrackOverflowMenu(
                    context = this,
                    anchor = anchor,
                    scope = lifecycleScope,
                    track = track
                )
            }
        )

        binding.recyclerResults.layoutManager = LinearLayoutManager(this)
        binding.recyclerResults.adapter = adapter

        binding.btnBack.setOnClickListener { finish() }
        binding.btnClear.setOnClickListener {
            binding.editSearch.text?.clear()
        }
        binding.btnClearHistory.setOnClickListener {
            clearHistory()
        }

        binding.editSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString()?.trim().orEmpty()
                binding.btnClear.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
                onQueryChanged(query, immediateOnline = false)
            }
        })

        binding.editSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val query = binding.editSearch.text?.toString()?.trim().orEmpty()
                if (query.isNotEmpty()) {
                    saveHistoryKeyword(query)
                    onQueryChanged(query, immediateOnline = true)
                    hideKeyboard()
                }
                true
            } else false
        }

        if (locator.flavorCapabilities.isOnlineEnabled) {
            lifecycleScope.launch {
                locator.flavorCapabilities.onlineSourceEngine.reloadPlugins()
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                locator.playbackController.state.collect { state ->
                    adapter.setActiveTrackId(state.currentTrack?.id)
                }
            }
        }

        renderHistory()
        focusSearchInput()
    }

    private fun onQueryChanged(query: String, immediateOnline: Boolean) {
        searchJob?.cancel()
        if (query.isEmpty()) {
            binding.searchProgress.visibility = View.GONE
            binding.resultsContainer.visibility = View.GONE
            binding.historyContainer.visibility = View.VISIBLE
            currentResults = emptyList()
            adapter.submitList(emptyList())
            renderHistory()
            return
        }

        binding.historyContainer.visibility = View.GONE
        binding.resultsContainer.visibility = View.VISIBLE

        val localMatches = locator.repository.searchLocalTracks(query)
        currentResults = localMatches
        adapter.submitList(localMatches)
        updateEmptyResultState(query, localMatches, isSearchingOnline = false)

        val hasEnabledPlugins = locator.flavorCapabilities.isOnlineEnabled &&
            locator.flavorCapabilities.onlineSourceEngine.plugins.value.any { it.enabled }

        if (!hasEnabledPlugins) return

        searchJob = lifecycleScope.launch {
            if (!immediateOnline) delay(400)
            binding.searchProgress.visibility = View.VISIBLE
            val report = locator.flavorCapabilities.onlineSourceEngine.searchWithReport(query)
            val merged = (localMatches + report.tracks).distinctBy { it.id }
            currentResults = merged
            adapter.submitList(merged)
            binding.searchProgress.visibility = View.GONE
            updateEmptyResultState(query, merged, isSearchingOnline = false)
            if (report.errors.isNotEmpty()) {
                val firstErr = report.errors.first()
                Toast.makeText(
                    this@SearchActivity,
                    "${firstErr.pluginName}：${firstErr.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun updateEmptyResultState(query: String, results: List<Track>, isSearchingOnline: Boolean) {
        if (results.isEmpty() && !isSearchingOnline) {
            binding.textEmptyResult.text = getString(R.string.search_empty_result, query)
            binding.textEmptyResult.visibility = View.VISIBLE
        } else {
            binding.textEmptyResult.visibility = View.GONE
        }
    }

    private fun renderHistory() {
        val history = loadHistory()
        binding.chipGroupHistory.removeAllViews()
        binding.textEmptyHistory.visibility = if (history.isEmpty()) View.VISIBLE else View.GONE
        binding.btnClearHistory.visibility = if (history.isEmpty()) View.GONE else View.VISIBLE

        for (keyword in history) {
            val chip = Chip(this).apply {
                text = keyword
                isCheckable = false
                setOnClickListener {
                    binding.editSearch.setText(keyword)
                    binding.editSearch.setSelection(keyword.length)
                    saveHistoryKeyword(keyword)
                    onQueryChanged(keyword, immediateOnline = true)
                    hideKeyboard()
                }
            }
            binding.chipGroupHistory.addView(chip)
        }
    }

    private fun loadHistory(): List<String> {
        val raw = getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SEARCH_HISTORY, "")
            .orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").filter { it.isNotBlank() }
    }

    private fun saveHistoryKeyword(keyword: String) {
        val current = loadHistory().toMutableList()
        current.removeAll { it.equals(keyword, ignoreCase = true) }
        current.add(0, keyword)
        val trimmed = current.take(MAX_HISTORY_ITEMS)
        getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SEARCH_HISTORY, trimmed.joinToString("\n"))
            .apply()
    }

    private fun clearHistory() {
        getSharedPreferences(MeFragment.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_SEARCH_HISTORY)
            .apply()
        renderHistory()
    }

    private fun focusSearchInput() {
        binding.editSearch.requestFocus()
        binding.editSearch.postDelayed({
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(binding.editSearch, InputMethodManager.SHOW_IMPLICIT)
        }, 120)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.editSearch.windowToken, 0)
    }

    companion object {
        private const val KEY_SEARCH_HISTORY = "search_history"
        private const val MAX_HISTORY_ITEMS = 12
    }
}
