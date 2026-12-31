package com.cutbypham.tinymanga

import android.content.Context
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

data class SavedFilterPreset(
    val name: String,
    val localSort: String,
    val values: JSONObject
)

data class SavedSourceFilterConfig(
    val useFilters: Boolean = false,
    val useLatest: Boolean = false,
    val localSort: String = "DEFAULT",
    val values: JSONObject = JSONObject(),
    val presets: List<SavedFilterPreset> = emptyList()
)

/**
 * Per-source extension filter persistence (active state + named presets) stored atomically
 * in files/filter_configs.json.
 */
object FilterStore {
    private const val FILE_NAME = "filter_configs.json"
    private var memCache: MutableMap<String, SavedSourceFilterConfig>? = null
    private val ioExecutor = Executors.newSingleThreadExecutor(AppThreads.factory("tm-filter-io"))

    private fun storeFile(context: Context): File = File(context.filesDir, FILE_NAME)

    @Synchronized
    private fun loadAll(context: Context): MutableMap<String, SavedSourceFilterConfig> {
        memCache?.let { return it }
        val map = mutableMapOf<String, SavedSourceFilterConfig>()
        val file = storeFile(context)
        if (file.exists() && file.length() > 0L) {
            runCatching {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val sourcesObj = root.optJSONObject("sources") ?: root
                val keys = sourcesObj.keys()
                while (keys.hasNext()) {
                    val sid = keys.next()
                    val o = sourcesObj.optJSONObject(sid) ?: continue
                    val presetsArr = o.optJSONArray("presets") ?: JSONArray()
                    val presets = mutableListOf<SavedFilterPreset>()
                    for (i in 0 until presetsArr.length()) {
                        val po = presetsArr.optJSONObject(i) ?: continue
                        val pName = po.optString("name", "").trim()
                        if (pName.isEmpty()) continue
                        presets.add(
                            SavedFilterPreset(
                                name = pName,
                                localSort = po.optString("localSort", "DEFAULT"),
                                values = po.optJSONObject("values") ?: JSONObject()
                            )
                        )
                    }
                    map[sid] = SavedSourceFilterConfig(
                        useFilters = o.optBoolean("useFilters", false),
                        useLatest = o.optBoolean("useLatest", false),
                        localSort = o.optString("localSort", "DEFAULT"),
                        values = o.optJSONObject("values") ?: JSONObject(),
                        presets = presets
                    )
                }
            }
        }
        memCache = map
        return map
    }

    @Synchronized
    private fun persist(context: Context, map: Map<String, SavedSourceFilterConfig>) {
        val snapshot = map.toMap()
        val appCtx = context.applicationContext
        ioExecutor.execute {
            runCatching {
                val sourcesObj = JSONObject()
                for ((sid, cfg) in snapshot) {
                    val presetsArr = JSONArray()
                    for (p in cfg.presets) {
                        presetsArr.put(
                            JSONObject()
                                .put("name", p.name)
                                .put("localSort", p.localSort)
                                .put("values", p.values)
                        )
                    }
                    sourcesObj.put(
                        sid,
                        JSONObject()
                            .put("useFilters", cfg.useFilters)
                            .put("useLatest", cfg.useLatest)
                            .put("localSort", cfg.localSort)
                            .put("values", cfg.values)
                            .put("presets", presetsArr)
                    )
                }
                val payload = JSONObject().put("version", 1).put("sources", sourcesObj).toString()
                val file = storeFile(appCtx)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                tmp.writeText(payload, Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(payload, Charsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    @Synchronized
    fun load(context: Context, sourceId: Long): SavedSourceFilterConfig =
        loadAll(context)[sourceId.toString()] ?: SavedSourceFilterConfig()

    @Synchronized
    fun saveActive(
        context: Context,
        sourceId: Long,
        useFilters: Boolean,
        useLatest: Boolean,
        localSort: String,
        filters: FilterList,
        defaultState: Array<Any?> = emptyArray()
    ) {
        val map = loadAll(context)
        val key = sourceId.toString()
        val prev = map[key] ?: SavedSourceFilterConfig()
        map[key] = prev.copy(
            useFilters = useFilters,
            useLatest = useLatest,
            localSort = localSort,
            values = serializeDiff(filters, defaultState)
        )
        persist(context, map)
    }

    @Synchronized
    fun clearActive(context: Context, sourceId: Long) {
        val map = loadAll(context)
        val key = sourceId.toString()
        val prev = map[key] ?: return
        map[key] = prev.copy(
            useFilters = false,
            localSort = "DEFAULT",
            values = JSONObject()
        )
        persist(context, map)
    }

    @Synchronized
    fun savePreset(
        context: Context,
        sourceId: Long,
        name: String,
        localSort: String,
        filters: FilterList,
        defaultState: Array<Any?> = emptyArray()
    ): List<SavedFilterPreset> {
        val cleanName = name.trim()
        val map = loadAll(context)
        val key = sourceId.toString()
        val prev = map[key] ?: SavedSourceFilterConfig()
        if (cleanName.isEmpty()) return prev.presets
        val nextPresets = prev.presets.filterNot { it.name.equals(cleanName, ignoreCase = true) }.toMutableList()
        nextPresets.add(
            SavedFilterPreset(
                name = cleanName,
                localSort = localSort,
                values = serializeDiff(filters, defaultState)
            )
        )
        map[key] = prev.copy(presets = nextPresets)
        persist(context, map)
        return nextPresets
    }

    @Synchronized
    fun deletePreset(context: Context, sourceId: Long, name: String): List<SavedFilterPreset> {
        val map = loadAll(context)
        val key = sourceId.toString()
        val prev = map[key] ?: return emptyList()
        val nextPresets = prev.presets.filterNot { it.name.equals(name, ignoreCase = true) }
        map[key] = prev.copy(presets = nextPresets)
        persist(context, map)
        return nextPresets
    }

    fun serializeFilters(filters: FilterList): JSONObject = serializeList(filters)

    /**
     * Compact diff serializer: persists only filter entries that differ from defaults,
     * shrinking filter_configs.json from ~138 KB to <1 KB.
     */
    fun serializeDiff(filters: List<Filter<*>>, defaults: Array<Any?>): JSONObject {
        if (defaults.isEmpty()) return serializeList(filters)
        val out = JSONObject()
        filters.forEachIndexed { idx, filter ->
            val key = "$idx|${filter.name}"
            val def = if (idx < defaults.size) defaults[idx] else null
            when (filter) {
                is Filter.CheckBox -> if (filter.state != (def as? Boolean ?: false)) {
                    out.put(key, filter.state)
                }
                is Filter.TriState -> if (filter.state != (def as? Int ?: Filter.TriState.STATE_IGNORE)) {
                    out.put(key, filter.state)
                }
                is Filter.Select<*> -> if (filter.state != (def as? Int ?: 0)) {
                    out.put(key, filter.state)
                }
                is Filter.Text -> if (filter.state != (def as? String ?: "")) {
                    out.put(key, filter.state)
                }
                is Filter.Sort -> {
                    val sel = filter.state
                    if (sel != (def as? Filter.Sort.Selection) && sel != null) {
                        out.put(key, JSONObject().put("index", sel.index).put("ascending", sel.ascending))
                    }
                }
                is Filter.Group<*> -> {
                    val children = filter.state.filterIsInstance<Filter<*>>()
                    if (children.isNotEmpty()) {
                        @Suppress("UNCHECKED_CAST")
                        val childDef = def as? Array<Any?> ?: emptyArray()
                        val diff = serializeDiff(children, childDef)
                        if (diff.length() > 0) out.put(key, diff)
                    }
                }
                else -> Unit
            }
        }
        return out
    }

    /** Fast zero-JSON in-memory snapshot for dialog open/cancel and active count badges. */
    fun captureState(list: List<Filter<*>>): Array<Any?> {
        val out = arrayOfNulls<Any>(list.size)
        for (i in list.indices) {
            out[i] = when (val f = list[i]) {
                is Filter.CheckBox -> f.state
                is Filter.TriState -> f.state
                is Filter.Select<*> -> f.state
                is Filter.Text -> f.state
                is Filter.Sort -> f.state?.let { Filter.Sort.Selection(it.index, it.ascending) }
                is Filter.Group<*> -> captureState(f.state.filterIsInstance<Filter<*>>())
                else -> null
            }
        }
        return out
    }

    fun restoreState(list: List<Filter<*>>, state: Array<Any?>) {
        val n = minOf(list.size, state.size)
        for (i in 0 until n) {
            val v = state[i]
            when (val f = list[i]) {
                is Filter.CheckBox -> if (v is Boolean) f.state = v
                is Filter.TriState -> if (v is Int) f.state = v
                is Filter.Select<*> -> if (v is Int && f.values.isNotEmpty()) {
                    f.state = v.coerceIn(0, f.values.lastIndex)
                }
                is Filter.Text -> if (v is String) f.state = v
                is Filter.Sort -> f.state = (v as? Filter.Sort.Selection)?.let {
                    Filter.Sort.Selection(it.index, it.ascending)
                }
                is Filter.Group<*> -> if (v is Array<*>) {
                    @Suppress("UNCHECKED_CAST")
                    restoreState(f.state.filterIsInstance<Filter<*>>(), v as Array<Any?>)
                }
                else -> Unit
            }
        }
    }

    fun countActiveFast(list: List<Filter<*>>, defaults: Array<Any?>): Int {
        var count = 0
        for (i in list.indices) {
            val d = if (i < defaults.size) defaults[i] else null
            when (val f = list[i]) {
                is Filter.CheckBox -> if (f.state != (d as? Boolean ?: false)) count++
                is Filter.TriState -> if (f.state != (d as? Int ?: Filter.TriState.STATE_IGNORE)) count++
                is Filter.Select<*> -> if (f.state != (d as? Int ?: 0)) count++
                is Filter.Text -> if (f.state != (d as? String ?: "")) count++
                is Filter.Sort -> if (f.state != (d as? Filter.Sort.Selection)) count++
                is Filter.Group<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    count += countGroupActiveFast(f, d as? Array<Any?>)
                }
                else -> Unit
            }
        }
        return count
    }

    fun countGroupActiveFast(group: Filter.Group<*>, defaultGroupState: Array<Any?>?): Int {
        val children = group.state.filterIsInstance<Filter<*>>()
        return countActiveFast(children, defaultGroupState ?: emptyArray())
    }

    private fun serializeList(list: List<Filter<*>>): JSONObject {
        val out = JSONObject()
        list.forEachIndexed { idx, filter ->
            val key = "$idx|${filter.name}"
            when (filter) {
                is Filter.CheckBox -> out.put(key, filter.state)
                is Filter.TriState -> out.put(key, filter.state)
                is Filter.Select<*> -> out.put(key, filter.state)
                is Filter.Text -> out.put(key, filter.state)
                is Filter.Sort -> {
                    val sel = filter.state
                    if (sel != null) {
                        out.put(key, JSONObject().put("index", sel.index).put("ascending", sel.ascending))
                    }
                }
                is Filter.Group<*> -> {
                    val children = filter.state.filterIsInstance<Filter<*>>()
                    if (children.isNotEmpty()) {
                        out.put(key, serializeList(children))
                    }
                }
                else -> Unit
            }
        }
        return out
    }

    fun applySerialized(filters: FilterList, saved: JSONObject): Int =
        applyToList(filters, saved)

    private fun findValue(saved: JSONObject, idx: Int, name: String): Any? {
        val exactKey = "$idx|$name"
        if (saved.has(exactKey)) return saved.opt(exactKey)
        val suffix = "|$name"
        val keys = saved.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k.endsWith(suffix)) return saved.opt(k)
        }
        return null
    }

    private fun applyToList(list: List<Filter<*>>, saved: JSONObject): Int {
        var applied = 0
        list.forEachIndexed { idx, filter ->
            val v = findValue(saved, idx, filter.name) ?: return@forEachIndexed
            when (filter) {
                is Filter.CheckBox -> if (v is Boolean) {
                    filter.state = v
                    applied++
                }
                is Filter.TriState -> if (v is Number) {
                    filter.state = v.toInt().coerceIn(0, 2)
                    applied++
                }
                is Filter.Select<*> -> if (v is Number && filter.values.isNotEmpty()) {
                    filter.state = v.toInt().coerceIn(0, filter.values.lastIndex)
                    applied++
                }
                is Filter.Text -> if (v is String) {
                    filter.state = v
                    applied++
                }
                is Filter.Sort -> if (v is JSONObject && filter.values.isNotEmpty()) {
                    val sIdx = v.optInt("index", -1)
                    if (sIdx in filter.values.indices) {
                        filter.state = Filter.Sort.Selection(sIdx, v.optBoolean("ascending", false))
                        applied++
                    }
                }
                is Filter.Group<*> -> if (v is JSONObject) {
                    val children = filter.state.filterIsInstance<Filter<*>>()
                    applied += applyToList(children, v)
                }
                else -> Unit
            }
        }
        return applied
    }

    fun countActiveFilters(current: FilterList, defaults: FilterList): Int =
        countListActive(current, defaults)

    fun countActiveFilters(current: FilterList, defaultSnapshot: JSONObject): Int =
        countListActiveJson(current, defaultSnapshot)

    fun countGroupActive(group: Filter.Group<*>, defaultGroup: Filter.Group<*>?): Int {
        val curChildren = group.state.filterIsInstance<Filter<*>>()
        val defChildren = defaultGroup?.state?.filterIsInstance<Filter<*>>() ?: emptyList()
        return countListActive(curChildren, defChildren)
    }

    fun countGroupActiveJson(group: Filter.Group<*>, defaultGroupJson: JSONObject?): Int {
        val curChildren = group.state.filterIsInstance<Filter<*>>()
        return countListActiveJson(curChildren, defaultGroupJson ?: JSONObject())
    }

    private fun countListActiveJson(current: List<Filter<*>>, defaults: JSONObject): Int {
        var count = 0
        current.forEachIndexed { idx, f ->
            val v = findValue(defaults, idx, f.name)
            when (f) {
                is Filter.CheckBox -> {
                    val d = if (v is Boolean) v else false
                    if (f.state != d) count++
                }
                is Filter.TriState -> {
                    val d = if (v is Number) v.toInt() else Filter.TriState.STATE_IGNORE
                    if (f.state != d) count++
                }
                is Filter.Select<*> -> {
                    val d = if (v is Number) v.toInt() else 0
                    if (f.state != d) count++
                }
                is Filter.Text -> {
                    val d = if (v is String) v else ""
                    if (f.state != d) count++
                }
                is Filter.Sort -> {
                    val d = if (v is JSONObject) {
                        Filter.Sort.Selection(v.optInt("index", -1), v.optBoolean("ascending", false))
                    } else null
                    if (f.state != d) count++
                }
                is Filter.Group<*> -> {
                    count += countGroupActiveJson(f, v as? JSONObject)
                }
                else -> Unit
            }
        }
        return count
    }

    private fun countListActive(current: List<Filter<*>>, defaults: List<Filter<*>>): Int {
        var count = 0
        current.forEachIndexed { idx, f ->
            val def = defaults.getOrNull(idx)?.takeIf { it.name == f.name }
                ?: defaults.firstOrNull { it.name == f.name && it::class == f::class }
            when (f) {
                is Filter.CheckBox -> {
                    val d = (def as? Filter.CheckBox)?.state ?: false
                    if (f.state != d) count++
                }
                is Filter.TriState -> {
                    val d = (def as? Filter.TriState)?.state ?: Filter.TriState.STATE_IGNORE
                    if (f.state != d) count++
                }
                is Filter.Select<*> -> {
                    val d = (def as? Filter.Select<*>)?.state ?: 0
                    if (f.state != d) count++
                }
                is Filter.Text -> {
                    val d = (def as? Filter.Text)?.state ?: ""
                    if (f.state != d) count++
                }
                is Filter.Sort -> {
                    val d = (def as? Filter.Sort)?.state
                    if (f.state != d) count++
                }
                is Filter.Group<*> -> {
                    count += countGroupActive(f, def as? Filter.Group<*>)
                }
                else -> Unit
            }
        }
        return count
    }

    fun selectTagInFilters(filters: FilterList, tagName: String): Boolean {
        val target = tagName.trim()
        if (target.isEmpty()) return false
        return selectTagInList(filters, target)
    }

    private fun selectTagInList(list: List<Filter<*>>, target: String): Boolean {
        for (f in list) {
            when (f) {
                is Filter.TriState -> if (f.name.equals(target, ignoreCase = true)) {
                    f.state = Filter.TriState.STATE_INCLUDE
                    return true
                }
                is Filter.CheckBox -> if (f.name.equals(target, ignoreCase = true)) {
                    f.state = true
                    return true
                }
                is Filter.Select<*> -> {
                    val matchIdx = f.values.indexOfFirst { it?.toString()?.equals(target, ignoreCase = true) == true }
                    if (matchIdx >= 0) {
                        f.state = matchIdx
                        return true
                    }
                }
                is Filter.Group<*> -> {
                    val children = f.state.filterIsInstance<Filter<*>>()
                    if (selectTagInList(children, target)) return true
                }
                else -> Unit
            }
        }
        return false
    }
}
