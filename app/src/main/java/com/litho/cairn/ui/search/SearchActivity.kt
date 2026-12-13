package com.litho.cairn.ui.search

import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipDrawable
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.data.model.MusicPlatform
import com.litho.cairn.data.model.Track
import com.litho.cairn.databinding.ActivitySearchBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnFeedback
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.MiniPlayerBinder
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
    private lateinit var miniPlayerBinder: MiniPlayerBinder

    private var searchJob: Job? = null
    private var currentResults: List<Track> = emptyList()
    private var selectedPlatform: String? = null
    private var isShowingResults = false
    private var isImeAnimating = false
    private var navBarBottom = 0

    override fun onResume() {
        super.onResume()
        // A keyboard animation interrupted while stopped never reports its end.
        isImeAnimating = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivitySearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.snackbarHost)

        locator = CairnServiceLocator.get(this)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootSearch) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            navBarBottom = bars.bottom
            val miniVisible = binding.miniPlayer.miniPlayerCard.visibility == View.VISIBLE
            val imeVisible = ime.bottom > bars.bottom

            binding.appBarLayout.updatePadding(top = bars.top)
            // During a keyboard animation the final inset is already reported here; the frames of
            // [onProgress] below apply it instead, so the content stays glued to the moving keyboard.
            if (!isImeAnimating) {
                applyKeyboardPadding(if (imeVisible) ime.bottom else 0, miniVisible)
            }
            insets
        }
        ViewCompat.setWindowInsetsAnimationCallback(
            binding.rootSearch,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_STOP) {
                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    isImeAnimating = true
                }

                override fun onStart(
                    animation: WindowInsetsAnimationCompat,
                    bounds: WindowInsetsAnimationCompat.BoundsCompat
                ): WindowInsetsAnimationCompat.BoundsCompat {
                    val max = bounds.upperBound
                    return WindowInsetsAnimationCompat.BoundsCompat(max, max)
                }

                override fun onProgress(
                    insets: WindowInsetsCompat,
                    runningAnimations: MutableList<WindowInsetsAnimationCompat>
                ): WindowInsetsCompat {
                    val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
                    val miniVisible = binding.miniPlayer.miniPlayerCard.visibility == View.VISIBLE
                    applyKeyboardPadding(imeBottom, miniVisible)
                    return insets
                }

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    isImeAnimating = false
                    ViewCompat.requestApplyInsets(binding.rootSearch)
                }
            }
        )

        adapter = TrackAdapter(
            artworkLoader = locator.artworkLoader,
            onTrackClick = { track, index, coverView ->
                val keyword = binding.editSearch.text?.toString()?.trim().orEmpty()
                if (keyword.isNotEmpty()) saveHistoryKeyword(keyword)
                hideKeyboard()
                locator.playbackController.playTracks(currentResults, index)
                if (track.isLocal) {
                    TrackActionsHelper.openPlayer(this, coverView)
                }
            },
            onTrackMoreClick = { anchor, track ->
                TrackActionsHelper.showTrackOverflowMenu(
                    context = this,
                    anchor = anchor,
                    scope = lifecycleScope,
                    track = track
                )
            },
            onCancelResolving = {
                locator.playbackController.cancelResolving()
            }
        )

        binding.recyclerResults.layoutManager = LinearLayoutManager(this)
        (binding.recyclerResults.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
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
                CairnMotion.setAlphaVisible(binding.btnClear, visible = query.isNotEmpty(), animate = true)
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
            setupPlatformFilters()
            lifecycleScope.launch {
                locator.flavorCapabilities.onlineSourceEngine.reloadPlugins()
            }
        }

        miniPlayerBinder = MiniPlayerBinder(this, binding.miniPlayer, locator) {
            ViewCompat.requestApplyInsets(binding.rootSearch)
        }
        miniPlayerBinder.bindControls()
        locator.playbackController.ensureConnected()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                locator.playbackController.state.collect { state ->
                    adapter.setActiveTrackId(state.currentTrack?.id)
                    adapter.setResolvingTrackId(state.resolvingTrack?.id)
                    miniPlayerBinder.render(state)
                }
            }
        }

        renderHistory()
        focusSearchInput()
    }

    private fun applyKeyboardPadding(imeBottom: Int, miniVisible: Boolean) {
        if (imeBottom > 0) {
            binding.rootSearch.updatePadding(bottom = imeBottom)
            binding.miniPlayer.miniPlayerContent.updatePadding(bottom = 0)
            binding.recyclerResults.updatePadding(bottom = 0)
        } else {
            binding.rootSearch.updatePadding(bottom = 0)
            if (miniVisible) {
                binding.miniPlayer.miniPlayerContent.updatePadding(bottom = navBarBottom)
                binding.recyclerResults.updatePadding(bottom = 0)
            } else {
                binding.miniPlayer.miniPlayerContent.updatePadding(bottom = 0)
                binding.recyclerResults.updatePadding(bottom = navBarBottom)
            }
        }
    }

    private fun onQueryChanged(query: String, immediateOnline: Boolean) {
        searchJob?.cancel()
        if (query.isEmpty()) {
            CairnMotion.setAlphaVisible(binding.searchProgress, visible = false, animate = true)
            if (isShowingResults) {
                isShowingResults = false
                CairnMotion.beginFadeThrough(binding.contentContainer)
            }
            binding.resultsContainer.visibility = View.GONE
            binding.historyContainer.visibility = View.VISIBLE
            currentResults = emptyList()
            adapter.submitList(emptyList())
            renderHistory()
            return
        }

        if (!isShowingResults) {
            isShowingResults = true
            CairnMotion.beginFadeThrough(binding.contentContainer)
        }
        binding.historyContainer.visibility = View.GONE
        binding.resultsContainer.visibility = View.VISIBLE

        val localMatches = locator.repository.searchLocalTracks(query)
        currentResults = localMatches
        adapter.submitList(localMatches)
        updateEmptyResultState(query, localMatches, isSearchingOnline = false)

        if (!locator.flavorCapabilities.isOnlineEnabled) return

        searchJob = lifecycleScope.launch {
            if (!immediateOnline) delay(400)
            CairnMotion.setAlphaVisible(binding.searchProgress, visible = true, animate = true)
            val report = locator.flavorCapabilities.onlineSourceEngine.searchWithReport(
                keyword = query,
                platform = selectedPlatform
            )
            val merged = (localMatches + report.tracks).distinctBy { it.id }
            currentResults = merged
            adapter.submitList(merged)
            CairnMotion.setAlphaVisible(binding.searchProgress, visible = false, animate = true)
            updateEmptyResultState(query, merged, isSearchingOnline = false)
            if (report.errors.isNotEmpty()) {
                val firstErr = report.errors.first()
                CairnFeedback.show(
                    this@SearchActivity,
                    "${firstErr.sourceName}：${firstErr.message}"
                )
            }
        }
    }

    private fun setupPlatformFilters() {
        binding.platformFilterScroll.visibility = View.VISIBLE
        binding.chipGroupPlatforms.removeAllViews()
        val options = listOf<Pair<String?, String>>(
            null to "全部",
            MusicPlatform.WY to MusicPlatform.displayName(MusicPlatform.WY),
            MusicPlatform.TX to MusicPlatform.displayName(MusicPlatform.TX),
            MusicPlatform.KW to MusicPlatform.displayName(MusicPlatform.KW)
        )
        options.forEachIndexed { idx, (code, label) ->
            val chip = Chip(this).apply {
                id = View.generateViewId()
                setChipDrawable(
                    ChipDrawable.createFromAttributes(
                        this@SearchActivity,
                        null,
                        0,
                        com.google.android.material.R.style.Widget_MaterialComponents_Chip_Choice
                    )
                )
                text = label
                isCheckable = true
                isChecked = idx == 0
                setOnClickListener {
                    selectedPlatform = code
                    val query = binding.editSearch.text?.toString()?.trim().orEmpty()
                    if (query.isNotEmpty()) {
                        onQueryChanged(query, immediateOnline = true)
                    }
                }
            }
            binding.chipGroupPlatforms.addView(chip)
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
                setChipDrawable(
                    ChipDrawable.createFromAttributes(
                        this@SearchActivity,
                        null,
                        0,
                        com.google.android.material.R.style.Widget_MaterialComponents_Chip_Action
                    )
                )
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
        binding.editSearch.post {
            if (!isDestroyed && !isFinishing) {
                WindowCompat.getInsetsController(window, binding.editSearch)
                    .show(WindowInsetsCompat.Type.ime())
            }
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.editSearch.windowToken, 0)
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    override fun onDestroy() {
        if (::miniPlayerBinder.isInitialized) miniPlayerBinder.release()
        if (::binding.isInitialized) {
            androidx.transition.TransitionManager.endTransitions(binding.contentContainer)
            binding.btnClear.animate().cancel()
            binding.searchProgress.animate().cancel()
        }
        super.onDestroy()
    }

    companion object {
        private const val KEY_SEARCH_HISTORY = "search_history"
        private const val MAX_HISTORY_ITEMS = 12
    }
}
