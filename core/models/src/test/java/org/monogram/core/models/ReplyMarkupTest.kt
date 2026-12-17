package org.monogram.core.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyMarkupTest {
    @Test
    fun serializePreservesFullDismissedKeyboardKeyBytes() {
        val text = "\"\\/\n\r\tПривет 中文 😀"
        val source = ReplyMarkup(
            kind = ReplyMarkupKind.Keyboard,
            resize = true,
            singleUse = true,
            selective = true,
            persistent = true,
            forceReply = true,
            placeholder = text,
            rows = listOf(
                listOf(
                    ReplyButton(
                        type = ReplyButtonType.SwitchInline,
                        text = text,
                        url = "https://t.me/\"bot\"\\path",
                        dataHex = "00ff",
                        query = text,
                        samePeer = true,
                        copyText = text,
                        requiresPassword = true,
                    ),
                    ReplyButton(ReplyButtonType.Text, "", url = "", dataHex = "", query = "", copyText = ""),
                ),
                emptyList(),
                listOf(ReplyButton(ReplyButtonType.Text, "Yes")),
            ),
        )
        val expected = """{"k":"keyboard","resize":true,"single":true,"selective":true,"persistent":true,"force":true,"placeholder":"\"\\/\n\r\tПривет 中文 😀","rows":[[{"t":"sw","x":"\"\\/\n\r\tПривет 中文 😀","u":"https://t.me/\"bot\"\\path","d":"00ff","q":"\"\\/\n\r\tПривет 中文 😀","same":true,"c":"\"\\/\n\r\tПривет 中文 😀","pw":true},{"t":"text","x":"","u":"","d":"","q":"","c":""}],[],[{"t":"text","x":"Yes"}]]}"""
        val encoded = requireNotNull(ReplyMarkups.serialize(source))
        assertArrayEquals(expected.toByteArray(Charsets.UTF_8), encoded.toByteArray(Charsets.UTF_8))
        assertEquals(source, ReplyMarkups.parse(expected))
        assertEquals(expected, ReplyMarkups.serialize(ReplyMarkups.parse(expected)))
    }

    @Test
    fun serializePreservesKindNamesAndOmittedDefaults() {
        assertNull(ReplyMarkups.serialize(null))
        val kinds = mapOf(
            ReplyMarkupKind.Inline to """{"k":"inline"}""",
            ReplyMarkupKind.Keyboard to """{"k":"keyboard"}""",
            ReplyMarkupKind.Hide to """{"k":"hide"}""",
            ReplyMarkupKind.ForceReply to """{"k":"force"}""",
        )
        kinds.forEach { (kind, expected) ->
            assertEquals(expected, ReplyMarkups.serialize(ReplyMarkup(kind)))
            assertEquals(expected, ReplyMarkups.serialize(ReplyMarkup(kind, placeholder = "")))
            assertEquals(ReplyMarkup(kind), ReplyMarkups.parse(expected))
        }
        assertEquals(
            """{"k":"keyboard","placeholder":" ","rows":[[]]}""",
            ReplyMarkups.serialize(ReplyMarkup(ReplyMarkupKind.Keyboard, rows = listOf(emptyList()), placeholder = " ")),
        )
    }

    @Test
    fun serializePreservesAllButtonTypeNames() {
        val source = ReplyMarkup(
            ReplyMarkupKind.Inline,
            rows = listOf(ReplyButtonType.entries.map { ReplyButton(it, "") }),
        )
        assertEquals(
            """{"k":"inline","rows":[[{"t":"text","x":""},{"t":"url","x":""},{"t":"cb","x":""},{"t":"sw","x":""},{"t":"copy","x":""},{"t":"web","x":""},{"t":"login","x":""},{"t":"game","x":""},{"t":"pay","x":""},{"t":"user","x":""},{"t":"contact","x":""},{"t":"geo","x":""},{"t":"poll","x":""},{"t":"peer","x":""},{"t":"off","x":""},{"t":"other","x":""}]]}""",
            ReplyMarkups.serialize(source),
        )
        assertEquals(source, ReplyMarkups.parse(ReplyMarkups.serialize(source)))
    }

    @Test
    fun serializeEscapesEveryControlCharacterAsValidJson() {
        val controls = (0..0x1f).map { it.toChar() }.joinToString("")
        val source = ReplyMarkup(
            kind = ReplyMarkupKind.Keyboard,
            placeholder = controls,
            rows = listOf(listOf(ReplyButton(
                type = ReplyButtonType.Copy,
                text = controls,
                url = controls,
                dataHex = controls,
                query = controls,
                copyText = controls,
            ))),
        )
        val encoded = requireNotNull(ReplyMarkups.serialize(source))
        assertFalse(encoded.any { it.code < 0x20 })
        val root = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(controls, root.getValue("placeholder").jsonPrimitive.content)
        val button = root.getValue("rows").jsonArray[0].jsonArray[0].jsonObject
        listOf("x", "u", "d", "q", "c").forEach { field ->
            assertEquals(controls, button.getValue(field).jsonPrimitive.content)
        }
        assertEquals(source, ReplyMarkups.parse(encoded))
    }

    @Test
    fun parseRetainsTolerantRowsFlagsAndLegacyControlCharacters() {
        val parsed = ReplyMarkups.parse(
            """{"k":"keyboard","resize":1,"single":true,"placeholder":"","rows":[null,[null,{}, {"t":"future","x":"Other","same":1,"pw":true,"unknown":{}}, {"x":"Missing type"}]],"extra":true}""",
        )
        assertEquals(
            ReplyMarkup(
                kind = ReplyMarkupKind.Keyboard,
                singleUse = true,
                placeholder = "",
                rows = listOf(
                    emptyList(),
                    listOf(
                        ReplyButton(ReplyButtonType.Other, "Other", requiresPassword = true),
                        ReplyButton(ReplyButtonType.Other, "Missing type"),
                    ),
                ),
            ),
            parsed,
        )
        assertEquals(
            ReplyMarkup(ReplyMarkupKind.Keyboard, placeholder = "old\u0001text"),
            ReplyMarkups.parse("{\"k\":\"keyboard\",\"placeholder\":\"old\u0001text\"}"),
        )
    }

    @Test
    fun parseInlineUrlAndCallback() {
        val parsed = ReplyMarkups.parse(
            """{"k":"inline","rows":[[{"t":"url","x":"Open","u":"https://t.me"},{"t":"cb","x":"Go","d":"6162"}]]}""",
        )
        requireNotNull(parsed)
        assertEquals(ReplyMarkupKind.Inline, parsed.kind)
        assertEquals(2, parsed.rows.single().size)
        assertEquals(ReplyButtonType.Url, parsed.rows[0][0].type)
        assertEquals("https://t.me", parsed.rows[0][0].url)
        assertEquals(ReplyButtonType.Callback, parsed.rows[0][1].type)
        assertEquals("6162", parsed.rows[0][1].dataHex)
    }

    @Test
    fun parseBotSendableButtonTypes() {
        val parsed = ReplyMarkups.parse(
            """{"k":"inline","rows":[[{"t":"copy","x":"Copy","c":"payload"},{"t":"web","x":"App","u":"https://t.me"},{"t":"login","x":"Login","u":"https://t.me"}]]}""",
        )
        requireNotNull(parsed)
        assertEquals(ReplyButtonType.Copy, parsed.rows[0][0].type)
        assertEquals("payload", parsed.rows[0][0].copyText)
        assertEquals(ReplyButtonType.WebApp, parsed.rows[0][1].type)
        assertEquals(ReplyButtonType.Login, parsed.rows[0][2].type)
        val keyboard = ReplyMarkups.parse(
            """{"k":"keyboard","rows":[[{"t":"contact","x":"Phone"},{"t":"geo","x":"Loc"}]]}""",
        )
        requireNotNull(keyboard)
        assertEquals(ReplyButtonType.RequestContact, keyboard.rows[0][0].type)
        assertEquals(ReplyButtonType.RequestLocation, keyboard.rows[0][1].type)
    }

    @Test
    fun parseKeyboardAndHide() {
        val keyboard = ReplyMarkups.parse(
            """{"k":"keyboard","resize":true,"rows":[[{"t":"text","x":"Yes"}]]}""",
        )
        requireNotNull(keyboard)
        assertEquals(ReplyMarkupKind.Keyboard, keyboard.kind)
        assertTrue(keyboard.resize)
        assertEquals("Yes", keyboard.rows[0][0].text)
        assertEquals(ReplyMarkupKind.Hide, ReplyMarkups.parse("""{"k":"hide"}""")?.kind)
        assertEquals(ReplyMarkupKind.ForceReply, ReplyMarkups.parse("""{"k":"force"}""")?.kind)
        assertNull(ReplyMarkups.parse(null))
    }

    @Test
    fun serializeRoundTripKeepsSwitchInline() {
        val source = ReplyMarkup(
            kind = ReplyMarkupKind.Inline,
            rows = listOf(
                listOf(
                    ReplyButton(
                        type = ReplyButtonType.SwitchInline,
                        text = "Search",
                        query = "cats",
                        samePeer = true,
                    ),
                ),
            ),
        )
        val parsed = ReplyMarkups.parse(ReplyMarkups.serialize(source))
        requireNotNull(parsed)
        val button = parsed.rows.single().single()
        assertEquals(ReplyButtonType.SwitchInline, button.type)
        assertEquals("cats", button.query)
        assertTrue(button.samePeer)
    }

    @Test
    fun parseKeepsEscapedTextAndUnknownButtons() {
        val parsed = ReplyMarkups.parse(
            """{"k":"keyboard","rows":[[{"t":"text","x":"Say \"hi\" }"},{"t":"xyz","x":"Pay"}]]}""",
        )
        requireNotNull(parsed)
        assertEquals("Say \"hi\" }", parsed.rows[0][0].text)
        assertEquals(ReplyButtonType.Other, parsed.rows[0][1].type)
        assertEquals("Pay", parsed.rows[0][1].text)
    }

    @Test
    fun parseMalformedAndMissingFieldsDoNotCrash() {
        assertNull(ReplyMarkups.parse("{not-json"))
        assertNull(ReplyMarkups.parse("{\"k\":\"nope\"}"))
        val missingText = ReplyMarkups.parse(
            """{"k":"inline","rows":[[{"t":"url","u":"https://t.me"}]]}""",
        )
        requireNotNull(missingText)
        assertTrue(missingText.rows.single().isEmpty())
        val nested = ReplyMarkups.parse(
            """{"k":"inline","rows":[[{"t":"cb","x":"Go","d":"6162","extra":{"n":1}}]]}""",
        )
        requireNotNull(nested)
        assertEquals("6162", nested.rows.single().single().dataHex)
    }

    @Test
    fun latestBotKeyboardPrefersNewestKeyboardAndHonorsHide() {
        fun msg(id: Int, markup: ReplyMarkup?) = Message(
            id = MessageId(PeerId(1), id),
            senderId = PeerId(2),
            text = "m$id",
            date = id.toLong(),
            outgoing = false,
            replyMarkup = markup,
        )
        val keyboard = ReplyMarkup(
            kind = ReplyMarkupKind.Keyboard,
            rows = listOf(listOf(ReplyButton(ReplyButtonType.Text, "Yes"))),
        )
        val hidden = listOf(
            msg(1, keyboard),
            msg(2, ReplyMarkup(kind = ReplyMarkupKind.Hide)),
        )
        assertNull(ReplyMarkups.latestBotKeyboard(hidden))
        val shown = hidden + msg(3, keyboard)
        assertEquals("Yes", ReplyMarkups.latestBotKeyboard(shown)?.rows?.single()?.single()?.text)
        assertEquals(3, ReplyMarkups.latestBotKeyboardMessage(shown)?.id?.id)
        val inlineOnly = listOf(
            msg(1, ReplyMarkup(
                kind = ReplyMarkupKind.Inline,
                rows = listOf(listOf(ReplyButton(ReplyButtonType.Url, "Open", url = "https://t.me"))),
            )),
        )
        assertNull(ReplyMarkups.latestBotKeyboard(inlineOnly))
    }
}
