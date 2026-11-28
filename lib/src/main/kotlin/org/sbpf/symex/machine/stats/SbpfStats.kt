package org.sbpf.symex.machine.stats

import org.sbpf.symex.result.ForkStats
import org.sbpf.symex.result.MachineStats
import org.sbpf.symex.result.MemoryStats
import org.sbpf.symex.result.QueryStats
import org.sbpf.symex.result.RunStats
import org.sbpf.symex.result.SmtStats
import org.usvm.solver.USatResult
import org.usvm.solver.USolverQueryEvent
import org.usvm.solver.USolverResult
import org.usvm.solver.UUnsatResult

// Collector of one machine run. The machine calls its hooks unconditionally: with StatsMode.Off every hook returns
// at once, so the machine code has no checks of its own.
class SbpfStats(val mode: StatsMode) {
    val enabled: Boolean get() = mode != StatsMode.Off

    // Machine.
    private var runNanos = 0L
    private var steps = 0uL
    private val paths = sortedMapOf<String, Int>()
    private var forks = 0
    private var forkedStates = 0
    private var forksWithSmt = 0

    // usvm solver queries (USolverBase.check): translation, SMT checks, model decoding, type solving.
    private var queries = 0
    private var trivialQueries = 0
    private val queryResults = sortedMapOf<String, Int>()
    private var queryNanos = 0L

    // SMT checks inside the queries (KSolver.check): one query may run several, a trivial one none.
    private var smtChecks = 0
    private val smtResults = sortedMapOf<String, Int>()
    private var smtNanos = 0L

    // Memory accesses (SbpfInterpreter.memoryAccess), the time of the queries nested in them.
    private var constLoads = 0
    private var symbolicLoads = 0
    private var constStores = 0
    private var symbolicStores = 0
    private var memoryNanos = 0L
    private var memorySolverNanos = 0L

    // Counter values when the current step was peeked, to attribute queries and checks to its fork.
    private var queriesAtPeek = 0
    private var smtChecksAtPeek = 0

    // The whole run: the initial state (its constraints already go to the solver) and the machine loop.
    inline fun <T> measureRun(block: () -> T): T {
        if (!enabled) return block()
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            addRunTime(System.nanoTime() - start)
        }
    }

    @PublishedApi
    internal fun addRunTime(nanos: Long) {
        runNanos += nanos
    }

    fun addSteps(steps: ULong) {
        if (enabled) this.steps += steps
    }

    // A query is trivial when its constraints are already false: usvm answers unsat without the SMT solver. Every
    // fork on a constant condition ends up here (StateForker always checks the side its single model does not cover).
    inline fun <R : USolverResult<*>> query(trivial: Boolean, block: () -> R): R {
        if (!enabled) return block()
        val start = System.nanoTime()
        var result: R? = null
        try {
            result = block()
            return result
        } finally {
            addQuery(trivial, result, System.nanoTime() - start)
        }
    }

    // The query time so far, to subtract the queries nested in a measured block.
    @PublishedApi
    internal val queryNanosSoFar: Long get() = queryNanos

    @PublishedApi
    internal fun addQuery(trivial: Boolean, result: USolverResult<*>?, nanos: Long) {
        queries++
        if (trivial) trivialQueries++
        val name = when (result) {
            is USatResult -> "sat"
            is UUnsatResult -> "unsat"
            null -> "failed"
            else -> "unknown"
        }
        queryResults.merge(name, 1, Int::plus)
        queryNanos += nanos
    }

    // A load or store. A symbolic address forks on its bounds, so the access time includes a query; it is also
    // recorded separately. Every attempt counts, including one whose path ends with an AccessViolation.
    inline fun <T> memoryAccess(store: Boolean, symbolic: Boolean, block: () -> T): T {
        if (!enabled) return block()
        val start = System.nanoTime()
        val queryNanosBefore = queryNanosSoFar
        try {
            return block()
        } finally {
            addMemoryAccess(store, symbolic, System.nanoTime() - start, queryNanosSoFar - queryNanosBefore)
        }
    }

    @PublishedApi
    internal fun addMemoryAccess(store: Boolean, symbolic: Boolean, nanos: Long, solverNanos: Long) {
        when {
            store && symbolic -> symbolicStores++
            store -> constStores++
            symbolic -> symbolicLoads++
            else -> constLoads++
        }
        memoryNanos += nanos
        memorySolverNanos += solverNanos
    }

    fun onSmtCheck(event: USolverQueryEvent) {
        if (!enabled) return
        smtChecks++
        smtResults.merge(event.status?.name ?: "failed", 1, Int::plus)
        smtNanos += event.elapsedNanos
    }

    fun onStepStarted() {
        if (!enabled) return
        queriesAtPeek = queries
        smtChecksAtPeek = smtChecks
    }

    // Each scope.fork makes exactly one query (StateForker), so the queries of a step are its forks.
    fun onStepFinished(forkedStates: Int) {
        if (!enabled) return
        forks += queries - queriesAtPeek
        this.forkedStates += forkedStates
        if (smtChecks > smtChecksAtPeek) forksWithSmt++
    }

    fun onPathFinished(outcome: String) {
        if (!enabled) return
        paths.merge(outcome, 1, Int::plus)
    }

    fun snapshot(): RunStats? {
        if (!enabled) return null
        return RunStats(
            mode = mode.name,
            machine = MachineStats(runNanos, steps, paths.toMap(), ForkStats(forks, forkedStates, forksWithSmt)),
            queries = QueryStats(queries, trivialQueries, queryResults.toMap(), queryNanos),
            smt = SmtStats(smtChecks, smtResults.toMap(), smtNanos),
            memory = MemoryStats(
                constLoads, symbolicLoads, constStores, symbolicStores, memoryNanos, memorySolverNanos,
            ),
        )
    }

    companion object {
        // Shared by every machine that measures nothing: all its hooks return at once, so it never changes.
        val OFF = SbpfStats(StatsMode.Off)
    }
}
