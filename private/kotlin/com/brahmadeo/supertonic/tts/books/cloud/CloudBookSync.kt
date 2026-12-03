package com.brahmadeo.supertonic.tts.books.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import com.brahmadeo.supertonic.tts.books.BookFiles
import com.brahmadeo.supertonic.tts.books.BookLibrary
import com.brahmadeo.supertonic.tts.books.BookMatcher
import com.brahmadeo.supertonic.tts.books.BookPackage
import com.brahmadeo.supertonic.tts.books.BookFingerprint
import com.brahmadeo.supertonic.tts.books.PreparedText
import com.brahmadeo.supertonic.tts.books.SceneIndex
import com.brahmadeo.supertonic.tts.books.prepare.BookMorph
import com.brahmadeo.supertonic.tts.books.prepare.BookPreparation
import com.brahmadeo.supertonic.tts.books.prepare.BookPreparationPlan
import com.brahmadeo.supertonic.tts.books.prepare.EpubBook
import com.brahmadeo.supertonic.tts.utils.RussianNames
import com.brahmadeo.supertonic.tts.local.LocalRussianAssets
import com.brahmadeo.supertonic.tts.llm.LlmSettings
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal object CloudBookSync {
    private val backfillRunning = AtomicBoolean()

    class Lookup(val key: String, val client: CloudLibraryClient, val record: CloudLibraryClient.Record?,
                 private val available: Map<String, ByteArray>? = null) {
        val activeSegments by lazy {
            val active = requireNotNull(record).active
            available?.takeIf { matches(active, it) } ?: client.segments(key, active)
        }
    }

    private fun matches(revision: CloudLibraryClient.Revision, segments: Map<String, ByteArray>): Boolean =
        revision.layers.keys == segments.keys && revision.layers.all { (name, spec) ->
            val gzip = segments.getValue(name)
            gzip.size == spec.bytes && CloudLibraryClient.sha(gzip) == spec.sha
        }

    fun lookup(ctx: Context, key: String): Lookup? {
        val cache = CloudLayerCache.of(ctx)
        if (cache.recentlyMissing(key)) return null
        val client = CloudLibrarySettings.connect(ctx) ?: return null
        val result = client.active(key)
        if (result == null) runCatching { cache.rememberMissing(key) } else cache.clearMissing(key)
        return Lookup(key, client, result?.first, result?.second)
    }

    fun restore(plan: BookPreparationPlan, segments: Map<String, ByteArray>, replies: Boolean, scenes: Boolean,
                text: Boolean, smart: Boolean, libraryOnly: Boolean): String? {
        val requested = buildSet {
            add("dialogue")
            if (scenes) add("scene")
            if (text) add("text")
            if (smart) add("smart")
        }
        val selected = if (libraryOnly) CloudBookCodec.supported.intersect(segments.keys) else requested
        if (selected.isEmpty() || !segments.keys.containsAll(selected)) return null
        val data = CloudLibraryClient.decode(segments, selected)
        if (libraryOnly) {
            val supported = data.filter { (name, value) -> name == "text" || value.optInt("skaz") == 1 }
            return if (supported.isEmpty()) null else CloudBookCodec.import(plan, supported)
        }
        val json = CloudBookCodec.import(plan, data)
        val pkg = BookPackage.parse(json)
        if (replies && data["dialogue"]?.has("replies") != true) return null
        if (text && pkg.prepared.isEmpty()) return null
        if (smart && data["smart"]?.getJSONArray("sections")?.length() != plan.sections.size) return null
        return json
    }

    fun online(ctx: Context, plan: BookPreparationPlan, lookup: Lookup, replies: Boolean, scenes: Boolean,
               text: Boolean, smart: Boolean, libraryOnly: Boolean): String? {
        val state = lookup.record ?: return null
        val result = restore(plan, lookup.activeSegments, replies, scenes, text, smart, libraryOnly)
        if (result != null) runCatching { CloudLayerCache.of(ctx).save(lookup.key, plan.contentSha, lookup.activeSegments) }
        else if (!libraryOnly) reviewCandidate(lookup, plan, state)
        return result
    }

    fun publish(ctx: Context, plan: BookPreparationPlan, json: String, previous: Lookup? = null,
                modelSources: Map<String, CloudLayerSource> = emptyMap(), check: () -> Unit): String? {
        if (CloudContributionAccess.provider(LlmSettings.load(ctx)) == null) return null
        val key = previous?.key ?: CloudBookCodec.fingerprint(plan)
        val cache = CloudLayerCache.of(ctx)
        val lookup = previous ?: lookup(ctx, key) ?: run {
            if (!cache.recentlyMissing(key)) return null
            val client = CloudLibrarySettings.connect(ctx) ?: return null
            Lookup(key, client, null)
        }
        val state = lookup.record
        if (state?.candidate != null) {
            reviewCandidate(lookup, plan, state)
            return null
        }
        val local = CloudBookCodec.export(plan, json, check)
        val packed = local.mapValues { CloudLibraryClient.pack(it.value) }
        if (state != null && packed.all { (name, bytes) -> state.active.layers[name]?.sha == CloudLibraryClient.sha(bytes) }) return null
        val kept = state?.let { lookup.activeSegments }.orEmpty().toMutableMap()
        val before = CloudLibraryClient.decode(kept, CloudBookCodec.supported)
        for ((name, layer) in local) {
            check()
            if (name == "dialogue" && before[name]?.has("replies") == true && !layer.has("replies")) continue
            if (before[name]?.toString() != layer.toString()) kept[name] = packed.getValue(name)
        }
        if (state != null && kept.all { (name, bytes) -> state.active.layers[name]?.sha == CloudLibraryClient.sha(bytes) }) return null
        return try {
            lookup.client.submit(key, kept, state?.active, modelSources).also { cache.clearMissing(key) }
        } catch (failure: CloudLibraryClient.Failure) {
            if (failure.status == 412) cache.clearMissing(key)
            throw failure
        }
    }

    private fun reviewCandidate(lookup: Lookup, plan: BookPreparationPlan, state: CloudLibraryClient.Record) {
        val candidate = state.candidate ?: return
        val changed = candidate.layers.keys.filter { candidate.layers[it]?.sha != state.active.layers[it]?.sha }
        if (changed.isEmpty() || !CloudBookCodec.supported.containsAll(changed)) return
        fun valid(revision: CloudLibraryClient.Revision): Boolean {
            val supported = CloudBookCodec.supported.intersect(revision.layers.keys)
            val segments = if (revision == state.active) lookup.activeSegments else lookup.client.segments(lookup.key, revision)
            val data = CloudLibraryClient.decode(segments, supported)
            // Unsupported native schemas are not evidence of an invalid candidate.
            require(data.all { (name, value) -> name == "text" || value.optInt("skaz") == 1 })
            return runCatching { CloudBookCodec.import(plan, data) }.isSuccess
        }
        runCatching {
            val additionsOnly = changed.none { it in state.active.layers }
            val verdict = when {
                !valid(candidate) -> "reject"
                additionsOnly || !valid(state.active) -> "approve"
                else -> return@runCatching // Two structurally valid answers require a quality judgment.
            }
            lookup.client.vote(lookup.key, state.active, candidate, verdict)
        }
    }

    private data class BatchBook(val id: Long, val contentSha: String, val fileSha: String,
                                 val source: java.io.File, val key: String)

    /** Existing prepared books can contribute when the original text is available to verify positions. */
    fun backfill(ctx: Context): String {
        if (!backfillRunning.compareAndSet(false, true)) return ""
        var checked = 0
        var filled = 0
        var sent = 0
        var failed = false
        try {
            val network = ctx.getSystemService(ConnectivityManager::class.java)
            if (network?.isActiveNetworkMetered != false) return "Автообмен с библиотекой продолжится по Wi-Fi."
            val config = LlmSettings.load(ctx)
            val books = BookLibrary.list(ctx)
            if (books.none { CloudLibrarySettings.shouldCheck(ctx, it.id, CloudContributionAccess.configured(config)) }) return ""
            val contributing = CloudContributionAccess.provider(config) != null
            val names by lazy { ctx.assets.open("names_ru.tsv").bufferedReader().useLines { RussianNames.load(it).keys } }
            val morph by lazy { LocalRussianAssets.openTable(ctx, "book_morph_ru.tsv").useLines { BookMorph.load(it) } }
            val cache = CloudLayerCache.of(ctx)
            fun canSync() = CloudLibrarySettings.enabled(ctx) && !BookPreparation.state.value.running
            fun checkSync() { check(canSync()) }
            val batches = books.asSequence().takeWhile { canSync() }
                .filter { CloudLibrarySettings.shouldCheck(ctx, it.id, contributing) }
                .mapNotNull { book ->
                    val sha = BookLibrary.contentSha(ctx, book.id) ?: return@mapNotNull null
                    val source = BookFiles.source(ctx, sha) ?: return@mapNotNull null
                    val fileSha = BookLibrary.fileSha(ctx, book.id) ?: return@mapNotNull null
                    val key = CloudLibrarySettings.fingerprint(ctx, book.id, fileSha) ?: runCatching {
                        val plan = BookPreparationPlan.create(source, names, morph, check = ::checkSync)
                        require(plan.contentSha == sha && plan.fileSha == fileSha)
                        CloudBookCodec.fingerprint(plan).also { CloudLibrarySettings.rememberFingerprint(ctx, book.id, fileSha, it) }
                    }.getOrElse { failed = true; return@mapNotNull null }
                    BatchBook(book.id, sha, fileSha, source, key)
                }.chunked(CloudLibraryClient.LOOKUP_BATCH)
            val client by lazy { CloudLibrarySettings.connect(ctx) }
            batch@ for (batch in batches) {
                if (!canSync()) break
                val online = client ?: break
                val states = try { online.records(batch.map { it.key }.distinct()) }
                catch (_: Exception) { failed = true; break }
                for (book in batch) {
                    if (!canSync()) break@batch
                    val original = BookLibrary.export(ctx, book.id) ?: continue
                    val state = states.getValue(book.key)
                    val outcome = runCatching {
                        val old = cache.load(book.key)
                        val lookup = Lookup(book.key, online, state, old)
                        val local = JSONObject(original)
                        val missing = buildSet {
                            if (!local.has("ambience")) add("scene")
                            if (!local.has("prepared")) add("text")
                            if (!local.has("smart")) add("smart")
                        }
                        val available = state?.active?.layers?.keys?.intersect(missing).orEmpty()
                        val refresh = state != null && old != null && !matches(state.active, old)
                        val fromCloud = CloudLibrarySettings.wasDownloaded(ctx, book.id, original)
                        val plan by lazy {
                            BookPreparationPlan.create(book.source, names, morph, check = ::checkSync).also {
                                require(it.contentSha == book.contentSha && it.fileSha == book.fileSha && CloudBookCodec.fingerprint(it) == book.key)
                            }
                        }
                        if (state == null) runCatching { cache.rememberMissing(book.key) } else cache.clearMissing(book.key)
                        if (contributing && (!fromCloud || state?.candidate != null)) {
                            if (publish(ctx, plan, original, lookup, check = ::checkSync) != null) sent++
                        }
                        if (state != null && (available.isNotEmpty() || refresh)) {
                            val segments = lookup.activeSegments
                            checkSync()
                            runCatching { cache.save(book.key, book.contentSha, segments) }
                            if (available.isNotEmpty()) {
                                val result = CloudBookCodec.import(plan, CloudLibraryClient.decode(segments, available), original)
                                if (BookLibrary.export(ctx, book.id) == original && canSync()) {
                                    val id = BookLibrary.import(ctx, result)
                                    if (fromCloud) BookLibrary.export(ctx, id)?.let { CloudLibrarySettings.rememberDownload(ctx, id, it) }
                                    BookMatcher.forgetAll()
                                    filled++
                                }
                            }
                        }
                        CloudLibrarySettings.checked(ctx, book.id, contributing)
                        checked++
                    }
                    if (outcome.isFailure) {
                        failed = true
                        if ((outcome.exceptionOrNull() as? CloudLibraryClient.Failure)?.status == 429) break@batch
                    }
                }
            }
        } finally {
            backfillRunning.set(false)
        }
        return "Облачная база: проверено $checked, дополнено $filled, отправлено $sent." +
            if (failed) " Часть книг будет проверена повторно." else ""
    }

    fun probe() {
        val token = CloudLibrarySettings.newToken()
        val client = CloudLibraryClient(token, CloudDeviceSigner("skaz-cloud-signing-probe")) { true }
        Log.i("SkazCloudProbe", "participantDigest=${CloudLibraryClient.sha(token.encodeToByteArray())}")
        client.enroll()
        check(CloudBookCodec.fingerprint(2, listOf(0 to "Ещё книга.\r\nГлава", 1 to "— Стой!")) ==
            "5d9e4494f1fc535126c41f7b2dc7ad0f08aec17568e80f140a83cd93b04db640")
        val paragraph = "Анна сказала рядом с зелёной дверью. ${UUID.randomUUID()}."
        val prepared = paragraph.replace("Анна сказала", "А́нна сказа́ла")
        val plan = BookPreparationPlan("Синтетическая книга", "", "0".repeat(64), "1".repeat(64),
            listOf(EpubBook.Section("chapter", "Глава")), false, emptyList(),
            mapOf("chapter" to BookFingerprint.sentences(paragraph).map(BookFingerprint::hex)),
            listOf(EpubBook.Paragraph(0, paragraph)))
        val original = JSONObject(plan.export(emptyList()))
            .put("prepared", PreparedText.toJson(PreparedText.pairs(paragraph, prepared).toMap()))
            .put("ambience", SceneIndex.EMPTY.toJson().put("motor_vehicles", false))
            .put("smart", com.brahmadeo.supertonic.tts.books.smart.SmartText.of(plan.title, "", listOf("Глава"),
                listOf(0 to paragraph)).copy(summaries = mapOf(0 to "У героини начался рабочий день.")).toJson()).toString()
        val key = CloudBookCodec.fingerprint(plan)
        Log.i("SkazCloudProbe", "fingerprint=$key")
        val outgoing = CloudBookCodec.export(plan, original) {}
        check(outgoing.keys == CloudBookCodec.supported)
        check(paragraph !in outgoing.getValue("smart").toString())
        check(client.submit(key, outgoing.mapValues { CloudLibraryClient.pack(it.value) }, null) == "active")
        val (_, segments) = requireNotNull(client.active(key))
        val incoming = CloudLibraryClient.decode(segments, CloudBookCodec.supported)
        val restored = CloudBookCodec.import(plan, incoming)
        val result = BookPackage.parse(restored)
        val smart = com.brahmadeo.supertonic.tts.books.smart.SmartText.parse(JSONObject(restored).getJSONObject("smart"))
        check(smart.sections.single().paragraphs.single() == paragraph &&
            smart.summaries[0] == "У героини начался рабочий день.")
        check(result.scenes.motorVehicles == false)
        check(PreparedText.prepare(result.prepared, paragraph) == prepared)
        Log.i("SkazCloudProbe", "RESULT enrolled, SHA-256 vector, native text, scene and Smart Book round-trip passed")
    }
}
