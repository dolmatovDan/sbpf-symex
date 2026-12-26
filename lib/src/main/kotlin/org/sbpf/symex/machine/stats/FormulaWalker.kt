package org.sbpf.symex.machine.stats

import io.ksmt.expr.KApp
import io.ksmt.expr.KExpr
import org.sbpf.symex.result.Histogram
import org.usvm.UCollectionReading
import org.usvm.UIsExpr
import org.usvm.collection.array.UAllocatedArrayReading
import org.usvm.collection.array.UInputArrayReading
import org.usvm.collection.array.USymbolicArrayCopyAdapter
import org.usvm.memory.UPinpointUpdateNode
import org.usvm.memory.URangedUpdateNode
import org.usvm.memory.USymbolicCollectionUpdates
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

// Shape of formulas: depth, size and the symbolic collection reads in them (memory-notes.md, 7.6).
//
// Terms are a DAG: KSMT interns them, so equal subterms are one object, and the size of a formula is the number of
// its distinct nodes, not of a tree. Depth counts every node (bitvector operations, ite, boolean connectives).
// A collection read is not a KApp: its address part (the index, and the array reference of an input array) is
// walked like arguments, and its update log is measured separately, as the length of the log it carries into the
// solver. Depth and size do not include the log. The reads of a query do: usvm translates the whole log, so the
// reads in it (in the keys, guards and values of its writes, and in the source of a copy) reach the solver too.
//
// Every walk visits all distinct nodes of its formulas: the size and the reads of a query need them, so a query is
// walked whole even when it repeats the constraints of an earlier one. Only depths, unique terms and the reads seen
// so far carry over.
// Depths are memoized for the whole run in a weak map: the usvm context collects unreachable terms
// (AstManagementMode.GC), and a strong map would keep every term of the run alive. Values are numbers, so an entry
// never keeps its own key.
internal class FormulaWalker {
    private val depths = WeakHashMap<KExpr<*>, Int>()
    private val seenReadings: MutableSet<UCollectionReading<*, *, *>> = Collections.newSetFromMap(WeakHashMap())

    // Terms whose depth was computed for the first time; a term collected and built anew counts again.
    var uniqueTerms = 0L
        private set

    val uniqueReadingLog = HistogramBuilder()

    // One formula or a set of them: the depth of the deepest, the distinct nodes, the reads among them.
    class Shape(val depth: Int, val size: Int, val readings: List<UCollectionReading<*, *, *>>)

    // queryReads: the roots are a solver query, so their reads reach the solver and enter uniqueReadingLog.
    fun walk(roots: Iterable<KExpr<*>>, queryReads: Boolean = true): Shape {
        // false: children are pushed, true: depth is known.
        val state = IdentityHashMap<KExpr<*>, Boolean>()
        val readings = mutableListOf<UCollectionReading<*, *, *>>()
        var depth = 0
        val stack = ArrayDeque<KExpr<*>>()
        for (root in roots) {
            stack.addLast(root)
            while (stack.isNotEmpty()) {
                val expr = stack.last()
                when (state[expr]) {
                    true -> stack.removeLast()
                    false -> {
                        stack.removeLast()
                        finish(expr)
                        state[expr] = true
                        if (expr is UCollectionReading<*, *, *>) readings += expr
                    }
                    null -> {
                        state[expr] = false
                        children(expr).filterTo(stack) { state[it] == null }
                    }
                }
            }
            depth = maxOf(depth, depths.getValue(root))
        }
        if (queryReads) {
            readings += readingsInLogs(readings, visited = state.keys)
            for (reading in readings) {
                if (seenReadings.add(reading)) uniqueReadingLog.add(logLength(reading))
            }
        }
        return Shape(depth, state.size, readings)
    }

    // Reads nested in the logs of the given reads, transitively; visited are the terms already walked.
    private fun readingsInLogs(
        readings: List<UCollectionReading<*, *, *>>,
        visited: Set<KExpr<*>>,
    ): List<UCollectionReading<*, *, *>> {
        val seen: MutableSet<KExpr<*>> = Collections.newSetFromMap(IdentityHashMap())
        seen += visited
        val found = mutableListOf<UCollectionReading<*, *, *>>()
        val work = ArrayDeque<KExpr<*>>()
        val logs = ArrayDeque<USymbolicCollectionUpdates<*, *>>()
        val seenLogs: MutableSet<USymbolicCollectionUpdates<*, *>> = Collections.newSetFromMap(IdentityHashMap())
        fun push(term: KExpr<*>) {
            if (seen.add(term)) work += term
        }
        fun enqueue(log: USymbolicCollectionUpdates<*, *>) {
            if (seenLogs.add(log)) logs += log
        }
        readings.forEach { enqueue(it.collection.updates) }
        while (logs.isNotEmpty() || work.isNotEmpty()) {
            while (logs.isNotEmpty()) {
                collectLogTerms(logs.removeLast(), ::push, ::enqueue)
            }
            while (work.isNotEmpty()) {
                val expr = work.removeLast()
                if (expr is UCollectionReading<*, *, *>) {
                    found += expr
                    enqueue(expr.collection.updates)
                }
                children(expr).forEach(::push)
            }
        }
        return found
    }

    // A copy can refer to a snapshot containing earlier copies of the same memory.
    private fun collectLogTerms(
        updates: USymbolicCollectionUpdates<*, *>,
        push: (KExpr<*>) -> Unit,
        enqueue: (USymbolicCollectionUpdates<*, *>) -> Unit,
    ) {
        for (node in updates) {
            push(node.guard)
            when (node) {
                is UPinpointUpdateNode<*, *> -> {
                    keyTerms(node.key).forEach(push)
                    push(pinpointValue(node))
                }
                is URangedUpdateNode<*, *, *, *> -> {
                    enqueue(node.sourceCollection.updates)
                    val adapter = node.adapter
                    if (adapter is USymbolicArrayCopyAdapter<*, *, *>) {
                        keyTerms(adapter.srcFrom).forEach(push)
                        keyTerms(adapter.dstFrom).forEach(push)
                        keyTerms(adapter.dstTo).forEach(push)
                    }
                }
            }
        }
    }

    // A key is a term (allocated arrays) or a pair of a reference and an index (input arrays).
    private fun keyTerms(key: Any?): List<KExpr<*>> = when (key) {
        is KExpr<*> -> listOf(key)
        is Pair<*, *> -> listOfNotNull(key.first as? KExpr<*>, key.second as? KExpr<*>)
        else -> emptyList()
    }

    // The value field is internal to usvm; value(key, null) returns it uncomposed.
    @Suppress("UNCHECKED_CAST")
    private fun pinpointValue(node: UPinpointUpdateNode<*, *>): KExpr<*> =
        (node as UPinpointUpdateNode<Any?, *>).value(node.key, null)

    // Depth of a value that is not a query (a register, a stored value): its reads are not solver reads.
    fun depth(expr: KExpr<*>): Int = walk(listOf(expr), queryReads = false).depth

    // Children are finished before their parent: the stack pops them first.
    private fun finish(expr: KExpr<*>) {
        if (expr in depths) return
        val depth = 1 + (children(expr).maxOfOrNull { depths.getValue(it) } ?: 0)
        depths[expr] = depth
        uniqueTerms++
    }

    private fun children(expr: KExpr<*>): List<KExpr<*>> = when (expr) {
        is KApp<*, *> -> expr.args
        is UAllocatedArrayReading<*, *, *> -> listOf(expr.index)
        is UInputArrayReading<*, *, *> -> listOf(expr.address, expr.index)
        // Type constraints of usvm (input0 and the array references in every query).
        is UIsExpr<*> -> listOf(expr.ref)
        // Other collection reads (fields, lengths, maps) and symbols: the memory model does not create them.
        else -> emptyList()
    }

    companion object {
        fun logLength(reading: UCollectionReading<*, *, *>): Int = reading.collection.updates.count()
    }
}

// Accumulates a Histogram (RunStats) value by value.
internal class HistogramBuilder {
    private val values = sortedMapOf<Int, Int>()
    private var count = 0
    private var sum = 0L
    private var max = 0

    fun add(value: Int) {
        values.merge(value, 1, Int::plus)
        count++
        sum += value
        max = maxOf(max, value)
    }

    fun build() = Histogram(count, sum, max, values.toMap())
}
