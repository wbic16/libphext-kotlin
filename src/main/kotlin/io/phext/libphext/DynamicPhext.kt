package io.phext.libphext

/**
 * Scroll stores: persistent, mutable alternatives to the buffer-in /
 * buffer-out top-level API in Phext.kt (added in 0.7.0, additive — no
 * existing API behavior changes).
 *
 * The top-level functions operate on immutable strings: every
 * insert/replace/remove walks and rebuilds the whole buffer, so a
 * sequence of N edits on a growing phext costs O(N x size). The stores
 * below pay the phokenize once, mutate in place, and serialize on
 * demand; [serialize] is byte-identical to the string path over any
 * edit sequence.
 *
 * Edit semantics are the string path's own, exactly: insert at an
 * existing coordinate concatenates old text before new, replace
 * overwrites, fetch returns the scroll's text or "". Degenerate
 * empty-text edits follow the normalized string semantics (as in the
 * Python reference stores): replace(coord, "") removes the scroll
 * (exactly [remove]), and insert of "" is a no-op. The stores never
 * create an empty scroll through an edit.
 */
public interface ScrollStore {
    /** Number of scroll positions currently held. */
    public val size: Int

    /** The scroll text at [coord], or "" when there is none. */
    public fun fetch(coord: Coordinate): String

    /** Insert: existing text at [coord] is kept, [text] appended after it. */
    public fun insert(coord: Coordinate, text: String)

    /** Replace: the scroll at [coord] becomes [text] ("" removes it). */
    public fun replace(coord: Coordinate, text: String)

    /** Insert when [overwrite] is false, replace when it is true. */
    public fun update(coord: Coordinate, text: String, overwrite: Boolean)

    /** Remove the scroll at [coord], if any. */
    public fun remove(coord: Coordinate)

    /** Replace the store's contents with the scrolls phokenized from [buffer]. */
    public fun load(buffer: String)

    /** All held scrolls, in coordinate order. */
    public fun scrolls(): List<PositionedScroll>

    /** The canonical phext serialization — byte-identical to the string path. */
    public fun serialize(): String

    public operator fun contains(coord: Coordinate): Boolean
}

/**
 * Capacity-managed dynamic-array scroll store (the classic dynamic
 * table, CLRS problem 3-5): scrolls are held in coordinate order in an
 * array with explicit capacity. Capacity starts at 1, **doubles when
 * full**, and **shrinks only at quarter-full** (`size <= capacity / 4`)
 * — never at half-full, which thrashes: at a resize boundary,
 * alternating inserts and deletes would each copy the whole array.
 * With the quarter-full rule a halving leaves the array at most half
 * full, so a grow can never immediately follow a shrink, and tail
 * append/pop are amortized O(1). Resizes are instrumented
 * ([resizeCount], [elementsCopied]) so tests can assert the amortized
 * behavior directly.
 *
 * Lookup is a binary search over the coordinate-ordered array.
 */
public class DynamicPhext @JvmOverloads constructor(
    buffer: String = "",
    private val shrinkDivisor: Int = 4,
) : ScrollStore {
    // shrinkDivisor is the load denominator at which the array halves:
    // the correct strategy is 4 (quarter full). The value 2 reproduces
    // the textbook's bad half-full strategy and exists so the thrash
    // test can measure it; production use should never pass it.
    init {
        require(shrinkDivisor >= 2) { "shrinkDivisor must be >= 2" }
    }

    private var data: Array<PositionedScroll?> = arrayOfNulls(MIN_CAPACITY)
    private var n: Int = 0

    public var capacity: Int = MIN_CAPACITY
        private set

    public var resizeCount: Int = 0
        private set

    public var elementsCopied: Int = 0
        private set

    public fun resetStats() {
        resizeCount = 0
        elementsCopied = 0
    }

    override val size: Int get() = n

    init {
        if (buffer.isNotEmpty()) load(buffer)
    }

    // -- capacity machinery --

    private fun resize(newCapacity: Int) {
        val newData: Array<PositionedScroll?> = arrayOfNulls(newCapacity)
        for (i in 0 until n) newData[i] = data[i]
        data = newData
        capacity = newCapacity
        resizeCount += 1
        elementsCopied += n
    }

    private fun growIfFull() {
        if (n == capacity) resize(2 * capacity)
    }

    private fun shrinkIfSparse() {
        if (capacity > MIN_CAPACITY && n <= capacity / shrinkDivisor) {
            resize(maxOf(MIN_CAPACITY, capacity / 2))
        }
    }

    // -- loading and serialization --

    override fun load(buffer: String) {
        capacity = MIN_CAPACITY
        data = arrayOfNulls(MIN_CAPACITY)
        n = 0
        resetStats()
        for (ps in phokenize(buffer)) push(ps)
    }

    override fun scrolls(): List<PositionedScroll> = List(n) { data[it]!! }

    override fun serialize(): String = dephokenize(scrolls().toMutableList())

    // -- lookup: binary search over the coordinate-ordered array --

    /** Returns (index, found); when not found, index is the insertion point. */
    private fun find(coord: Coordinate): Pair<Int, Boolean> {
        var lo = 0
        var hi = n
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val cmp = data[mid]!!.coord.compareTo(coord)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid
                else -> return mid to true
            }
        }
        return lo to false
    }

    override fun fetch(coord: Coordinate): String {
        val (index, found) = find(coord)
        return if (found) data[index]!!.scroll else ""
    }

    override fun contains(coord: Coordinate): Boolean = find(coord).second

    // -- edits: string-path semantics, in place --

    private fun push(ps: PositionedScroll) {
        growIfFull()
        data[n] = ps
        n += 1
    }

    /** Amortized O(1) tail append; [coord] must extend the current tail. */
    public fun append(coord: Coordinate, text: String) {
        require(n == 0 || coord > data[n - 1]!!.coord) {
            "append requires a coordinate past the current tail"
        }
        if (text.isEmpty()) return
        push(PositionedScroll(coord.deepCopy(), text))
    }

    override fun update(coord: Coordinate, text: String, overwrite: Boolean) {
        val (index, found) = find(coord)
        if (found) {
            if (text.isEmpty()) {
                if (overwrite) removeAt(index)
                return
            }
            val newText = if (overwrite) text else data[index]!!.scroll + text
            data[index] = PositionedScroll(coord.deepCopy(), newText)
            return
        }
        if (text.isEmpty()) return
        growIfFull()
        for (i in n downTo index + 1) data[i] = data[i - 1]
        data[index] = PositionedScroll(coord.deepCopy(), text)
        n += 1
    }

    override fun insert(coord: Coordinate, text: String) = update(coord, text, false)

    override fun replace(coord: Coordinate, text: String) = update(coord, text, true)

    private fun removeAt(index: Int) {
        for (i in index until n - 1) data[i] = data[i + 1]
        n -= 1
        data[n] = null
        shrinkIfSparse()
    }

    override fun remove(coord: Coordinate) {
        val (index, found) = find(coord)
        if (found) removeAt(index)
    }

    public companion object {
        private const val MIN_CAPACITY: Int = 1
    }
}
