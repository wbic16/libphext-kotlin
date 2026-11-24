package io.phext.libphext

import java.io.File
import java.util.Base64

// Benchmark harness for libphext-kotlin scroll stores — before/after discipline.
// Identical workloads to the Python reference harness (benchmark_stores.py):
//   A  2,000 sequential inserts at increasing coordinates
//   B  500 alternating insert/remove pairs at the tail boundary
//   C  5,000 seeded random fetches (targets generated ONCE with Python
//      random.Random(20261124), read from targets.txt — same list every port)
// Corpus: scroll texts from tasks.phext, phokenized with this tree's own
// library, texts of 20..1200 chars cycled in order.
// Store paths are accessed reflectively so the SAME harness compiles and
// runs against the pristine tree (string path only) and the work tree.
// Usage: BenchmarkStoresKt <tasks.phext> <targets.txt> <label>

private fun coordA(i: Int): Coordinate =
    Coordinate(
        ZCoordinate(1, 1, 1), YCoordinate(1, 1, 1),
        XCoordinate(1, ((i / 50) % 40 + 1).toLong(), (i % 50 + 1).toLong())
    )

private fun coordOf(c: List<Long>): Coordinate =
    Coordinate(
        ZCoordinate(c[0], c[1], c[2]), YCoordinate(c[3], c[4], c[5]),
        XCoordinate(c[6], c[7], c[8])
    )

private class StoreHandle(val name: String, val obj: Any) {
    private val cls = obj.javaClass
    fun insert(c: Coordinate, t: String) =
        cls.getMethod("insert", Coordinate::class.java, String::class.java).invoke(obj, c, t)
    fun remove(c: Coordinate) =
        cls.getMethod("remove", Coordinate::class.java).invoke(obj, c)
    fun fetch(c: Coordinate): String =
        cls.getMethod("fetch", Coordinate::class.java).invoke(obj, c) as String
    fun serialize(): String = cls.getMethod("serialize").invoke(obj) as String
    fun stats(): String = try {
        val cap = cls.getMethod("getCapacity").invoke(obj)
        val rs = cls.getMethod("getResizeCount").invoke(obj)
        val cp = cls.getMethod("getElementsCopied").invoke(obj)
        " [capacity $cap, resizes $rs, elements copied $cp]"
    } catch (e: Exception) { "" }
    fun resetStats() = try { cls.getMethod("resetStats").invoke(obj) } catch (e: Exception) {}
}

private fun openStore(name: String, className: String, buffer: String): StoreHandle? = try {
    val cls = Class.forName(className)
    val obj = cls.getConstructor(String::class.java).newInstance(buffer)
    StoreHandle(name, obj)
} catch (e: ClassNotFoundException) { null }

private fun fmt(s: Double) = String.format("%.3f", s)

fun main(args: Array<String>) {
    val corpusRaw = File(args[0]).readText(Charsets.UTF_8)
    val targets = File(args[1]).readLines().filter { it.isNotBlank() }
        .map { line -> coordOf(line.split(",").map { it.trim().toLong() }) }
    val label = if (args.size > 2) args[2] else ""
    val corpus = phokenize(corpusRaw).map { it.scroll }.filter { it.length in 20..1200 }
    val mean = corpus.sumOf { it.length }.toDouble() / corpus.size
    println("benchmark_stores label='$label' (kotlin, reflective store access)")
    println("host=${System.getProperty("os.name")} java=${System.getProperty("java.version")}")
    println("corpus: ${corpus.size} texts from tasks.phext (20..1200 chars, mean ${mean.toInt()}), cycled")
    println("workloads: A=2000 inserts, B=500 insert/remove pairs, C=5000 fetches, seed=20261124")
    println()
    fun text(i: Int) = corpus[i % corpus.size]

    // A: sequential inserts
    var t0 = System.nanoTime()
    var bufA = ""
    for (i in 0 until 2000) bufA = insert(bufA, coordA(i), text(i))
    val aString = (System.nanoTime() - t0) / 1e9
    println("A string      edits: ${fmt(aString)}s  (final buffer ${bufA.length} chars)")
    val storeNames = listOf(
        "dynamic" to "io.phext.libphext.DynamicPhext",
        "transitive" to "io.phext.libphext.TransitivePhext"
    )
    for ((name, cls) in storeNames) {
        val store = openStore(name, cls, "")
        if (store == null) { println("A $name NOT PRESENT in this tree"); continue }
        t0 = System.nanoTime()
        for (i in 0 until 2000) store.insert(coordA(i), text(i))
        val tEdit = (System.nanoTime() - t0) / 1e9
        t0 = System.nanoTime()
        val out = store.serialize()
        val tSer = (System.nanoTime() - t0) / 1e9
        check(out == bufA) { "$name: workload A serialization differs from string path" }
        println("A $name edits: ${fmt(tEdit)}s  serialize: ${fmt(tSer)}s  total: ${fmt(tEdit + tSer)}s${store.stats()}")
    }
    println()

    // B: tail insert/remove pairs
    val base = (0 until 256).map { PositionedScroll(coordA(it), text(it)) }.toMutableList()
    val baseBuf = dephokenize(base)
    val tail = coordOf(listOf(1, 1, 1, 1, 1, 1, 2, 1, 1))
    val tailText = "tail boundary scroll\nsecond line\n"
    var bufB = baseBuf
    t0 = System.nanoTime()
    repeat(500) { bufB = insert(bufB, tail, tailText); bufB = remove(bufB, tail) }
    val bString = (System.nanoTime() - t0) / 1e9
    check(bufB == baseBuf)
    println("B string      pairs: ${fmt(bString)}s")
    for ((name, cls) in storeNames) {
        val store = openStore(name, cls, baseBuf)
        if (store == null) { println("B $name NOT PRESENT in this tree"); continue }
        store.resetStats()
        t0 = System.nanoTime()
        repeat(500) { store.insert(tail, tailText); store.remove(tail) }
        val tPairs = (System.nanoTime() - t0) / 1e9
        check(store.serialize() == baseBuf) { "$name: workload B end state differs" }
        println("B $name pairs: ${fmt(tPairs)}s${store.stats()}")
    }
    println()

    // C: random fetches
    t0 = System.nanoTime()
    val expected = targets.map { fetch(bufA, it) }
    val cString = (System.nanoTime() - t0) / 1e9
    println("C string      fetches: ${fmt(cString)}s")
    for ((name, cls) in storeNames) {
        val store = openStore(name, cls, bufA)
        if (store == null) { println("C $name NOT PRESENT in this tree"); continue }
        t0 = System.nanoTime()
        val got = targets.map { store.fetch(it) }
        val tFetch = (System.nanoTime() - t0) / 1e9
        check(got == expected) { "$name: workload C fetch results differ" }
        println("C $name fetches: ${fmt(tFetch)}s")
    }
    println()
    println("all cross-path assertions passed (serializations and fetches identical)")
    // silence unused warning for Base64 import parity with corpus tooling
    check(Base64.getEncoder() != null)
}
