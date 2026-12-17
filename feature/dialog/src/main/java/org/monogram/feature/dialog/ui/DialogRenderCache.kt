package org.monogram.feature.dialog.ui

import androidx.compose.ui.graphics.ImageBitmap
import org.monogram.core.markup.CodeHighlight
import org.monogram.core.models.RichBlock
import org.monogram.core.models.TextEntity

/** Keeps decoded chat chrome across LazyColumn recycle so scroll does not flash. */
internal object DialogRenderCache {
    private const val HIGHLIGHTS_MAX = 256
    private const val FORMULAS_MAX = 128
    private const val BLOCKS_MAX = 256
    private const val MATH_MAX = 256

    internal data class BlocksKey(
        val text: String,
        val entities: List<TextEntity>,
        val parseMarkdown: Boolean,
    )

    private val highlights = lru<Pair<String, String?>, List<CodeHighlight>>(HIGHLIGHTS_MAX)
    private val formulas = lru<String, ImageBitmap>(FORMULAS_MAX)
    private val blocks = lru<BlocksKey, List<RichBlock>>(BLOCKS_MAX)
    private val extractedMath = lru<String, List<org.monogram.core.markup.MathSpan>>(MATH_MAX)

    @Synchronized
    fun extractedMath(text: String): List<org.monogram.core.markup.MathSpan>? = extractedMath[text]

    @Synchronized
    fun putExtractedMath(text: String, spans: List<org.monogram.core.markup.MathSpan>) {
        extractedMath[text] = spans
    }

    /**
     * Parsed rich blocks survive LazyColumn recycle: native parsing is synchronous on the
     * main thread, so re-parsing on every scroll back is the visible cost.
     */
    @Synchronized
    fun blocks(key: BlocksKey): List<RichBlock>? = blocks[key]

    @Synchronized
    fun putBlocks(
        key: BlocksKey,
        value: List<RichBlock>,
    ) {
        blocks[key] = value
    }

    fun blocksKey(
        text: String,
        entities: List<TextEntity>,
        parseMarkdown: Boolean,
    ): BlocksKey = BlocksKey(
        text = text,
        entities = if (entities.isEmpty()) emptyList() else entities.toList(),
        parseMarkdown = parseMarkdown,
    )

    @Synchronized
    fun highlight(
        code: String,
        language: String?,
    ): List<CodeHighlight>? = highlights[highlightKey(code, language)]

    @Synchronized
    fun putHighlight(
        code: String,
        language: String?,
        value: List<CodeHighlight>,
    ) {
        highlights[highlightKey(code, language)] = value
    }

    @Synchronized
    fun formula(key: String): ImageBitmap? = formulas[key]

    @Synchronized
    fun putFormula(
        key: String,
        value: ImageBitmap,
    ) {
        formulas[key] = value
    }

    fun formulaKey(
        source: String,
        display: Boolean,
        colorArgb: Int,
        fontSizePx: Float,
        maxWidth: Int,
    ): String = "$source\u0000$display\u0000$colorArgb\u0000$fontSizePx\u0000$maxWidth"

    private fun highlightKey(
        code: String,
        language: String?,
    ): Pair<String, String?> = code to language

    private fun <K, V> lru(max: Int) =
        object : LinkedHashMap<K, V>(max, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > max
        }
}
