package org.sbpf.symex.machine.stats

import org.sbpf.symex.result.ForkStats
import org.sbpf.symex.result.FormulaStats
import org.sbpf.symex.result.MachineStats
import org.sbpf.symex.result.MemoryStats
import org.sbpf.symex.result.QueryStats
import org.sbpf.symex.result.RunStats
import org.sbpf.symex.result.SmtStats
import org.usvm.UExpr
import org.usvm.constraints.UPathConstraints
import org.usvm.solver.USatResult
import org.usvm.solver.USolverQueryEvent
import org.usvm.solver.USolverResult
import org.usvm.solver.UUnsatResult

// Collector of one machine run. With StatsMode.Off every hook returns at once, so the interpreter calls them
// unconditionally; the machine only skips the solver wrapper and the observer.
class SbpfStats(val mode: StatsMode) {
    val enabled: Boolean get() = mode != StatsMode.Off

    // Machine.
    private var runNanos = 0L
    private var steps = 0uL
    private val paths = sortedMapOf<String, Int>()
    private var forks = 0
    private var forkedStates = 0
    private var stepsWithSmtCheck = 0

    // usvm solver queries (USolverBase.check): translation, SMT checks, model decoding, type solving.
    private var queries = 0
    private var trivialQueries = 0
    private val queryResults = sortedMapOf<String, Int>()
    private var queryNanos = 0L

    // SMT checks inside the queries (KSolver.check): one query may run several, a trivial one none.
    private var smtChecks = 0
    private val smtResults = sortedMapOf<String, Int>()
    private var smtNanos = 0L

    // Memory accesses (SbpfInterpreter.memoryAccess) and the query and walk times nested in them.
    private var constLoads = 0
    private var symbolicLoads = 0
    private var constStores = 0
    private var symbolicStores = 0
    private var memoryNanos = 0L
    private var memorySolverNanos = 0L
    private var memoryWalkNanos = 0L

    // Formulas (StatsMode.Full only).
    private val walker = if (mode == StatsMode.Full) FormulaWalker() else null
    private var walkNanos = 0L
    private val queryAssertions = HistogramBuilder()
    private val queryDepth = HistogramBuilder()
    private val querySize = HistogramBuilder()
    private val queryReadings = HistogramBuilder()
    private val readingLog = HistogramBuilder()
    private val registerDepth = HistogramBuilder()
    private val storedValueDepth = HistogramBuilder()

    // Counter values when the current step was peeked, to attribute queries and checks to its fork.
    private var queriesAtPeek = 0
    private var smtChecksAtPeek = 0

    // Runs block and passes its wall-clock time to onDone, also when block throws. Nested times are taken as the
    // difference of the *SoFar counters around it.
    @PublishedApi
    internal inline fun <T> timed(block: () -> T, onDone: (nanos: Long) -> Unit): T {
        if (!enabled) return block()
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            onDone(System.nanoTime() - start)
        }
    }

    // The whole run: the initial state (its constraints already go to the solver) and the machine loop.
    inline fun <T> measureRun(block: () -> T): T = timed(block) { addRunTime(it) }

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
        var result: R? = null
        return timed({ block().also { result = it } }) { addQuery(trivial, result, it) }
    }

    // The query and walk times so far, to subtract what is nested in a measured block.
    @PublishedApi
    internal val queryNanosSoFar: Long get() = queryNanos

    @PublishedApi
    internal val walkNanosSoFar: Long get() = walkNanos

    // The constraints of a query, walked before it is measured, so the query time does not include the walk.
    // A trivial query (already false) is not walked: it never reaches the SMT solver.
    fun onQuery(query: UPathConstraints<*>) {
        val walker = walker ?: return
        if (query.isFalse) return
        walked {
            val assertions = query.constraintSequence().toList()
            val shape = walker.walk(assertions)
            queryAssertions.add(assertions.size)
            queryDepth.add(shape.depth)
            querySize.add(shape.size)
            queryReadings.add(shape.readings.size)
            shape.readings.forEach { readingLog.add(FormulaWalker.logLength(it)) }
        }
    }

    fun onStoredValue(value: UExpr<*>) {
        val walker = walker ?: return
        walked { storedValueDepth.add(walker.depth(value)) }
    }

    // The registers are built only when the walk is on.
    fun onFinalRegisters(registers: () -> List<UExpr<*>>) {
        val walker = walker ?: return
        walked { registers().forEach { registerDepth.add(walker.depth(it)) } }
    }

    private inline fun walked(block: () -> Unit) = timed(block) { walkNanos += it }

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
        val queryNanosBefore = queryNanosSoFar
        val walkNanosBefore = walkNanosSoFar
        return timed(block) {
            addMemoryAccess(store, symbolic, it, queryNanosSoFar - queryNanosBefore, walkNanosSoFar - walkNanosBefore)
        }
    }

    @PublishedApi
    internal fun addMemoryAccess(store: Boolean, symbolic: Boolean, nanos: Long, solverNanos: Long, walkNanos: Long) {
        when {
            store && symbolic -> symbolicStores++
            store -> constStores++
            symbolic -> symbolicLoads++
            else -> constLoads++
        }
        memoryNanos += nanos
        memorySolverNanos += solverNanos
        memoryWalkNanos += walkNanos
    }

    fun onSmtCheck(event: USolverQueryEvent) {
        if (!enabled) return
        smtChecks++
        smtResults.merge(event.status?.name?.lowercase() ?: "failed", 1, Int::plus)
        smtNanos += event.elapsedNanos
    }

    fun onStepStarted() {
        if (!enabled) return
        queriesAtPeek = queries
        smtChecksAtPeek = smtChecks
    }

    // Each scope.fork makes exactly one query (WithSolverStateForker, as long as useSolverForForks is on and a state
    // has a single model, as here), so the queries of a step are its forks.
    fun onStepFinished(forkedStates: Int) {
        if (!enabled) return
        forks += queries - queriesAtPeek
        this.forkedStates += forkedStates
        if (smtChecks > smtChecksAtPeek) stepsWithSmtCheck++
    }

    fun onPathFinished(outcome: String) {
        if (!enabled) return
        paths.merge(outcome, 1, Int::plus)
    }

    fun snapshot(): RunStats? {
        if (!enabled) return null
        return RunStats(
            mode = mode.name,
            machine = MachineStats(runNanos, steps, paths.toMap(), ForkStats(forks, forkedStates, stepsWithSmtCheck)),
            queries = QueryStats(queries, trivialQueries, queryResults.toMap(), queryNanos),
            smt = SmtStats(smtChecks, smtResults.toMap(), smtNanos),
            memory = MemoryStats(
                constLoads,
                symbolicLoads,
                constStores,
                symbolicStores,
                memoryNanos,
                memorySolverNanos,
                memoryWalkNanos,
            ),
            formulas = walker?.let {
                FormulaStats(
                    walkNanos = walkNanos,
                    uniqueTerms = it.uniqueTerms,
                    queryAssertions = queryAssertions.build(),
                    queryDepth = queryDepth.build(),
                    querySize = querySize.build(),
                    queryReadings = queryReadings.build(),
                    readingLog = readingLog.build(),
                    uniqueReadingLog = it.uniqueReadingLog.build(),
                    registerDepth = registerDepth.build(),
                    storedValueDepth = storedValueDepth.build(),
                )
            },
        )
    }

    companion object {
        // Shared by every machine that measures nothing: all its hooks return at once, so it never changes.
        val OFF = SbpfStats(StatsMode.Off)
    }
}
