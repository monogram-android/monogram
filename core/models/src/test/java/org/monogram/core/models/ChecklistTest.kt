package org.monogram.core.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecklistTest {
    @Test
    fun serializePreservesDefaultsAndExplicitZeroCompletionFields() {
        assertNull(Checklists.serialize(null))
        assertEquals("""{"t":"","i":[]}""", Checklists.serialize(Checklist("")))
        assertEquals(
            """{"t":"Tasks","i":[{"id":0,"t":""},{"id":-1,"t":"Zero","by":0,"at":0}]}""",
            Checklists.serialize(
                Checklist(
                    "Tasks",
                    items = listOf(
                        ChecklistItem(0, ""),
                        ChecklistItem(-1, "Zero", completedBy = 0, completedAt = 0),
                    ),
                ),
            ),
        )
    }

    @Test
    fun serializePreservesCompactFieldsAndNestedEntityStrings() {
        val source = Checklist(
            title = "Tasks \"A\"/\\\n中文 😀",
            entities = listOf(TextEntity("italic", 0, 5)),
            othersCanAppend = true,
            othersCanComplete = true,
            items = listOf(
                ChecklistItem(
                    id = 1,
                    text = "One\t\r",
                    entities = listOf(TextEntity("bold", 0, 3)),
                    done = true,
                    completedBy = Long.MAX_VALUE,
                    completedAt = 9,
                ),
                ChecklistItem(2, "Two"),
            ),
        )
        val encoded = requireNotNull(Checklists.serialize(source))
        assertEquals(
            """{"t":"Tasks \"A\"/\\\n中文 😀","e":"[{\"kind\":\"italic\",\"offset\":0,\"length\":5}]","a":true,"c":true,"i":[{"id":1,"t":"One\t\r","e":"[{\"kind\":\"bold\",\"offset\":0,\"length\":3}]","d":1,"by":9223372036854775807,"at":9},{"id":2,"t":"Two"}]}""",
            encoded,
        )
        val root = Json.parseToJsonElement(encoded).jsonObject
        assertTrue(root.getValue("e").jsonPrimitive.isString)
        assertEquals(TextEntities.serialize(source.entities), root.getValue("e").jsonPrimitive.content)
        val item = root.getValue("i").jsonArray[0].jsonObject
        assertTrue(item.getValue("e").jsonPrimitive.isString)
        assertEquals(TextEntities.serialize(source.items[0].entities), item.getValue("e").jsonPrimitive.content)
        assertFalse(item.getValue("d").jsonPrimitive.isString)
        assertEquals(1, item.getValue("d").jsonPrimitive.int)
        assertEquals(source, Checklists.parse(encoded))
    }

    @Test
    fun serializeEscapesEveryControlCharacterAsValidJson() {
        val controls = (0..0x1f).map { it.toChar() }.joinToString("")
        val entity = TextEntity("text_url", 0, 1, url = controls, oldText = controls)
        val source = Checklist(
            title = controls,
            entities = listOf(entity),
            items = listOf(ChecklistItem(1, controls, entities = listOf(entity))),
        )
        val encoded = requireNotNull(Checklists.serialize(source))
        assertFalse(encoded.any { it.code < 0x20 })
        val root = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(controls, root.getValue("t").jsonPrimitive.content)
        assertEquals(controls, root.getValue("i").jsonArray[0].jsonObject.getValue("t").jsonPrimitive.content)
        val entities = Json.parseToJsonElement(root.getValue("e").jsonPrimitive.content).jsonArray
        assertEquals(controls, entities[0].jsonObject.getValue("url").jsonPrimitive.content)
        assertEquals(controls, entities[0].jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals(source, Checklists.parse(encoded))
    }

    @Test
    fun parseRetainsTolerantNativeAndRoomBehavior() {
        assertNull(Checklists.parse(null))
        assertNull(Checklists.parse(" "))
        assertNull(Checklists.parse("{not-json"))
        assertNull(Checklists.parse("""{"i":[]}"""))
        assertEquals(Checklist("Tasks"), Checklists.parse("""{"t":"Tasks","i":false,"unknown":{}}"""))
        val parsed = requireNotNull(Checklists.parse(
            """{"t":"Tasks","a":1,"c":true,"e":"broken","i":[null,{}, {"id":1}, {"id":2,"t":"Boolean","d":true,"by":0,"at":0}, {"id":3,"t":"Numeric","d":1}, {"id":4,"t":"String","d":"1","e":[]}]}""",
        ))
        assertEquals(
            Checklist(
                title = "Tasks",
                othersCanComplete = true,
                items = listOf(
                    ChecklistItem(2, "Boolean", done = true),
                    ChecklistItem(3, "Numeric", done = true),
                    ChecklistItem(4, "String"),
                ),
            ),
            parsed,
        )
        assertEquals(Checklist("old\u0001text"), Checklists.parse("{\"t\":\"old\u0001text\"}"))
    }

    @Test
    fun parseNativeTodoJson() {
        val parsed = Checklists.parse(
            """{"t":"Shop","a":true,"c":true,"i":[{"id":1,"t":"Milk","d":1,"by":5,"at":9},{"id":2,"t":"Eggs"}]}""",
        )
        requireNotNull(parsed)
        assertEquals("Shop", parsed.title)
        assertTrue(parsed.othersCanAppend)
        assertTrue(parsed.othersCanComplete)
        assertEquals(2, parsed.items.size)
        assertTrue(parsed.items[0].done)
        assertEquals(5L, parsed.items[0].completedBy)
        assertFalse(parsed.items[1].done)
    }

    @Test
    fun serializeRoundTrip() {
        val source = Checklist(
            title = "Tasks",
            othersCanComplete = true,
            entities = listOf(TextEntity("italic", 0, 5)),
            items = listOf(
                ChecklistItem(
                    1,
                    "One",
                    done = true,
                    completedBy = 7L,
                    completedAt = 9L,
                    entities = listOf(TextEntity("bold", 0, 3))
                ), ChecklistItem(2, "Two")
            ),
        )
        val parsed = Checklists.parse(Checklists.serialize(source))
        requireNotNull(parsed)
        assertEquals(source.title, parsed.title)
        assertEquals(source.othersCanComplete, parsed.othersCanComplete)
        assertEquals(source.items.map { it.text }, parsed.items.map { it.text })
        assertTrue(parsed.items[0].done)
        assertFalse(parsed.items[1].done)
        assertEquals(source, parsed)
        val pending = ChecklistSendSpec("Tasks", listOf("One")).pendingChecklist()
        assertTrue(runCatching { ChecklistSendSpec.fromPending(pending.copy(entities = source.entities)) }.isFailure)
        assertTrue(runCatching {
            ChecklistSendSpec.fromPending(
                pending.copy(
                    items = listOf(
                        pending.items.single().copy(entities = source.items[0].entities)
                    )
                )
            )
        }.isFailure)
    }
}
