// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 魔丸短剧（手机版）原生搜索面板：直接唤起系统中文输入法，支持实时联想、历史词签与多列自适应结果。

import android.content.Context
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*

/** Mobile-first native keyboard search workspace keeping full state/API compatibility. */
internal class TvSearchPanel(
    context: Context,
    initial: String,
    history: List<String>,
    private val upper: View,
    fetch: (String) -> List<String>,
    private val search: (String) -> Unit,
) : LinearLayout(context) {
    val input =
        EditText(context).apply {
            id = View.generateViewId()
            hint = "输入剧名、演员或关键词"
            textSize = 16f
            typeface = TvStyle.serif
            setTextColor(TvStyle.text)
            setHintTextColor(TvStyle.muted)
            isSingleLine = true
            isFocusable = true
            isFocusableInTouchMode = true
            filters = arrayOf(InputFilter.LengthFilter(80))
            showSoftInputOnFocus = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(initial)
            setSelection(text.length)
            background = TvStyle.shape(context, TvStyle.surface, TvStyle.outline, radius = 10)
            setPadding(dp(14), dp(8), dp(12), dp(8))
        }

    data class EditState(val draft: String, val words: List<String>, val word: Int, val recent: Int, val key: Int)
    private var lastKey = 0
    private var editingFocus: View? = null
    private val editor = LinearLayout(context).apply { orientation = VERTICAL }
    private val resultStage = LinearLayout(context).apply { orientation = VERTICAL; visibility = GONE }
    private lateinit var backButton: TextView
    var showingResults = false
        private set

    fun capture() = EditState(
        input.text.toString(),
        suggestions.values(),
        suggestions.selectedIndex(),
        recents.indexOfFirst { it.hasFocus() },
        lastKey,
    )

    fun restore(state: EditState) {
        input.setText(state.draft)
        suggestions.cancel()
        suggestions.restore(state.words)
        lastKey = state.key.coerceAtLeast(0)
        editingFocus = if (state.word >= 0) suggestions.viewAt(state.word)
        else recents.getOrNull(state.recent) ?: input
        updateNavigation()
    }

    fun showResults() {
        if (!showingResults) editingFocus = findFocus() ?: editingFocus
        showingResults = true
        hideKeyboard()
        editor.visibility = GONE
        resultStage.visibility = VISIBLE
    }

    fun back(): Boolean {
        if (!showingResults) return false
        showingResults = false
        resultStage.visibility = GONE
        editor.visibility = VISIBLE
        updateNavigation()
        return true
    }

    fun resultTitle(query: String) {
        resultHeading.text = "搜索 · $query"
    }

    private val resultHeading = label("搜索结果", 18f).apply {
        setTextColor(TvStyle.text)
        typeface = TvStyle.serifBold
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    fun resultBackEntry(): View = backButton
    val results = LinearLayout(context).apply { orientation = VERTICAL }
    private val recents = mutableListOf<TextView>()
    var resultEntry: () -> View? = { null }
    val suggestions: SearchSuggestionsView
    val searchButton: TextView

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float = 15f) =
        TextView(context).apply {
            text = value
            textSize = size
            typeface = TvStyle.serif
            setTextColor(TvStyle.muted)
            setPadding(0, dp(6), 0, dp(6))
        }

    private fun action(value: String, primary: Boolean = false, click: (View) -> Unit) =
        TextView(context).apply {
            id = View.generateViewId()
            text = value
            textSize = 14.5f
            typeface = if (primary) TvStyle.serifBold else TvStyle.serif
            gravity = Gravity.CENTER
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            minHeight = dp(42)
            setTextColor(if (primary) TvStyle.onAccent else TvStyle.text)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = if (primary) TvStyle.primaryButton(context, false) else TvStyle.card(context, false)
            setOnFocusChangeListener { _, focused ->
                if (primary) {
                    background = TvStyle.primaryButton(context, focused)
                } else {
                    background = TvStyle.glassPill(context, focused, false)
                    setTextColor(if (focused) TvStyle.onAccent else TvStyle.text)
                }
            }
            setOnClickListener(click)
        }

    private fun hideKeyboard() {
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun submit(value: String = input.text.toString()) {
        value.trim().takeIf { it.isNotEmpty() }?.let {
            hideKeyboard()
            search(it)
        }
    }

    init {
        orientation = VERTICAL
        addView(editor, LayoutParams(-1, -1))
        addView(resultStage, LayoutParams(-1, -1))

        // 结果顶部栏
        backButton = action("‹ 返回搜索") { back() }
        val resultHeader = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        resultHeader.addView(backButton, LayoutParams(-2, dp(40)).apply { rightMargin = dp(12) })
        resultHeader.addView(resultHeading, LayoutParams(0, -2, 1f))
        resultStage.addView(resultHeader)
        resultStage.addView(results, LayoutParams(-1, 0, 1f))

        // 顶部原生搜索栏（输入框 + 清空 + 朱砂搜索按钮）
        val searchRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(10))
        }
        searchRow.addView(input, LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(8) })
        val clearBtn = action("清空") {
            input.setText("")
            input.requestFocus()
        }.apply {
            setPadding(dp(11), dp(8), dp(11), dp(8))
            visibility = if (initial.isNotBlank()) VISIBLE else GONE
        }
        searchButton = action("搜索", primary = true) { submit() }
        searchRow.addView(clearBtn, LayoutParams(-2, dp(44)).apply { rightMargin = dp(6) })
        searchRow.addView(searchButton, LayoutParams(-2, dp(44)))
        editor.addView(searchRow)

        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                clearBtn.visibility = if (s.isNullOrBlank()) GONE else VISIBLE
            }
        })

        // 联想词与历史搜索区（自适应全宽滚动）
        val panelBox = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(14))
            background = TvVisual.panel(context, modal = false)
        }
        val words = LinearLayout(context).apply { orientation = VERTICAL }
        panelBox.addView(
            ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                addView(words)
            },
            LayoutParams(-1, -1),
        )
        editor.addView(panelBox, LayoutParams(-1, 0, 1f))

        val suggestionLabel = label("猜你想搜", 16f).apply {
            typeface = TvStyle.serifBold
            setTextColor(TvStyle.text)
            visibility = GONE
        }
        words.addView(suggestionLabel)
        suggestions =
            SearchSuggestionsView(
                context,
                input,
                listOf(input),
                { resultEntry() ?: input },
                fetch,
                { submit(it) },
                vertical = true,
                exitHorizontalEdges = false,
                grid = !TvStyle.isNarrowWidth(context),
            )
        words.addView(suggestions, LayoutParams(-1, -2))

        val historyTitle = label("最近搜索", 16f).apply {
            typeface = TvStyle.serifBold
            setTextColor(TvStyle.text)
            visibility = if (history.isNotEmpty()) VISIBLE else GONE
        }
        words.addView(historyTitle)

        val emptyHistory = label("输入剧名、演员或拼音首字母，点击搜索即可查找全库短剧", 14f).apply {
            visibility = if (history.isEmpty()) VISIBLE else GONE
        }
        words.addView(emptyHistory)

        val historyLine = LinearLayout(context).apply { orientation = VERTICAL }
        words.addView(historyLine)
        val cols = if (TvStyle.isNarrowWidth(context)) 2 else 3
        history.distinct().take(12).forEachIndexed { index, value ->
            val recent = action(value) { submit(value) }.apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(12), dp(10), dp(12), dp(10))
                minHeight = dp(48)
            }
            recents += recent
            if (index % cols == 0) {
                historyLine.addView(LinearLayout(context).apply { isBaselineAligned = false }, LayoutParams(-1, -2))
            }
            val row = historyLine.getChildAt(historyLine.childCount - 1) as LinearLayout
            row.addView(
                recent,
                LayoutParams(0, -2, 1f).apply {
                    rightMargin = dp(8)
                    bottomMargin = dp(8)
                },
            )
        }

        suggestions.afterWords = { recents.firstOrNull() ?: resultEntry() ?: input }
        input.nextFocusUpId = upper.id
        input.nextFocusRightId = searchButton.id
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_NULL) {
                submit()
                true
            } else false
        }
        suggestions.keyboardEntry = { input }
        suggestions.navigationChanged = {
            suggestionLabel.visibility = if (input.text.isNotBlank()) VISIBLE else GONE
            emptyHistory.visibility = if (history.isEmpty() && input.text.isBlank()) VISIBLE else GONE
            historyLine.visibility = if (input.text.isBlank()) VISIBLE else GONE
            historyTitle.visibility = if (history.isNotEmpty() && input.text.isBlank()) VISIBLE else GONE
            updateNavigation()
        }
        updateNavigation()
    }

    fun middleEntry(): View? = suggestions.entry() ?: recents.firstOrNull()?.takeIf { input.text.isBlank() }

    fun entry(): View = if (showingResults) backButton else input

    fun updateNavigation() {
        backButton.nextFocusDownId = resultEntry()?.id ?: backButton.id
        input.nextFocusDownId = middleEntry()?.id ?: searchButton.id
        searchButton.nextFocusLeftId = input.id
        searchButton.nextFocusDownId = middleEntry()?.id ?: searchButton.id
    }
}
