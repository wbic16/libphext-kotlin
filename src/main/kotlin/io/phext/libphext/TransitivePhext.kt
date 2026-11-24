package io.phext.libphext

/**
 * Branching hash-map scroll store (added in 0.7.0, additive).
 *
 * The structure the original Phext Notepad used: hash maps of hash
 * maps, transitively. A coordinate is addressed by walking one hash
 * map per dimension — the library map's values are shelf maps, whose
 * values are series maps, and so on down to scroll maps whose values
 * are scroll text. Fetch, insert, and remove touch exactly one map
 * per dimension: no sort, no scan, no binary search, and no
 * dependence on how many scrolls the phext holds.
 *
 * The structure is dimension-generic, not a fixed 9-level chain.
 * [BranchingMap] is one recursive generic class — a hash map of
 * dimension d whose values are hash maps of dimension d−1,
 * recursively, down to leaves — with fetch/put/remove/items all
 * defined recursively over the hierarchy. The depth is a parameter
 * of the instantiation, not of the structure: [TransitivePhext]
 * instantiates it at depth 9 because a phext coordinate has 9
 * dimensions, deriving the depth from [Coordinate] itself (the
 * component list of the default coordinate) rather than hardcoding it.
 *
 * Edit semantics are the string path's own, exactly, as in
 * [DynamicPhext]: insert at an existing coordinate concatenates old
 * text before new, replace overwrites, fetch returns text or "", and
 * the store never creates an empty scroll through an edit
 * (replace(coord, "") removes; insert of "" is a no-op — the
 * normalized string semantics). Serialization walks the hierarchy in
 * sorted key order at every level, which is coordinate order, so
 * [serialize] is byte-identical to the string path over any edit
 * sequence.
 */
public class BranchingMap<V>(public val depth: Int) {
    init {
        require(depth >= 1) { "depth must be >= 1" }
    }

    // Internal node: HashMap<Long, Any> whose values are either another
    // node (levels above the leaves) or a V (at the leaf level).
    private val root: HashMap<Long, Any> = HashMap()

    public var size: Int = 0
        private set

    private fun checkKey(key: List<Long>) {
        require(key.size == depth) {
            "key has ${key.size} components, map depth is $depth"
        }
    }

    // -- fetch: one lookup per dimension, recursively --

    public fun fetch(key: List<Long>): V? {
        checkKey(key)
        return fetchAt(root, key, 0)
    }

    @Suppress("UNCHECKED_CAST")
    private fun fetchAt(node: HashMap<Long, Any>, key: List<Long>, level: Int): V? {
        val child = node[key[level]] ?: return null
        if (level == depth - 1) return child as V
        return fetchAt(child as HashMap<Long, Any>, key, level + 1)
    }

    public operator fun contains(key: List<Long>): Boolean = fetch(key) != null

    // -- put: descend recursively, branching new maps as needed --

    /** Store [value] at [key]; returns true when a new leaf was created. */
    public fun put(key: List<Long>, value: V): Boolean {
        checkKey(key)
        val created = putAt(root, key, 0, value)
        if (created) size += 1
        return created
    }

    @Suppress("UNCHECKED_CAST")
    private fun putAt(node: HashMap<Long, Any>, key: List<Long>, level: Int, value: V): Boolean {
        val component = key[level]
        if (level == depth - 1) {
            val created = component !in node
            node[component] = value as Any
            return created
        }
        val child = node.getOrPut(component) { HashMap<Long, Any>() } as HashMap<Long, Any>
        return putAt(child, key, level + 1, value)
    }

    // -- remove: recursive, pruning branches left empty --

    public fun remove(key: List<Long>): Boolean {
        checkKey(key)
        val removed = removeAt(root, key, 0)
        if (removed) size -= 1
        return removed
    }

    @Suppress("UNCHECKED_CAST")
    private fun removeAt(node: HashMap<Long, Any>, key: List<Long>, level: Int): Boolean {
        val component = key[level]
        if (level == depth - 1) {
            return node.remove(component) != null
        }
        val child = node[component] as? HashMap<Long, Any> ?: return false
        val removed = removeAt(child, key, level + 1)
        if (removed && child.isEmpty()) node.remove(component)
        return removed
    }

    // -- items: recursive traversal, sorted at every level, which is
    //    lexicographic (coordinate) order over the full key --

    public fun items(): List<Pair<List<Long>, V>> {
        val out = ArrayList<Pair<List<Long>, V>>()
        itemsAt(root, emptyList(), out)
        return out
    }

    @Suppress("UNCHECKED_CAST")
    private fun itemsAt(
        node: HashMap<Long, Any>,
        prefix: List<Long>,
        out: ArrayList<Pair<List<Long>, V>>,
    ) {
        for (component in node.keys.sorted()) {
            val value = node[component]!!
            if (value is HashMap<*, *>) {
                itemsAt(value as HashMap<Long, Any>, prefix + component, out)
            } else {
                out.add((prefix + component) to (value as V))
            }
        }
    }
}

/** The 9 components of a coordinate, in canonical (library..scroll) order. */
internal fun Coordinate.components(): List<Long> = listOf(
    z.library, z.shelf, z.series,
    y.collection, y.volume, y.book,
    x.chapter, x.section, x.scroll,
)

internal fun coordinateFromComponents(c: List<Long>): Coordinate {
    require(c.size == 9) { "a phext coordinate has 9 components, got ${c.size}" }
    return Coordinate(
        ZCoordinate(c[0], c[1], c[2]),
        YCoordinate(c[3], c[4], c[5]),
        XCoordinate(c[6], c[7], c[8]),
    )
}

/**
 * Phext scroll store over a [BranchingMap] at depth 9 — one hash-map
 * layer per coordinate dimension, leaves holding scroll text. The
 * depth is derived from [Coordinate], not hardcoded.
 */
public class TransitivePhext @JvmOverloads constructor(buffer: String = "") : ScrollStore {
    private val depth: Int = defaultCoordinate().components().size
    private var map: BranchingMap<String> = BranchingMap(depth)

    /** The branching depth (9 for phext coordinates). */
    public fun depth(): Int = depth

    override val size: Int get() = map.size

    init {
        if (buffer.isNotEmpty()) load(buffer)
    }

    override fun load(buffer: String) {
        map = BranchingMap(depth)
        for (ps in phokenize(buffer)) {
            map.put(ps.coord.components(), ps.scroll)
        }
    }

    override fun scrolls(): List<PositionedScroll> =
        map.items().map { (key, text) -> PositionedScroll(coordinateFromComponents(key), text) }

    override fun serialize(): String = dephokenize(scrolls().toMutableList())

    // -- lookup: 9 map lookups, independent of phext size --

    override fun fetch(coord: Coordinate): String = map.fetch(coord.components()) ?: ""

    override fun contains(coord: Coordinate): Boolean = coord.components() in map

    // -- edits: string-path semantics, by hash walk --

    override fun update(coord: Coordinate, text: String, overwrite: Boolean) {
        val key = coord.components()
        if (text.isEmpty()) {
            if (overwrite) map.remove(key)
            return
        }
        val newText = if (overwrite) {
            text
        } else {
            val existing = map.fetch(key)
            if (existing != null) existing + text else text
        }
        map.put(key, newText)
    }

    override fun insert(coord: Coordinate, text: String) = update(coord, text, false)

    override fun replace(coord: Coordinate, text: String) = update(coord, text, true)

    override fun remove(coord: Coordinate) {
        map.remove(coord.components())
    }

    /** A hash hierarchy has no tail; append is insert (API parity with [DynamicPhext.append]). */
    public fun append(coord: Coordinate, text: String) = insert(coord, text)
}
