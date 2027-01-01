package com.brahmadeo.supertonic.tts.books.cloud

import com.brahmadeo.supertonic.tts.books.BookPackage
import com.brahmadeo.supertonic.tts.books.PreparedText
import com.brahmadeo.supertonic.tts.books.prepare.BookPreparationPlan
import com.brahmadeo.supertonic.tts.books.smart.SmartText
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.Normalizer

internal object CloudBookCodec {
    val supported = setOf("dialogue", "scene", "smart", "text")
    private const val ACUTE = 0x301
    private val vowels = "аеёиоуыэюя".map(Char::code).toSet()
    private val sceneFields = listOf("algorithm", "locations", "index", "events", "moods", "tension", "motor_vehicles")

    private fun normalized(s: String) = Normalizer.normalize(s.replace("\r\n", "\n").replace('\r', '\n'), Normalizer.Form.NFC)

    private fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (c in value) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\t' -> append("\\t")
            '\n' -> append("\\n")
            '\u000c' -> append("\\f")
            '\r' -> append("\\r")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    /** Same compact UTF-8 JSON as the public SDK, streamed into one digest. */
    fun fingerprint(sectionCount: Int, paragraphs: List<Pair<Int, String>>): String {
        require(sectionCount > 0 && paragraphs.isNotEmpty())
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(s: String) { digest.update(s.toByteArray(Charsets.UTF_8)) }
        add("[\"skaz-text-v1\",[")
        var cursor = 0
        repeat(sectionCount) { section ->
            if (section != 0) add(",")
            add("[")
            val start = cursor
            while (cursor < paragraphs.size && paragraphs[cursor].first == section) {
                if (cursor != start) add(",")
                add(quote(normalized(paragraphs[cursor++].second)))
            }
            add("]")
        }
        require(cursor == paragraphs.size)
        add("]]")
        return CloudLibraryClient.hex(digest.digest())
    }

    fun fingerprint(plan: BookPreparationPlan): String =
        fingerprint(plan.sections.size, plan.paragraphs.map { it.section to it.text })

    fun paragraphFingerprint(text: String): String = CloudLibraryClient.sha(
        ("[\"skaz-paragraph-v1\"," + quote(normalized(text)) + "]").toByteArray(Charsets.UTF_8))

    private fun JSONArray.items() = (0 until length()).map { get(it) }

    private val packedIndexFields = setOf("index", "beats", "offsets")

    /** Only known compressed indexes can be split. Arbitrary strings are never split into uploadable chunks. */
    private fun indexes(value: JSONObject, pack: Boolean): JSONObject = JSONObject().apply {
        for (key in value.keys()) {
            val child = value.get(key)
            val converted = when {
                key in packedIndexFields && pack && child is String ->
                    JSONArray(child.chunked(448))
                key in packedIndexFields && !pack && child is JSONArray ->
                    child.items().joinToString("") { it as String }
                child is JSONObject -> indexes(child, pack)
                else -> child
            }
            put(key, converted)
        }
    }

    private const val RECAP_PART_LIMIT = 480
    private val spaces = Regex("[\\p{Z}\\s]+")

    private fun plain(value: String) = spaces.replace(value.trim(), " ")

    /** This projection omits every original paragraph and section title. Only short recaps travel. */
    fun smartMetadata(plan: BookPreparationPlan, stored: JSONObject, check: () -> Unit): JSONObject? {
        val sections = stored.getJSONArray("sections")
        if (sections.length() != plan.sections.size) return null
        val body = plan.paragraphs.groupBy({ it.section }, { it.text })
        val result = JSONArray()
        repeat(sections.length()) { index ->
            check()
            val section = sections.getJSONObject(index)
            val original = body[index].orEmpty()
            if (section.getJSONArray("paragraphs").length() != original.size) return null
            val recap = section.optString("summary").trim()
            if (recap.isBlank()) return@repeat
            val source = original.map { plain(it).lowercase() }
            val parts = recap.lineSequence().flatMap { line -> PreparedText.pieces(line).asSequence() }
                .map { plain(it.text) }.filter { it.length in 1..RECAP_PART_LIMIT }
                .filterNot { part ->
                    val copied = part.lowercase()
                    copied.length >= 40 && source.any { copied in it }
                }.take(12).toList()
            if (parts.isNotEmpty())
                result.put(JSONObject().put("section", index).put("parts", JSONArray(parts)))
        }
        return if (result.length() == 0) null else JSONObject().put("schema", 1).put("skaz", 1).put("sections", result)
    }

    private fun smartLocal(plan: BookPreparationPlan, layer: JSONObject): JSONObject {
        require(layer.optInt("schema") == 1 && layer.optInt("skaz") == 1)
        val recaps = hashMapOf<Int, String>()
        for (value in layer.getJSONArray("sections").items()) {
            val recap = value as JSONObject
            val index = recap.getInt("section")
            require(index in plan.sections.indices && index !in recaps)
            val parts = recap.getJSONArray("parts")
            require(parts.length() in 1..12)
            recaps[index] = parts.items().joinToString(" ") {
                (it as String).also { part -> require(part.isNotBlank() && part.length <= RECAP_PART_LIMIT) }
            }
        }
        require(recaps.isNotEmpty())
        return SmartText.of(plan.title, plan.author, plan.sections.map { it.title },
            plan.paragraphs.map { it.section to it.text }).copy(summaries = recaps).toJson()
    }

    fun export(plan: BookPreparationPlan, raw: String, check: () -> Unit): Map<String, JSONObject> {
        val root = JSONObject(raw)
        val localSections = root.getJSONArray("sections")
        require(localSections.items().map { (it as JSONObject).getString("id") } == plan.sections.map { it.id })
        val dialogue = JSONObject().put("schema", 1).put("skaz", 1).put("scope", root.optString("scope", "book"))
            .put("casts", root.getJSONArray("casts")).put("sectionCasts", JSONArray(localSections.items().map {
                (it as JSONObject).opt("cast") ?: JSONObject.NULL
            }))
        root.optJSONObject("replies")?.let { dialogue.put("replies", indexes(it, true)) }
        val result = mutableMapOf("dialogue" to dialogue)
        root.optJSONObject("ambience")?.let { source ->
            val known = JSONObject()
            sceneFields.forEach { field -> source.opt(field)?.let { known.put(field, it) } }
            result["scene"] = JSONObject().put("schema", 1).put("skaz", 1).put("scene", indexes(known, true))
        }
        root.optJSONObject("smart")?.let { stored ->
            smartMetadata(plan, stored, check)?.let { result["smart"] = it }
        }
        val stored = PreparedText.parse(root.optJSONObject("prepared"))
        if (stored.isNotEmpty()) {
            val edits = JSONArray()
            plan.paragraphs.forEachIndexed { index, paragraph ->
                check()
                val prepared = PreparedText.prepare(stored, paragraph.text) ?: return@forEachIndexed
                editsFor(index, paragraph.text, prepared)?.let { list ->
                    if (runCatching { applyEdits(paragraph.text, list) }.getOrNull() == normalized(prepared))
                        list.forEach { edits.put(it) }
                }
            }
            if (edits.length() > 0) result["text"] = JSONObject().put("schema", 1).put("edits", edits)
        }
        return result
    }

    private fun gap(c: Int): Boolean = c == ACUTE || Character.getType(c) in 20..24 ||
        Character.getType(c) in 29..30 || Character.getType(c) == Character.SPACE_SEPARATOR.toInt()

    private fun letter(c: Int): Int = when (c) { 'ё'.code -> 'е'.code; 'Ё'.code -> 'Е'.code; else -> c }
    private fun slice(points: IntArray, start: Int, end: Int) = String(points, start, end - start)

    /** Align fixed characters. Only accents, ё and punctuation changes can cross the network. */
    fun editsFor(paragraph: Int, source: String, prepared: String): List<JSONObject>? {
        val a = normalized(source).codePoints().toArray()
        val b = normalized(prepared).codePoints().toArray()
        val edits = mutableListOf<JSONObject>()
        fun edit(offset: Int, kind: String) = JSONObject().put("paragraph", paragraph).put("offset", offset).put("kind", kind)
        var i = 0
        var j = 0
        while (i < a.size || j < b.size) {
            val begin = i
            val other = j
            while (i < a.size && gap(a[i])) i++
            while (j < b.size && gap(b[j])) j++
            val oldStress = begin < i && a[begin] == ACUTE
            val newStress = other < j && b[other] == ACUTE
            if (oldStress != newStress) edits.add(edit(begin, "stress").put("value", if (newStress) "\u0301" else JSONObject.NULL))
            val oldStart = begin + if (oldStress) 1 else 0
            val newStart = other + if (newStress) 1 else 0
            val old = slice(a, oldStart, i)
            val new = slice(b, newStart, j)
            if (old != new) {
                if (i - oldStart > 16 || j - newStart > 16 || ACUTE in a.copyOfRange(oldStart, i) ||
                    ACUTE in b.copyOfRange(newStart, j)) return null
                edits.add(edit(oldStart, "punctuation").put("length", i - oldStart).put("value", new))
            }
            if (i >= a.size || j >= b.size) return edits.takeIf { i == a.size && j == b.size }
            if (letter(a[i]) != letter(b[j])) return null
            if (a[i] != b[j]) edits.add(edit(i, "yo").put("value", String(b, j, 1)))
            i++; j++
        }
        return edits
    }

    private fun applyEdits(source: String, edits: List<JSONObject>): String {
        val points = normalized(source).codePoints().toArray()
        val result = StringBuilder()
        var cursor = 0
        for (edit in edits) {
            val offset = edit.getInt("offset")
            require(offset in cursor..points.size)
            result.append(slice(points, cursor, offset))
            cursor = offset
            when (edit.getString("kind")) {
                "stress" -> if (edit.has("value") && edit.isNull("value")) {
                    require(cursor < points.size && points[cursor] == ACUTE)
                    cursor++
                } else {
                    require(offset > 0 && Character.toLowerCase(points[offset - 1]) in vowels)
                    result.appendCodePoint(ACUTE)
                }
                "yo" -> {
                    val value = edit.getString("value")
                    require(cursor < points.size && value.length == 1 && value[0] in "еёЕЁ" &&
                        letter(points[cursor]) == letter(value[0].code))
                    result.append(value); cursor++
                }
                "punctuation" -> {
                    val length = edit.getInt("length")
                    val value = edit.getString("value")
                    require(length in 0..16 && length <= points.size - cursor &&
                        (cursor until cursor + length).all { gap(points[it]) && points[it] != ACUTE } &&
                        value.codePoints().allMatch { gap(it) && it != ACUTE })
                    result.append(value); cursor += length
                }
                else -> error("Неизвестный вид правки")
            }
        }
        return result.append(slice(points, cursor, points.size)).toString()
    }

    private fun textLayer(plan: BookPreparationPlan, layer: JSONObject): JSONObject {
        require(layer.optInt("schema", 1) == 1)
        val byParagraph = layer.getJSONArray("edits").items().map { it as JSONObject }
            .groupBy { it.getInt("paragraph") }
        val output = hashMapOf<Long, String>()
        for ((index, edits) in byParagraph) {
            val original = plan.paragraphs[index].text
            val rendered = applyEdits(original, edits)
            require(PreparedText.keepsPunctuation(original, rendered))
            val pairs = PreparedText.pairs(original, rendered)
            require(pairs.isNotEmpty())
            output.putAll(pairs)
        }
        return PreparedText.toJson(output)
    }

    /** Rebuilds the normal local package using the original book on the device. Existing local layers can be preserved. */
    fun import(plan: BookPreparationPlan, layers: Map<String, JSONObject>, previous: String? = null): String {
        val root = JSONObject(previous ?: plan.export(plan.requests.map { emptyList() }))
        layers["dialogue"]?.let { layer ->
            require(layer.optInt("schema") == 1 && layer.optInt("skaz") == 1)
            val bindings = layer.getJSONArray("sectionCasts")
            val sections = root.getJSONArray("sections")
            require(sections.length() == bindings.length())
            repeat(sections.length()) { i -> sections.getJSONObject(i).put("cast", bindings.get(i)) }
            root.put("scope", layer.getString("scope")).put("casts", layer.getJSONArray("casts"))
            if (layer.has("replies")) root.put("replies", indexes(layer.getJSONObject("replies"), false))
            else root.remove("replies")
        }
        layers["scene"]?.let { layer ->
            require(layer.optInt("schema") == 1 && layer.optInt("skaz") == 1)
            root.put("ambience", indexes(layer.getJSONObject("scene"), false))
        }
        layers["smart"]?.let { root.put("smart", smartLocal(plan, it)) }
        layers["text"]?.let { root.put("prepared", textLayer(plan, it)) }
        return root.toString().also { BookPackage.parse(it) }
    }
}
