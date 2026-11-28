package org.sbpf.symex.machine.stats

import io.ksmt.expr.KApp
import io.ksmt.expr.KExpr
import org.sbpf.symex.result.Histogram
import org.usvm.UCollectionReading
import org.usvm.UIsExpr
import org.usvm.collection.array.UAllocatedArrayReading
import org.usvm.collection.array.UInputArrayReading
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

// Shape of formulas: depth, size and the symbolic collection reads in them (memory-notes.md, 7.6).
//
// Terms are a DAG: KSMT interns them, so equal subterms are one object, and the size of a formula is the number of
// its distinct nodes, not of a tree. Depth counts every node (bitvector operations, ite, boolean connectives).
// A collection read is not a KApp: its address part (the index, and the array reference of an input array) is
// walked like arguments, and its update log is measured separately, as the length of the log it carries into the
// solver. Values inside the log are not walked.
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
                        for (child in children(expr)) {
                            if (state[child] == null) stack.addLast(child)
                        }
                    }
                }
            }
            depth = maxOf(depth, depths.getValue(root))
        }
        if (queryReads) {
            for (reading in readings) {
                if (seenReadings.add(reading)) uniqueReadingLog.add(logLength(reading))
            }
        }
        return Shape(depth, state.size, readings)
    }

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
