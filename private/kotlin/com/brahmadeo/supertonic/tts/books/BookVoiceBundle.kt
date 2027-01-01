package com.brahmadeo.supertonic.tts.books

import android.content.Context
import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.utils.AssetManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** Book-scoped references: never overwrite or depend on another listener's global voice library. */
object BookVoiceBundle {
    private val LOCAL = Regex("bookv_([0-9a-f]{64})_[0-9a-f]{16}_[mfq]_(child|teen|young|adult|mature|elderly|narrator|unknown)")
    private val BASENAME = Regex("[A-Za-z0-9_-]{1,220}\\.(mp3|wav|json|npy|bin)")
    private const val MAX_FILE = 8L * 1024 * 1024
    private const val MAX_TOTAL = 96L * 1024 * 1024
    private val cache = java.util.concurrent.ConcurrentHashMap<String, JSONObject>()
    fun forget(sha: String) { cache.remove(sha) }
    data class Snapshot(val json: JSONObject, val files: Map<String, File>)
    private fun root(ctx: Context, sha: String) = File(BookFiles.dir(ctx, sha), "voices")
    private fun index(ctx: Context, sha: String): JSONObject? = cache[sha] ?: runCatching {
        JSONObject(File(root(ctx, sha), "index.json").readText()).also { cache[sha] = it }
    }.getOrNull()
    private fun rows(o: JSONObject?) = o?.optJSONArray("voices")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()
    private fun record(ctx: Context, value: String): Pair<String, JSONObject>? {
        val ref = BookVoiceRef.parse(value) ?: return null
        val sha = LOCAL.matchEntire(ref.voice)?.groupValues?.get(1) ?: return null
        return rows(index(ctx, sha)).firstOrNull { it.optString("voice") == value }?.let { sha to it }
    }
    fun originalKey(ctx: Context, value: String): String? = record(ctx, value)?.second?.optString("source")?.takeIf { BookVoiceRef.parse(it) != null }
    fun sources(ctx: Context, book: Long): Set<String> {
        val sha = BookLibrary.contentSha(ctx, book) ?: return emptySet()
        return rows(index(ctx, sha)).filter { file(ctx, it.getString("voice")) != null }.map { it.getString("source") }.toSet()
    }
    fun alias(ctx: Context, book: Long, value: String): String? {
        val sha = BookLibrary.contentSha(ctx, book) ?: return null
        val qualified = BookVoiceRef.parse(value)?.key ?: BookVoiceRef(AssetManager.getModelType(ctx), value).key
        return rows(index(ctx, sha)).firstOrNull { it.optString("source") == qualified }?.optString("voice")?.takeIf { file(ctx, it) != null }
    }
    fun gender(ctx: Context, value: String) = record(ctx, value)?.second?.optString("gender")?.takeIf { it in listOf("m", "f") }
    fun label(ctx: Context, value: String) = record(ctx, value)?.second?.optString("label")
    fun voices(ctx: Context, book: Long): List<String> {
        val sha = BookLibrary.contentSha(ctx, book) ?: return emptyList()
        return rows(index(ctx, sha)).map { it.getString("voice") }.filter { file(ctx, it) != null }
    }
    fun file(ctx: Context, value: String): File? {
        val (sha, r) = record(ctx, value) ?: return null
        val ref = BookVoiceRef.parse(value) ?: return null
        val name = r.optString("main").takeIf { BASENAME.matches(it) } ?: return null
        return File(File(root(ctx, sha), ref.voice), name).takeIf { it.isFile }
    }
    fun modelForFile(ctx: Context, file: File): String? {
        val relative = file.canonicalFile.relativeToOrNull(File(ctx.filesDir, "books").canonicalFile)?.invariantSeparatorsPath ?: return null
        val parts = relative.split('/')
        if (parts.size != 4 || parts[1] != "voices" || !LOCAL.matches(parts[2])) return null
        val r = rows(index(ctx, parts[0])).firstOrNull { BookVoiceRef.parse(it.optString("voice"))?.voice == parts[2] } ?: return null
        return BookVoiceRef.parse(r.getString("voice"))?.model?.takeIf { file(ctx, r.getString("voice"))?.canonicalFile == file.canonicalFile }
    }
    private fun digest(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buf = ByteArray(65536); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }

    /** ASCII name inside the archive. The user's own voice keeps its file's name ("my_Папа_a52493.wav"): it becomes a hash of
     * the sound, unique because the engine's voice caches are keyed by the file name. */
    internal fun archiveName(name: String, sha: String) =
        if (BASENAME.matches(name)) name else "own_${sha.take(16)}.${name.substringAfterLast('.').lowercase()}"

    fun snapshot(ctx: Context, book: Long): Snapshot {
        val pkg = requireNotNull(BookLibrary.get(ctx, book)); val sha = pkg.contentSha256
        fun qualified(v: String) = BookVoiceRef.parse(v)?.key ?: BookVoiceRef(AssetManager.getModelType(ctx), v).key
        val chars = linkedMapOf<String, BookVoiceBinding.Fixed>(); val roles = linkedMapOf<String, String>()
        roles["author"] = qualified(BookVoices.author(ctx, book))
        pkg.groups.indices.forEach { group ->
            val cast = pkg.groupCast(group); val a = BookVoices.assignment(ctx, book, pkg, pkg.groups[group].first())
            for (ch in cast.characters) a.characters[ch.id]?.let { chars[ch.id] = BookVoiceBinding.Fixed(qualified(it), BookVoiceBinding.forms(ch)) }
            for (role in listOf(VoiceRole.MALE, VoiceRole.FEMALE)) roles.putIfAbsent(role.name.lowercase(), qualified(BookVoices.roleVoice(ctx, book, role, a)))
        }
        val selected = (chars.values.map { it.voice } + roles.values).distinct()
        val files = linkedMapOf<String, File>(); val aliases = linkedMapOf<String, String>(); val entries = JSONArray(); var total = 0L
        for (key in selected) {
            val ref = BookVoiceRef.parse(key) ?: continue; val main = requireNotNull(BookVoiceCatalog.file(ctx, key)) { "Не установлен голос ${BookVoiceCatalog.label(ctx, key)}" }
            val origin = originalKey(ctx, key) ?: key
            val sex = VoiceGenderSettings.gender(ctx, key) ?: "q"; val age = VoiceAge.age(key) ?: "unknown"
            val alias = "bookv_${sha}_${hash(origin + digest(main)).take(16)}_${sex}_$age"
            val localKey = BookVoiceRef(ref.model, alias).key; aliases[key] = localKey
            val members = if (ref.model == AssetManager.TERA_MODEL) main.parentFile!!.listFiles()?.filter { it.name in setOf("style_ttl.npy", "style_dp.npy") }.orEmpty() else listOf(main)
            require(main in members && members.size in 1..3)
            val metadata = JSONArray(); var mainName = main.name
            for (file in members) {
                val fileSha = digest(file); val name = archiveName(file.name, fileSha)
                require(BASENAME.matches(name) && file.length() in 1..MAX_FILE)
                total += file.length(); require(total <= MAX_TOTAL) { "Голосовые референсы книги больше 96 МБ" }
                val path = "voices/$alias/$name"; files[path] = file; if (file == main) mainName = name
                metadata.put(JSONObject().put("name", name).put("size", file.length()).put("sha256", fileSha))
            }
            entries.put(JSONObject().put("voice", localKey).put("source", origin).put("main", mainName).put("label", BookVoiceCatalog.label(ctx, key))
                .put("gender", sex).put("age_group", age).put("files", metadata))
        }
        val binding = BookVoiceBinding(chars.mapValues { (_, f) -> f.copy(voice = aliases[f.voice] ?: f.voice) }, roles.mapValues { aliases[it.value] ?: it.value })
        val result = JSONObject().put("version", 1).put("voices", entries).put("binding", JSONObject(binding.json()))
            .put("models", JSONArray(selected.mapNotNull { BookVoiceRef.parse(it)?.model }.distinct()))
            .put("first_person", BookVoices.firstPerson(ctx, book) ?: com.brahmadeo.supertonic.tts.llm.LlmSettings.firstPerson(ctx))
        return Snapshot(result, files)
    }

    /** Bounded, hash-verified extraction before exposing references. No archive path is used as a destination. */
    fun install(ctx: Context, sha: String, bundle: JSONObject, zip: ZipFile) {
        require(bundle.getInt("version") == 1); val records = rows(bundle); require(records.size <= 300)
        var total = 0L; val seen = HashSet<String>()
        for (r in records) {
            val ref = requireNotNull(BookVoiceRef.parse(r.getString("voice")))
            require(LOCAL.matchEntire(ref.voice)?.groupValues?.get(1) == sha && seen.add(ref.voice))
            val a = r.getJSONArray("files"); require(a.length() in 1..3); val names = HashSet<String>()
            for (i in 0 until a.length()) {
                val f = a.getJSONObject(i); val name = f.getString("name"); val size = f.getLong("size"); val hash = f.getString("sha256")
                require(BASENAME.matches(name) && names.add(name) && size in 1..MAX_FILE && Regex("[0-9a-f]{64}").matches(hash))
                total += size; require(total <= MAX_TOTAL)
                val entry = requireNotNull(zip.getEntry("voices/${ref.voice}/$name")); require(entry.size == size)
                val target = File(File(root(ctx, sha), ref.voice).apply { mkdirs() }, name); val part = File(target.path + ".part")
                try {
                    zip.getInputStream(entry).use { input -> part.outputStream().use { out -> val b = ByteArray(65536); var count = 0L
                        while (true) { val n = input.read(b); if (n < 0) break; count += n; require(count <= size); out.write(b, 0, n) } } }
                    require(part.length() == size && digest(part) == hash) { "Повреждён голос в книге" }; check(part.renameTo(target))
                } finally { part.delete() }
            }
            require(r.getString("main") in names)
        }
        val target = File(root(ctx, sha).apply { mkdirs() }, "index.json"); val tmp = File(target.path + ".part")
        try { tmp.writeText(bundle.toString()); check(tmp.renameTo(target)) } finally { tmp.delete() }
        cache[sha] = bundle
    }
    fun restore(ctx: Context, book: Long, bundle: JSONObject) {
        BookVoices.restoreBundle(ctx, book, BookVoiceBinding.parse(bundle.getJSONObject("binding").toString()),
            (0 until bundle.getJSONArray("models").length()).map { bundle.getJSONArray("models").getString(it) }, bundle.optBoolean("first_person"))
    }
}
