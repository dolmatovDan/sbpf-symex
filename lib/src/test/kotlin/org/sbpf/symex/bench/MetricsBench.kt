package org.sbpf.symex.bench

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Stmt
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.assign
import org.sbpf.symex.machine.bin
import org.sbpf.symex.machine.block
import org.sbpf.symex.machine.function
import org.sbpf.symex.machine.imm
import org.sbpf.symex.machine.load
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.IxMode
import org.sbpf.symex.machine.module
import org.sbpf.symex.machine.reg
import org.sbpf.symex.machine.stats.StatsMode
import org.sbpf.symex.machine.store
import org.sbpf.symex.result.RunStats
import org.usvm.UMachineOptions
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// Synthetic workloads for the run metrics (./gradlew bench): each grows one metric with its parameter. Timings come
// from StatsMode.Time runs (after warm-up, median of REPEATS), the shape of the formulas from one StatsMode.Full run,
// whose walk would distort the times. Reports go to build/metrics/<workload>-<n>.json.
@Tag("bench")
class MetricsBench {
    private val output: Path = Path(requireNotNull(System.getProperty("sbpf.metrics")) { "run with ./gradlew bench" })
    private val json = Json { prettyPrint = true }
    private val ix = InputSpec(ByteArray(32), IxMode.Symbolic(8))

    @Serializable
    class Report(
        val workload: String,
        val n: Int,
        // runNanos of each measured StatsMode.Time run and their median.
        val runNanos: List<Long>,
        val medianRunNanos: Long,
        // The last StatsMode.Time run and the StatsMode.Full one.
        val time: RunStats,
        val full: RunStats,
    )

    // r3 = ix[0]; N byte stores at distinct symbolic stack addresses; a symbolic load branched on: the log of the
    // read in the branch query grows by N.
    @Test
    fun updateLog() {
        val logs = listOf(8, 64, 256).map { n ->
            val at = { offset: Long -> bin(BinOp.Add, bin(BinOp.Add, reg(10), imm(offset.toULong())), reg(3)) }
            val stores = List(n) { store(1 + it, Width.W8, at(-0x400L + it), imm((it % 256).toULong(), Width.W8)) }
            val loadBack = load(1 + n, 5, Width.W8, at(-0x100L))
            val ir = program(load(0, 3, Width.W8, reg(2)), *stores.toTypedArray(), loadBack)
            measure("update-log", n, ir).full.formulas!!.readingLog.max
        }
        assertTrue(logs.zipWithNext().all { (a, b) -> a < b }, "the log grows with N: $logs")
    }

    // r5 = ix as u64; r5 = r5 * 31 + r5 >> 7, N times: the value branched on deepens with N.
    @Test
    fun arithmeticChain() {
        // The SMT time grows much faster than the depth: N = 256 takes ~10 s in the solver.
        val depths = listOf(8, 32, 64).map { n ->
            val steps = List(n) {
                assign(1 + it, 5, bin(BinOp.Add, bin(BinOp.Mul, reg(5), imm(31uL)), bin(BinOp.Lshr, reg(5), imm(7uL))))
            }
            val ir = program(load(0, 5, Width.W64, reg(2)), *steps.toTypedArray())
            measure("arithmetic-chain", n, ir).full.formulas!!.queryDepth.max
        }
        assertTrue(depths.zipWithNext().all { (a, b) -> a < b }, "the depth grows with N: $depths")
    }

    // r1 = ix[0]; r3 = 0; while (r3 < r1) r3++, with loop limit L: L + 1 paths, the queries grow with L.
    @Test
    fun symbolicLoop() {
        for (limit in listOf(3, 10, 30)) {
            val ir = module(
                function(
                    "entrypoint",
                    block(0, load(0, 1, Width.W8, reg(2)), assign(1, 3, imm(0uL)), exit = Exit.Next(2)),
                    block(2, exit = Exit.Branch(2, Expr.Cmp(CmpOp.Ult, reg(3), reg(1)), 3, 4)),
                    block(3, assign(3, 3, bin(BinOp.Add, reg(3), imm(1uL))), exit = Exit.Next(2, pc = 4)),
                    block(4, exit = Exit.Return(5)),
                ),
            )
            val options = SbpfMachine.defaultOptions.copy(loopIterationLimit = limit)
            val report = measure("symbolic-loop", limit, ir, options)
            assertEquals(mapOf("Exited" to limit + 1), report.time.machine.paths)
        }
    }

    // The statements in one block, then a branch on r5 into two returns: r5 reaches the solver.
    private fun program(vararg statements: Stmt): IrModule {
        val branch = Exit.Branch(statements.size, Expr.Cmp(CmpOp.Eq, reg(5), imm(0uL)), 1000, 1001)
        return module(
            function(
                "entrypoint",
                block(0, *statements, exit = branch),
                block(1000, exit = Exit.Return(1000)),
                block(1001, exit = Exit.Return(1001)),
            ),
        )
    }

    private fun run(ir: IrModule, mode: StatsMode, options: UMachineOptions): RunStats =
        SbpfMachine(ir, options, input = ix, statsMode = mode).use { machine ->
            machine.analyze()
            assertNotNull(machine.stats())
        }

    private fun measure(
        workload: String,
        n: Int,
        ir: IrModule,
        options: UMachineOptions = SbpfMachine.defaultOptions,
    ): Report {
        repeat(WARMUP) { run(ir, StatsMode.Time, options) }
        val timed = List(REPEATS) { run(ir, StatsMode.Time, options) }
        val runNanos = timed.map { it.machine.runNanos }
        val full = run(ir, StatsMode.Full, options)
        val report = Report(workload, n, runNanos, runNanos.sorted()[REPEATS / 2], timed.last(), full)
        output.createDirectories()
        output.resolve("$workload-$n.json").writeText(json.encodeToString(report))
        println(summary(report))
        return report
    }

    private fun summary(report: Report): String {
        val time = report.time
        val formulas = report.full.formulas!!
        val format = "%-17s n=%-4d median %7.2f ms  paths %-3d queries %-4d smt %-4d (%6.2f ms)  " +
            "mem sym %-4d  log max %-4d  depth max %d"
        return format.format(
                report.workload,
                report.n,
                report.medianRunNanos / 1e6,
                time.machine.paths.values.sum(),
                time.queries.count,
                time.smt.count,
                time.smt.nanos / 1e6,
                time.memory.symbolicLoads + time.memory.symbolicStores,
                formulas.readingLog.max,
                formulas.queryDepth.max,
            )
    }

    private companion object {
        const val WARMUP = 2
        const val REPEATS = 5
    }
}
