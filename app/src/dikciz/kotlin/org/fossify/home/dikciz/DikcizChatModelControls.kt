package org.fossify.home.dikciz

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.TextWatcher
import android.text.InputType
import android.text.TextUtils
import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.ListPopupWindow
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import org.fossify.home.dikciz.DikcizChatColors.FOREGROUND
import org.fossify.home.dikciz.DikcizChatColors.MUTED

internal class DikcizChatModelControls(
    private val activity: Activity,
    private val conversation: () -> String?,
    private val command: (JSONObject, (JSONObject) -> Unit) -> Unit,
) {
    val view = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
    private val picker = Button(activity).apply {
        contentDescription = "Chat model"
        text = "Choose a model ▾"
        setTextColor(FOREGROUND)
        textSize = 13f
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
        minimumWidth = 0
        minWidth = 0
        backgroundTintList = ColorStateList.valueOf(MODEL_SURFACE)
        isAllCaps = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setOnClickListener { openModels() }
    }
    private val limits = DikcizChatModelLimits(activity)
    private var modelRows = emptyMap<String, JSONObject>()
    private var modelNames = emptyList<String>()
    private val dropdown = ListPopupWindow(activity).apply {
        anchorView = picker
        isModal = true
        inputMethodMode = ListPopupWindow.INPUT_METHOD_NOT_NEEDED
        setOnItemClickListener { _, _, position, _ ->
            val id = conversation() ?: return@setOnItemClickListener
            val selected = modelNames.getOrNull(position) ?: return@setOnItemClickListener
            dismiss()
            command(JSONObject().put("action", "configure").put("conversationId", id)
                .put("settings", JSONObject().put("model", selected))) { }
        }
    }
    private var selectedConversation: String? = null
    private var selectedProvider: String? = null
    private var requestGeneration = 0L

    init {
        view.addView(picker, LinearLayout.LayoutParams(0, dp(48), 1f))
        view.addView(Button(activity).apply {
            text = "↻"
            setTextColor(FOREGROUND)
            backgroundTintList = ColorStateList.valueOf(MODEL_SURFACE)
            minimumWidth = 0
            minWidth = 0
            contentDescription = "Refresh chat models"
            setOnClickListener { loadModels() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        view.addView(Button(activity).apply {
            text = "Tune"
            isAllCaps = false
            setTextColor(FOREGROUND)
            backgroundTintList = ColorStateList.valueOf(MODEL_SURFACE)
            minimumWidth = 0
            minWidth = 0
            contentDescription = "Chat model settings"
            textSize = 11f
            setOnClickListener { editSettings() }
        }, LinearLayout.LayoutParams(dp(64), dp(48)))
    }

    fun invalidate() {
        dismissPicker()
        modelNames = emptyList()
        modelRows = emptyMap()
    }

    fun dismissPicker() {
        requestGeneration++
        dropdown.dismiss()
    }

    fun update(id: String?, provider: String?, settings: JSONObject?) {
        view.visibility = if (id == null) android.view.View.GONE else android.view.View.VISIBLE
        if (id != selectedConversation || provider != selectedProvider) {
            selectedConversation = id
            selectedProvider = provider
            dropdown.dismiss()
            modelNames = emptyList()
            invalidate()
        }
        val model = settings?.optString("model").orEmpty()
        picker.text = model.ifBlank { "Choose a model" } + " ▾"
    }

    private fun openModels() {
        if (modelNames.isEmpty()) {
            loadModels(showDropdown = true)
            return
        }
        dropdown.width = maxOf(picker.width, dp(MINIMUM_DROPDOWN_WIDTH_DP)).coerceAtMost(view.width)
        dropdown.show()
    }

    private fun loadModels(showDropdown: Boolean = false) {
        val id = conversation() ?: return
        val provider = selectedProvider ?: return
        val generation = ++requestGeneration
        command(JSONObject().put("action", "models").put("profileId", provider)) { result ->
            if (generation != requestGeneration || conversation() != id || selectedProvider != provider) return@command
            val models = result.getJSONArray("models")
            modelRows = (0 until models.length()).map(models::getJSONObject).associateBy { it.getString("id") }
            val names = modelRows.keys.sorted()
            modelNames = names
            dropdown.setAdapter(ArrayAdapter(activity, android.R.layout.simple_dropdown_item_1line, names))
            if (showDropdown && names.isNotEmpty()) openModels()
        }
    }

    private fun editSettings() {
        val id = conversation() ?: return
        command(JSONObject().put("action", "settings").put("conversationId", id)) { result ->
            if (conversation() != id) return@command
            settingsDialog(
                id,
                result.getJSONObject("settings"),
                result.getJSONObject("overrides"),
                result.getString("protocol"),
                result.getJSONObject("modelLimits"),
                result.getBoolean("automaticOutput"),
            )
        }
    }

    private fun settingsDialog(
        id: String,
        initial: JSONObject,
        overrides: JSONObject,
        protocol: String,
        initialLimits: JSONObject,
        automaticOutput: Boolean,
    ) {
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)) }
        val readOnly = CheckBox(activity).apply {
            text = "Read-only phone access"
            contentDescription = "Read-only phone access"
            setTextColor(FOREGROUND)
            isChecked = initial.getBoolean(DikcizChatSettings.KEY_READ_ONLY)
        }
        body.addView(readOnly)
        body.addView(TextView(activity).apply {
            text = "Read-only blocks changes and commands. Tool filters below apply independently."
            setTextColor(MUTED)
            textSize = 12f
        })
        val vision = CheckBox(activity).apply {
            text = "Supports vision"
            setTextColor(FOREGROUND)
            isChecked = initial.getBoolean(DikcizChatSettings.VISION)
        }
        body.addView(vision)
        val allowKey = DikcizChatSettings.KEY_TOOL_ALLOWLIST
        val denyKey = DikcizChatSettings.KEY_TOOL_DENYLIST
        val allowlist = CheckBox(activity).apply {
            text = "Restrict to listed tools"
            setTextColor(FOREGROUND)
            isChecked = overrides.has(allowKey)
        }
        body.addView(allowlist)
        val allow = toolFilterInput("Allowed phone tools", overrides.optJSONArray(allowKey)).apply {
            isEnabled = allowlist.isChecked
            hint = "Exact tool names. An empty list blocks all phone tools."
        }
        body.addView(allow)
        allowlist.setOnCheckedChangeListener { _, checked -> allow.isEnabled = checked }
        val deny = toolFilterInput("Blocked phone tools", overrides.optJSONArray(denyKey)).apply {
            hint = "Exact tool names to block"
        }
        body.addView(deny)
        val inherited = DikcizChatSettings.TOOL_FILTER_FIELDS.filter { initial.has(it) && !overrides.has(it) }
        if (inherited.isNotEmpty() || initial.optString("agent").isNotBlank()) {
            body.addView(TextView(activity).apply {
                text = "Provider and named-agent restrictions may still apply."
                setTextColor(MUTED)
            })
        }
        val inputs = linkedMapOf<String, EditText>()
        val fields = listOf(
            "model" to "Model ID",
            "contextTokens" to "Total context tokens",
            "maxOutputTokens" to "Maximum output and reserved reply tokens",
            "compaction" to "Context policy: drop-oldest or summarize",
            "summaryModel" to "Summary model ID. Blank uses the chat model",
            "summaryOutputTokens" to "Maximum summary output tokens",
            "reasoning" to "Reasoning: auto, none, minimal, low, medium, high, xhigh, max",
            "thinkingTokens" to "Anthropic thinking tokens. 0 uses provider defaults",
            "outputTokenField" to "OpenAI output field: max_completion_tokens or max_tokens",
            "maximumRounds" to "Maximum tool rounds per turn",
            "timeoutMilliseconds" to "Turn timeout in milliseconds",
            "safetyMarginTokens" to "Context safety margin",
            "systemPrompt" to "Additional system instructions",
        )
        fields.forEach { (name, label) ->
            body.addView(TextView(activity).apply { text = label; setTextColor(MUTED); textSize = 12f })
            val input = EditText(activity).apply {
                setText(initial.optString(name))
                setTextColor(FOREGROUND)
                contentDescription = label
                setSelectAllOnFocus(true)
                if (name in NUMBER_FIELDS) inputType = InputType.TYPE_CLASS_NUMBER
                CHOICES[name]?.let { all ->
                    val choices = all.filter { !(protocol == "anthropic" && name == "reasoning" && it == "minimal") }.toTypedArray()
                    isFocusable = false
                    isCursorVisible = false
                    setOnClickListener {
                        AlertDialog.Builder(activity).setTitle(label).setItems(choices) { _, position -> setText(choices[position]) }.show().also(DikcizUiStyle::dialog)
                    }
                }
            }
            inputs[name] = input
            body.addView(input)
        }
        val limitInfo = TextView(activity).apply {
            setTextColor(MUTED)
            textSize = 12f
            contentDescription = "Known model token limits"
        }
        body.addView(limitInfo, 0)
        fun showLimits(known: JSONObject) {
            val context = DikcizChatModelLimits.positive(known.opt("contextTokens"))
            val output = DikcizChatModelLimits.positive(known.opt("maxOutputTokens"))
            limitInfo.text = if (context == null && output == null) {
                "Model limits unavailable. Set token budgets manually."
            } else {
                "Known limits: context ${context ?: "unknown"}, output ${output ?: "unknown"}. Reply reserve stays editable."
            }
        }
        showLimits(initialLimits)
        var suggestedOutput = initial.getInt("maxOutputTokens")
        var previousModel = initial.optString("model")
        inputs.getValue("model").addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: Editable?) {
                val model = text.toString()
                if (model == previousModel) return
                previousModel = model
                vision.isChecked = model == initial.optString("model") && initial.getBoolean(DikcizChatSettings.VISION)
                val known = limits.describe(protocol, model, modelRows[model])
                showLimits(known)
                val current = JSONObject(initial.toString())
                for (field in NUMBER_FIELDS) inputs[field]?.text?.toString()?.toIntOrNull()?.let { current.put(field, it) }
                val automatic = automaticOutput && current.getInt("maxOutputTokens") == suggestedOutput
                val selected = limits.selection(current, JSONObject().put("model", model), known, automatic)
                if (automatic) suggestedOutput = selected.optInt("maxOutputTokens", suggestedOutput)
                for (field in listOf("contextTokens", "maxOutputTokens", "thinkingTokens")) {
                    if (selected.has(field)) inputs.getValue(field).setText(selected.get(field).toString())
                }
            }
        })
        val scroller = ScrollView(activity).apply { contentDescription = "Chat model settings form"; addView(body) }
        val dialog = AlertDialog.Builder(activity).setTitle("Model and token settings").setView(scroller)
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val settings = JSONObject().put(DikcizChatSettings.KEY_READ_ONLY, readOnly.isChecked)
                    .put(DikcizChatSettings.VISION, vision.isChecked)
                if (allowlist.isChecked) settings.put(allowKey, toolFilterNames(allow))
                else if (overrides.has(allowKey)) settings.put(allowKey, JSONObject.NULL)
                val denied = toolFilterNames(deny)
                if (denied.length() > 0) settings.put(denyKey, denied)
                else if (overrides.has(denyKey)) settings.put(denyKey, JSONObject.NULL)
                for ((name, input) in inputs) {
                    val text = input.text.toString()
                    if (name !in NUMBER_FIELDS) {
                        settings.put(name, text)
                        continue
                    }
                    val number = text.toIntOrNull()
                    if (number == null) {
                        input.error = "Enter a whole number"
                        return@setOnClickListener
                    }
                    if (name != "maxOutputTokens" || !automaticOutput || number != suggestedOutput) settings.put(name, number)
                }
                command(JSONObject().put("action", "configure").put("conversationId", id).put("settings", settings)) { dialog.dismiss() }
            }
        }
        dialog.show()
        DikcizUiStyle.dialog(dialog)
    }

    private fun toolFilterInput(label: String, names: JSONArray?): EditText = EditText(activity).apply {
        contentDescription = label
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        minHeight = dp(48)
        setText(names?.let { values -> (0 until values.length()).joinToString("\n", transform = values::getString) }.orEmpty())
        setTextColor(FOREGROUND)
    }

    private fun toolFilterNames(input: EditText): JSONArray = JSONArray(
        input.text.toString().split(TOOL_FILTER_SEPARATOR).filter(String::isNotBlank).distinct(),
    )

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private companion object {
        private const val MODEL_SURFACE = 0xFF22231F.toInt()
        const val MINIMUM_DROPDOWN_WIDTH_DP = 240
        val TOOL_FILTER_SEPARATOR = Regex("[\\s,]+")
        val NUMBER_FIELDS = setOf("contextTokens", "maxOutputTokens", "summaryOutputTokens", "thinkingTokens", "maximumRounds", "timeoutMilliseconds", "safetyMarginTokens")
        val CHOICES = mapOf(
            "compaction" to arrayOf("drop-oldest", "summarize"),
            "reasoning" to arrayOf("auto", "none", "minimal", "low", "medium", "high", "xhigh", "max"),
            "outputTokenField" to arrayOf("max_completion_tokens", "max_tokens"),
        )
    }
}

internal object DikcizChatColors {
    const val FOREGROUND = 0xFFE6E9F0.toInt()
    const val MUTED = 0xFF9AA4B8.toInt()
}
