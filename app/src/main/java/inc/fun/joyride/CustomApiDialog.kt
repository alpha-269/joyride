package inc.`fun`.joyride

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import inc.`fun`.joyride.art.dp
import inc.`fun`.joyride.skydive.CustomApiClient
import inc.`fun`.joyride.skydive.CustomApiConfig
import kotlinx.coroutines.*
import java.util.Locale

internal object CustomApiDialog {
    private val textPrimary = 0xffe6e6e6.toInt()
    private val textMuted = 0xffa1a1a6.toInt()
    private val accentBlue = 0xff67b3ff.toInt()
    private val fieldBg = 0xff1c1c20.toInt()
    private val fieldStroke = 0x33ffffff
    private val chipBg = 0xff26262b.toInt()
    private val okGreen = 0xff6ee7b7.toInt()
    private val errRed = 0xfffca5a5.toInt()

    fun showConfigDialog(
        context: Context,
        initial: CustomApiConfig?,
        showUseChatGpt: Boolean,
        onSaved: (CustomApiConfig) -> Unit,
        onUseChatGpt: () -> Unit,
    ): AlertDialog {
        val current = initial?.normalized() ?: CustomApiConfig(
            baseUrl = CustomApiConfig.OPENROUTER_BASE_URL,
            apiKey = "",
            modelSlug = "",
            thinkingEnabled = true,
            thinkingEffort = "medium",
            visionEnabled = true,
        )

        var selectedEffort = CustomApiConfig.normalizeEffort(current.thinkingEffort)
        var keyVisible = false
        var testJob: Job? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(14), context.dp(20), context.dp(8))
        }

        // Quick preset chips.
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }

        val urlInput = styledInput(
            context,
            current.baseUrl.ifBlank { CustomApiConfig.OPENROUTER_BASE_URL },
            "https://openrouter.ai/api/v1",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
        )
        val keyInput = styledInput(
            context,
            current.apiKey,
            "sk-or-v1-...",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
        val modelInput = styledInput(
            context,
            current.modelSlug,
            "anthropic/claude-sonnet-4 or deepseek/deepseek-r1",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        )

        val thinkingSwitch = Switch(context).apply {
            text = context.getString(R.string.openrouter_thinking)
            isChecked = current.thinkingEnabled
            setTextColor(textPrimary)
            textSize = 15f
        }

        val visionSwitch = Switch(context).apply {
            text = context.getString(R.string.vision_toggle)
            isChecked = current.visionEnabled
            setTextColor(textPrimary)
            textSize = 15f
        }

        val ttsSwitch = Switch(context).apply {
            text = context.getString(R.string.tts_toggle)
            isChecked = current.ttsEnabled
            setTextColor(textPrimary)
            textSize = 15f
        }

        val effortContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
            visibility = if (thinkingSwitch.isChecked) View.VISIBLE else View.GONE
        }
        val effortButtons = mutableMapOf<String, Button>()

        fun refreshEffortButtons() {
            effortButtons.forEach { (level, btn) ->
                val active = level == selectedEffort
                btn.setTextColor(if (active) Color.BLACK else textPrimary)
                btn.background = pillDrawable(context, if (active) accentBlue else chipBg)
            }
        }

        CustomApiConfig.EFFORT_LEVELS.forEachIndexed { idx, level ->
            val btn = chipButton(context, level.replaceFirstChar { it.titlecase(Locale.ROOT) }) {
                selectedEffort = level
                refreshEffortButtons()
            }
            effortButtons[level] = btn
            effortContainer.addView(
                btn,
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = context.dp(6)
                },
            )
        }
        refreshEffortButtons()

        thinkingSwitch.setOnCheckedChangeListener { _, checked ->
            effortContainer.visibility = if (checked) View.VISIBLE else View.GONE
        }

        val openRouterChip = chipButton(context, "OpenRouter") {
            urlInput.setText(CustomApiConfig.OPENROUTER_BASE_URL)
            thinkingSwitch.isChecked = true
            if (modelInput.text.isBlank()) modelInput.requestFocus()
        }
        val openAiChip = chipButton(context, "OpenAI") {
            urlInput.setText(CustomApiConfig.OPENAI_BASE_URL)
            thinkingSwitch.isChecked = false
        }
        presetRow.addView(openRouterChip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        presetRow.addView(
            openAiChip,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(8) },
        )

        root.addView(fieldLabel(context, context.getString(R.string.presets_label)))
        root.addView(presetRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })

        root.addView(fieldLabel(context, context.getString(R.string.base_url_label)))
        root.addView(urlInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })

        root.addView(fieldLabel(context, context.getString(R.string.api_key_label)))
        val keyRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val showHideBtn = chipButton(context, "Show") { btn ->
            keyVisible = !keyVisible
            val sel = keyInput.selectionEnd
            keyInput.inputType = InputType.TYPE_CLASS_TEXT or
                if (keyVisible) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                else InputType.TYPE_TEXT_VARIATION_PASSWORD
            if (sel >= 0) keyInput.setSelection(minOf(sel, keyInput.text.length))
            btn.text = if (keyVisible) "Hide" else "Show"
        }
        keyRow.addView(keyInput, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        keyRow.addView(
            showHideBtn,
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(8) },
        )
        root.addView(keyRow, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })

        root.addView(fieldLabel(context, context.getString(R.string.model_slug_label)))
        root.addView(modelInput, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })

        root.addView(thinkingSwitch, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(8) })
        root.addView(effortContainer, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })

        root.addView(visionSwitch, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(
            TextView(context).apply {
                text = context.getString(R.string.vision_hint)
                textSize = 12f
                setTextColor(textMuted)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = context.dp(2)
                bottomMargin = context.dp(10)
            },
        )
        root.addView(ttsSwitch, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(12) })

        val statusView = TextView(context).apply {
            textSize = 13f
            setTextColor(textMuted)
            visibility = View.GONE
        }

        fun readFormConfig() = CustomApiConfig(
            baseUrl = urlInput.text.toString(),
            apiKey = keyInput.text.toString(),
            modelSlug = modelInput.text.toString(),
            thinkingEnabled = thinkingSwitch.isChecked,
            thinkingEffort = selectedEffort,
            visionEnabled = visionSwitch.isChecked,
            ttsEnabled = ttsSwitch.isChecked,
        ).normalized()

        val testBtn = chipButton(context, context.getString(R.string.test_connection)) { btn ->
            val cfg = readFormConfig()
            testJob?.cancel()
            statusView.visibility = View.VISIBLE
            statusView.setTextColor(textMuted)
            statusView.text = context.getString(R.string.testing_connection)
            btn.isEnabled = false
            testJob = scope.launch {
                val check = withContext(Dispatchers.IO) {
                    runCatching { CustomApiClient.testConnection(cfg) }
                        .getOrElse { CustomApiClient.ConnectionCheck(false, it.message ?: "Connection failed") }
                }
                btn.isEnabled = true
                statusView.setTextColor(if (check.ok) okGreen else errRed)
                statusView.text = check.summary
            }
        }
        root.addView(testBtn, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { bottomMargin = context.dp(8) })
        root.addView(statusView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val scroller = ScrollView(context).apply { addView(root) }

        val builder = AlertDialog.Builder(context)
            .setTitle(R.string.custom_api_title)
            .setView(scroller)
            .setPositiveButton(R.string.save_action, null)
            .setNegativeButton(android.R.string.cancel, null)
        if (showUseChatGpt) {
            builder.setNeutralButton(R.string.use_chatgpt) { _, _ -> onUseChatGpt() }
        }

        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cfg = readFormConfig()
                val err = when {
                    !CustomApiConfig.isValidBaseUrl(cfg.baseUrl) -> "Enter a valid http:// or https:// Base URL."
                    cfg.apiKey.isBlank() -> "Enter an API key."
                    cfg.modelSlug.isBlank() -> "Type a model slug (for example: anthropic/claude-sonnet-4)."
                    else -> null
                }
                if (err != null) {
                    statusView.visibility = View.VISIBLE
                    statusView.setTextColor(errRed)
                    statusView.text = err
                    return@setOnClickListener
                }
                dialog.dismiss()
                onSaved(cfg)
            }
        }
        dialog.setOnDismissListener {
            testJob?.cancel()
            scope.cancel()
        }
        dialog.show()
        return dialog
    }

    fun showTaskPromptDialog(
        context: Context,
        configSummary: String,
        watch: Boolean = false,
        onStartSpeech: ((EditText) -> Unit)?,
        onSubmit: (String) -> Unit,
        onCancel: () -> Unit,
    ): Pair<AlertDialog, EditText> {
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(8))
        }
        layout.addView(
            TextView(context).apply {
                text = configSummary
                textSize = 12f
                setTextColor(accentBlue)
            },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = context.dp(10) },
        )
        val input = styledInput(
            context,
            "",
            context.getString(if (watch) R.string.watch_hint else R.string.ask_joy_hint),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
        ).apply {
            minLines = 2
            maxLines = 5
            isSingleLine = false
            gravity = Gravity.TOP or Gravity.START
        }
        layout.addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val errorLabel = TextView(context).apply {
            textSize = 13f
            setTextColor(errRed)
            visibility = View.GONE
        }
        layout.addView(errorLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(6) })

        val builder = AlertDialog.Builder(context)
            .setTitle(if (watch) R.string.watch_title else R.string.ask_joy_title)
            .setView(layout)
            .setPositiveButton(if (watch) R.string.start_watch else R.string.run_task, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> onCancel() }

        val speechAvailable = onStartSpeech != null &&
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(context.packageManager) != null
        if (speechAvailable) {
            builder.setNeutralButton(R.string.voice_input, null)
        }

        var submitted = false
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val prompt = input.text.toString().trim()
                if (!watch && prompt.isEmpty()) {
                    errorLabel.visibility = View.VISIBLE
                    errorLabel.text = "Type or dictate a task for Joy."
                    return@setOnClickListener
                }
                submitted = true
                dialog.dismiss()
                onSubmit(prompt)
            }
            if (speechAvailable) {
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    onStartSpeech?.invoke(input)
                }
            }
        }
        dialog.setOnCancelListener { if (!submitted) onCancel() }
        dialog.show()
        return dialog to input
    }

    private fun fieldLabel(context: Context, text: String) = TextView(context).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setTextColor(textMuted)
        setPadding(0, 0, 0, context.dp(4))
    }

    private fun styledInput(context: Context, initial: String, hintText: String, type: Int) = EditText(context).apply {
        setText(initial)
        hint = hintText
        inputType = type
        setTextColor(textPrimary)
        setHintTextColor(0xff6b6b72.toInt())
        textSize = 15f
        setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        background = GradientDrawable().apply {
            cornerRadius = context.dp(12).toFloat()
            setColor(fieldBg)
            setStroke(maxOf(1, context.dp(1)), fieldStroke)
        }
    }

    private fun chipButton(context: Context, label: String, onClick: (Button) -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setTextColor(textPrimary)
        minHeight = context.dp(36)
        minimumHeight = context.dp(36)
        minWidth = 0
        minimumWidth = 0
        setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
        background = pillDrawable(context, chipBg)
        setOnClickListener { onClick(this) }
    }

    private fun pillDrawable(context: Context, fill: Int) = GradientDrawable().apply {
        cornerRadius = context.dp(18).toFloat()
        setColor(fill)
    }
}
