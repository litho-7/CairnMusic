package com.litho.cairn.plugin

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.litho.cairn.databinding.ActivityTextEditorBinding
import com.litho.cairn.theme.CairnTheme
import com.litho.cairn.ui.common.CairnMotion
import com.litho.cairn.ui.common.enableSeamlessEdgeToEdge
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TextEditorActivity : AppCompatActivity() {

    private lateinit var binding: ActivityTextEditorBinding
    private var resultToken: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableSeamlessEdgeToEdge()
        CairnMotion.configureSlidePageTarget(this)
        binding = ActivityTextEditorBinding.inflate(layoutInflater)
        setContentView(binding.root)
        CairnTheme.markAmbientHost(binding.editorRoot)

        ViewCompat.setOnApplyWindowInsetsListener(binding.editorRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.appBarLayout.updatePadding(top = bars.top)
            binding.editorRoot.updatePadding(bottom = maxOf(bars.bottom, ime.bottom))
            insets
        }

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "编辑" }
        val hint = intent.getStringExtra(EXTRA_HINT).orEmpty()
        val actionLabel = intent.getStringExtra(EXTRA_ACTION_LABEL).orEmpty().ifBlank { "完成" }
        val requestToken = intent.getStringExtra(EXTRA_CONTENT_TOKEN)
        val initialText = requestToken?.let { payloadStore.remove(it) }.orEmpty()

        binding.editorToolbar.title = title
        binding.btnEditorDone.text = actionLabel
        binding.editorToolbar.setNavigationOnClickListener { finish() }

        binding.editorInput.apply {
            isSingleLine = false
            filters = emptyArray()
            setHorizontallyScrolling(false)
            this.hint = hint
            setText(initialText)
            setSelection(text?.length ?: 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) = updateStatus(s)
            })
        }
        updateStatus(binding.editorInput.text)

        binding.btnEditorDone.setOnClickListener {
            val token = UUID.randomUUID().toString()
            payloadStore[token] = binding.editorInput.text?.toString().orEmpty()
            resultToken = token
            setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_RESULT_TOKEN, token))
            finish()
        }
    }

    private fun updateStatus(text: CharSequence?) {
        val len = text?.length ?: 0
        val lines = if (len == 0) 0 else text!!.count { it == '\n' } + 1
        binding.textEditorStatus.text = "$lines 行 · $len 字符"
    }

    override fun finish() {
        super.finish()
        CairnMotion.finishSlidePage(this)
    }

    companion object {
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_HINT = "extra_hint"
        private const val EXTRA_ACTION_LABEL = "extra_action_label"
        private const val EXTRA_CONTENT_TOKEN = "extra_content_token"
        private const val EXTRA_RESULT_TOKEN = "extra_result_token"

        private val payloadStore = ConcurrentHashMap<String, String>()

        fun createIntent(
            context: Context,
            title: String,
            hint: String,
            initialText: String,
            actionLabel: String = "完成"
        ): Intent {
            val token = UUID.randomUUID().toString()
            payloadStore[token] = initialText
            return Intent(context, TextEditorActivity::class.java)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_HINT, hint)
                .putExtra(EXTRA_ACTION_LABEL, actionLabel)
                .putExtra(EXTRA_CONTENT_TOKEN, token)
        }

        fun consumeResultText(data: Intent?): String? {
            val token = data?.getStringExtra(EXTRA_RESULT_TOKEN) ?: return null
            return payloadStore.remove(token)
        }
    }
}
