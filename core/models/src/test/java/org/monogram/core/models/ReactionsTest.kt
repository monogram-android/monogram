package org.monogram.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReactionsTest {
    @Test
    fun parsesEmojiAndCustom() {
        val rows = parseReactionsJson(
            """[{"e":"👍","c":2,"me":true},{"d":99,"c":1,"me":false}]""",
        )
        assertEquals(2, rows.size)
        assertEquals("👍", rows[0].emoticon)
        assertTrue(rows[0].chosen)
        assertEquals(99L, rows[1].documentId)
        assertEquals(1, rows[1].count)
    }

    @Test
    fun encodePreservesCompactFormatAndDefaults() {
        assertEquals("[]", encodeReactionsJson(emptyList()))
        assertEquals(
            """[{"e":"👍","c":2,"me":true},{"d":99,"c":1,"me":false},{"e":"","d":0,"c":0,"me":false},{"c":-1,"me":false}]""",
            encodeReactionsJson(
                listOf(
                    MessageReaction(emoticon = "👍", count = 2, chosen = true),
                    MessageReaction(documentId = 99, count = 1),
                    MessageReaction(emoticon = "", documentId = 0, count = 0),
                    MessageReaction(count = -1),
                ),
            ),
        )
    }

    @Test
    fun encodeEscapesJsonControlsAndDelimiterInsideEmoticon() {
        val rows = listOf(
            MessageReaction(emoticon = "quote\" slash\\ /\n\r\t\b\u000C\u0001 },{ 😀", count = 2, chosen = true),
            MessageReaction(documentId = Long.MAX_VALUE, count = 1),
        )
        val encoded = encodeReactionsJson(rows)
        assertEquals(
            """[{"e":"quote\" slash\\ /\n\r\t\b\f\u0001 },{ 😀","c":2,"me":true},{"d":9223372036854775807,"c":1,"me":false}]""",
            encoded,
        )
        assertEquals(rows, parseReactionsJson(encoded))
    }

    @Test
    fun parsesWhitespaceEscapesAndNativeFields() {
        assertEquals(
            listOf(
                MessageReaction(emoticon = "👍/\"\\\n},{\"c\":99", count = 2, chosen = true),
                MessageReaction(documentId = Long.MIN_VALUE, count = 1),
            ),
            parseReactionsJson(
                """
                [
                    { "c" : 2, "e" : "\uD83D\uDC4D\/\"\\\n},{\"c\":99", "list" : true, "me" : true },
                    { "c" : 1, "d" : -9223372036854775808, "list" : false, "me" : false }
                ]
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun parseKeepsDefaultsAndSkipsRowsWithoutIdentity() {
        assertEquals(
            listOf(
                MessageReaction(emoticon = "👍", count = 0),
                MessageReaction(documentId = 99, count = 0),
                MessageReaction(emoticon = "", count = 0),
                MessageReaction(documentId = 7, count = 3, chosen = true),
            ),
            parseReactionsJson(
                """[null,1,[],{}, {"c":4}, {"e":null,"d":null}, {"e":"👍"}, {"d":99,"c":null,"me":null}, {"e":"","c":"bad","me":[]}, {"d":"7","c":"3","me":"true"}]""",
            ),
        )
    }

    @Test
    fun parseInvalidOrNonArrayJsonReturnsEmpty() {
        for (raw in listOf(null, "", " \n", "null", "{}", "true", "[", "[{\"e\":", "[] trailing")) {
            assertEquals(emptyList<MessageReaction>(), parseReactionsJson(raw))
        }
    }

    @Test
    fun togglesEscapedReactionWithoutChangingOtherRows() {
        val emoticon = "\"\\\n},{"
        val other = MessageReaction(documentId = 99, count = 4)
        val raw = encodeReactionsJson(listOf(MessageReaction(emoticon = emoticon, count = 2), other))
        val added = toggleChosenReaction(raw, emoticon, 0)
        assertEquals(
            listOf(MessageReaction(emoticon = emoticon, count = 3, chosen = true), other),
            parseReactionsJson(added),
        )
        assertEquals(raw, toggleChosenReaction(added, emoticon, 0))
    }

    @Test
    fun togglesChosenEmoji() {
        val added = toggleChosenReaction(null, "👍", 0L)
        assertEquals("👍", parseReactionsJson(added).single().emoticon)
        assertEquals(true, parseReactionsJson(added).single().chosen)
        val cleared = toggleChosenReaction(added, "👍", 0L)
        assertEquals(0, parseReactionsJson(cleared).size)
    }

    @Test
    fun pickerUsesRecentOnceWithoutHardcodedRow() {
        val recent = listOf(
            ReactionChoice(emoticon = "😂"),
            ReactionChoice(emoticon = "👍"),
            ReactionChoice(documentId = 7L),
            ReactionChoice(emoticon = "😂"),
        )
        val choices = reactionPickerChoices(recent)
        assertEquals(3, choices.size)
        assertEquals("😂", choices[0].emoticon)
        assertEquals("👍", choices[1].emoticon)
        assertEquals(7L, choices[2].documentId)
    }

    @Test
    fun pickerFallsBackToQuickWhenRecentEmpty() {
        val choices = reactionPickerChoices(emptyList())
        assertEquals(DEFAULT_QUICK_REACTIONS, choices.map { it.emoticon })
    }
}
