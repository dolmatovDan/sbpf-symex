package org.sbpf.symex.machine

import io.ksmt.expr.KBitVec64Value
import io.ksmt.expr.KBitVec8Value
import io.ksmt.sort.KBv64Sort
import io.ksmt.sort.KBv8Sort
import org.sbpf.symex.ir.IrFunction
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Step
import org.sbpf.symex.machine.memory.DEFAULT_HEAP_SIZE
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.stats.SbpfStats
import org.sbpf.symex.machine.stats.StatsMode
import org.sbpf.symex.machine.stats.StatsObserver
import org.sbpf.symex.result.PathResult
import org.sbpf.symex.result.RunStats
import org.sbpf.symex.result.toPathResult
import org.usvm.StateCollectionStrategy
import org.usvm.UBvSort
import org.usvm.UExpr
import org.usvm.UMachine
import org.usvm.UMachineOptions
import org.usvm.ps.DfsPathSelector
import org.usvm.ps.LoopLimiterPs
import org.usvm.statistics.CompositeUMachineObserver
import org.usvm.statistics.StepsStatistics
import org.usvm.statistics.collectors.AllStatesCollector
import org.usvm.stopstrategies.StepLimitStopStrategy
import org.usvm.stopstrategies.StopStrategy

// Assembled like SampleMachine and TvmMachine: graph -> components -> context -> solver -> interpreter.
class SbpfMachine(
    private val module: IrModule,
    override val options: UMachineOptions = defaultOptions,
    // Record the per-instruction register trace (SbpfState.trace).
    private val recordTrace: Boolean = false,
    // Input region: program id, instruction data and accounts, each value concrete or symbolic (InputSpec).
    private val input: InputSpec = InputSpec.EMPTY,
    // Heap size of the run: the VM takes it from the transaction (32 KiB by default, up to 256 KiB).
    private val heapSize: ULong = DEFAULT_HEAP_SIZE,
    // What to measure; the report is read with stats().
    statsMode: StatsMode = StatsMode.Off,
) : UMachine<SbpfState>() {
    private val stats = if (statsMode == StatsMode.Off) SbpfStats.OFF else SbpfStats(statsMode)
    private val graph = SbpfApplicationGraph(module)
    private val ctx = SbpfContext(SbpfComponents(options, stats))
    private val solver = ctx.solver<SbpfType>()
    private val interpreter = SbpfInterpreter(ctx, graph, stats = stats)

    // Raw finished states, like TvmMachine.analyze.
    fun analyze(): List<SbpfState> {
        // Paths whose loops ran more symbolic iterations than the limit are dropped silently, as usvm does: a loop
        // bounded by the input would otherwise never end. Iterations with a concrete exit condition are not counted.
        val pathSelector = LoopLimiterPs<Step, IrFunction, Loop, SbpfState>(
            DfsPathSelector(),
            SbpfLoopTracker(module, graph),
            options.loopIterationLimit,
        )
        val statesCollector = AllStatesCollector<SbpfState>()
        // The limit reads the observer's counter: the same object must be among the observers.
        val stepsStatistics = StepsStatistics<IrFunction, SbpfState>()
        val stopStrategy = options.stepLimit?.let { StepLimitStopStrategy(it, stepsStatistics) }
            ?: StopStrategy { false }

        // The initial state is inside the measured run: its constraints are the first solver query. The steps are
        // recorded even when a step throws, so the report of a failed run is still there.
        stats.measureRun {
            try {
                pathSelector.add(listOf(interpreter.getInitialState(module, input, heapSize)))
                run(
                    interpreter = interpreter,
                    pathSelector = pathSelector,
                    observer = CompositeUMachineObserver(
                        listOfNotNull(
                            statesCollector,
                            stepsStatistics,
                            TraceObserver().takeIf { recordTrace },
                            StatsObserver(stats).takeIf { stats.enabled },
                        ),
                    ),
                    // The outcome is in the state, not "the current step is return": otherwise the path would end
                    // before return executes.
                    isStateTerminated = { it.result != null },
                    stopStrategy = stopStrategy,
                )
            } finally {
                stats.addSteps(stepsStatistics.totalSteps)
            }
        }
        // Stopping on the step limit loses unfinished paths: this is an error, not a partial result.
        check(pathSelector.isEmpty()) { "step limit ${options.stepLimit} reached, paths are incomplete" }
        return statesCollector.collectedStates
    }

    // Path outcomes in runner terms.
    fun results(): List<PathResult> = analyze().map { it.toPathResult() }

    // Metrics of the runs so far, or null with StatsMode.Off. Also available after analyze threw.
    fun stats(): RunStats? = stats.snapshot()

    override fun close() {
        solver.close()
        ctx.close()
    }

    companion object {
        // An exception in a step is a machine error, not a lost path.
        // loopIterationLimit = L keeps the paths with 0..L symbolic iterations of a loop: usvm drops a state once
        // its count exceeds L (LoopLimiterPs), so L is passed as is, unlike TSA, which passes L - 1.
        val defaultOptions = UMachineOptions(
            stateCollectionStrategy = StateCollectionStrategy.ALL,
            stepLimit = 100_000uL,
            throwExceptionOnStepFailure = true,
            loopIterationLimit = 10,
        )
    }
}

// r0–r10 of the current frame as formulas.
fun SbpfState.registerExprs(): List<UExpr<KBv64Sort>> =
    List(REGISTER_COUNT) { memory.stack.readRegister(it, ctx.bv64Sort) }

// r0–r10 at the end of the path, evaluated in the path's model.
fun SbpfState.registers(): List<ULong> = registerExprs().map { valueOf(it) }

// Trace in runner format: r0–r10 and pc per entry.
fun SbpfState.traceValues(): List<List<ULong>> =
    trace.map { entry -> entry.registers.map { valueOf(it) } + entry.pc.toULong() }

// A byte in the path's model.
fun SbpfState.byteValue(expr: UExpr<KBv8Sort>): Byte {
    val model = requireNotNull(models.firstOrNull()) { "path has no model" }
    return (model.eval(expr) as KBitVec8Value).byteValue
}

// A 64-bit value in the path's model.
fun <S : UBvSort> SbpfState.valueOf(expr: UExpr<S>): ULong {
    require(expr.sort.sizeBits == 64u) { "value of ${expr.sort.sizeBits} bits" }
    val model = requireNotNull(models.firstOrNull()) { "path has no model" }
    return (model.eval(expr) as KBitVec64Value).longValue.toULong()
}
