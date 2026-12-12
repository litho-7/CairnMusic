package com.litho.cairn.ui.player

import android.os.Bundle
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.recyclerview.widget.LinearLayoutManager
import com.litho.cairn.R
import com.litho.cairn.core.CairnServiceLocator
import com.litho.cairn.databinding.ActivityPlayerBinding
import com.litho.cairn.player.PlaybackUiState
import com.litho.cairn.ui.common.TrackActionsHelper
import com.litho.cairn.ui.common.formatDurationMs
import kotlinx.coroutines.launch

class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var locator: CairnServiceLocator
    private lateinit var lyricsAdapter: LyricsAdapter

    private var isSeeking = false
    private var showingLyrics = false
    private var lastLoadedTrackId: String? = null
    private var lastLyricsHash: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.playerRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        locator = CairnServiceLocator.get(this)
        locator.playbackController.ensureConnected()

        setupToolbar()
        setupLyricsView()
        setupControls()
        observeState()
    }

    private fun setupToolbar() {
        binding.playerToolbar.setNavigationOnClickListener { finish() }
    }

    private fun setupLyricsView() {
        lyricsAdapter = LyricsAdapter { line ->
            val lyrics = locator.playbackController.state.value.lyrics
            if (lyrics.isSynced) {
                locator.playbackController.seekTo(line.timestampMs)
            }
        }
        binding.lyricsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.lyricsRecyclerView.adapter = lyricsAdapter

        binding.coverCard.setOnClickListener { toggleLyricsPanel() }
        binding.textCurrentLyricPreview.setOnClickListener { toggleLyricsPanel() }
        binding.btnToggleLyrics.setOnClickListener { toggleLyricsPanel() }
    }

    private fun toggleLyricsPanel() {
        showingLyrics = !showingLyrics
        binding.coverCard.visibility = if (showingLyrics) View.GONE else View.VISIBLE
        binding.lyricsContainer.visibility = if (showingLyrics) View.VISIBLE else View.GONE
        binding.textCurrentLyricPreview.visibility = if (showingLyrics) View.INVISIBLE else View.VISIBLE
        val tintRes = if (showingLyrics) R.color.cairn_secondary else R.color.cairn_text_secondary
        binding.btnToggleLyrics.imageTintList = ContextCompat.getColorStateList(this, tintRes)
    }

    private fun setupControls() {
        binding.fabPlayPause.setOnClickListener { locator.playbackController.togglePlayPause() }
        binding.btnNext.setOnClickListener { locator.playbackController.skipToNext() }
        binding.btnPrev.setOnClickListener { locator.playbackController.skipToPrevious() }
        binding.btnRepeat.setOnClickListener { locator.playbackController.cycleRepeatMode() }
        binding.btnShuffle.setOnClickListener { locator.playbackController.toggleShuffle() }

        binding.btnFavorite.setOnClickListener {
            val track = locator.playbackController.state.value.currentTrack ?: return@setOnClickListener
            lifecycleScope.launch {
                val nowFav = locator.repository.toggleFavorite(track)
                Toast.makeText(
                    this@PlayerActivity,
                    if (nowFav) "已加入我喜欢的音乐" else "已取消喜欢",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.btnAddPlaylist.setOnClickListener {
            val track = locator.playbackController.state.value.currentTrack ?: return@setOnClickListener
            TrackActionsHelper.showAddToPlaylistDialog(this, lifecycleScope, track)
        }

        binding.btnStatusBarLyric.setOnClickListener {
            val enabled = locator.statusBarLyricController.toggle()
            Toast.makeText(
                this,
                if (enabled) "已开启状态栏歌词（Flyme 协议）" else "已关闭状态栏歌词",
                Toast.LENGTH_SHORT
            ).show()
        }

        binding.btnQueue.setOnClickListener {
            val queue = locator.playbackController.state.value.queue
            TrackActionsHelper.showTrackListSheet(
                context = this,
                scope = lifecycleScope,
                title = getString(R.string.title_queue),
                tracks = queue,
                onPlayAll = { _, index -> locator.playbackController.playQueueIndex(index) }
            )
        }

        binding.playerSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.textElapsed.text = formatDurationMs(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
                seekBar?.let { locator.playbackController.seekTo(it.progress.toLong()) }
            }
        })
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    locator.playbackController.state.collect { state ->
                        renderPlaybackState(state)
                    }
                }
                launch {
                    locator.repository.favoriteIds.collect { favIds ->
                        updateFavoriteButton(locator.playbackController.state.value.currentTrack?.id, favIds)
                    }
                }
                launch {
                    locator.statusBarLyricController.enabledFlow.collect { enabled ->
                        binding.btnStatusBarLyric.text = if (enabled) "状态栏歌词：开" else "状态栏歌词：关"
                    }
                }
            }
        }
    }

    private fun renderPlaybackState(state: PlaybackUiState) {
        val track = state.currentTrack
        binding.playerTitle.text = track?.title ?: getString(R.string.not_playing)
        binding.playerArtist.text = track?.let { "${it.artist} · ${it.album}" }.orEmpty()
        binding.playerOnlineBadge.visibility = if (track?.isOnline == true) View.VISIBLE else View.GONE
        binding.playerToolbar.title = if (track?.isOnline == true) {
            "音源：${track.pluginId.orEmpty()}"
        } else {
            getString(R.string.app_name)
        }

        if (track?.id != lastLoadedTrackId) {
            lastLoadedTrackId = track?.id
            locator.artworkLoader.loadInto(binding.playerCover, track, sizePx = 640)
            updateFavoriteButton(track?.id, locator.repository.favoriteIds.value)
        }

        binding.fabPlayPause.setImageResource(if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)

        val duration = state.durationMs.coerceAtLeast(1L).toInt()
        binding.playerSeekBar.max = duration
        binding.textDuration.text = formatDurationMs(state.durationMs)
        if (!isSeeking) {
            binding.playerSeekBar.progress = state.positionMs.toInt().coerceIn(0, duration)
            binding.textElapsed.text = formatDurationMs(state.positionMs)
        }

        val repeatIcon = if (state.repeatMode == Player.REPEAT_MODE_ONE) {
            R.drawable.ic_repeat_one
        } else {
            R.drawable.ic_repeat
        }
        binding.btnRepeat.setImageResource(repeatIcon)
        binding.btnRepeat.imageTintList = ContextCompat.getColorStateList(
            this,
            if (state.repeatMode != Player.REPEAT_MODE_OFF) R.color.cairn_secondary else R.color.cairn_text_secondary
        )
        binding.btnShuffle.imageTintList = ContextCompat.getColorStateList(
            this,
            if (state.shuffleEnabled) R.color.cairn_secondary else R.color.cairn_text_secondary
        )

        // Update lyrics
        val lyricsHash = state.lyrics.hashCode()
        if (lyricsHash != lastLyricsHash) {
            lastLyricsHash = lyricsHash
            lyricsAdapter.submitLyrics(state.lyrics.lines)
            binding.textNoLyrics.visibility = if (state.lyrics.isEmpty) View.VISIBLE else View.GONE
        }

        val activeIndex = state.lyrics.findActiveIndex(state.positionMs)
        val activeLine = state.lyrics.lines.getOrNull(activeIndex)
        binding.textCurrentLyricPreview.text = activeLine?.text ?: if (state.lyrics.isEmpty) "点击封面查看歌词" else ""

        if (lyricsAdapter.setActiveIndex(activeIndex) && showingLyrics && activeIndex >= 0) {
            binding.lyricsRecyclerView.smoothScrollToPosition(activeIndex)
        }

        state.lastError?.let { error ->
            Toast.makeText(this, error, Toast.LENGTH_SHORT).show()
            locator.playbackController.clearError()
        }
    }

    private fun updateFavoriteButton(trackId: String?, favIds: Set<String>) {
        val isFav = trackId != null && favIds.contains(trackId)
        binding.btnFavorite.setImageResource(if (isFav) R.drawable.ic_favorite else R.drawable.ic_favorite_border)
        binding.btnFavorite.imageTintList = ContextCompat.getColorStateList(
            this,
            if (isFav) R.color.cairn_favorite_active else R.color.cairn_text_secondary
        )
    }
}
