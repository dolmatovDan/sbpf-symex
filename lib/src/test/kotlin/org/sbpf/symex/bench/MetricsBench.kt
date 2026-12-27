package org.sbpf.symex.bench

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.assign
import org.sbpf.symex.machine.bin
import org.sbpf.symex.machine.branchOnZero
import org.sbpf.symex.machine.branchingProgram
import org.sbpf.symex.machine.countTo
import org.sbpf.symex.machine.imm
import org.sbpf.symex.machine.load
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.reg
import org.sbpf.symex.machine.stats.StatsMode
import org.sbpf.symex.machine.storesThenSymbolicLoad
import org.sbpf.symex.result.RunStats
import org.usvm.UMachineOptions
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// Synthetic workloads for the run metrics (symex_gradle bench): each grows one metric with its parameter. Timings come
// from StatsMode.Time runs (after warm-up, median of REPEATS), the shape of the formulas from one StatsMode.Full run,
// whose walk would distort the times. Reports go to build/metrics/<workload>-<n>.json.
@Tag("bench")
class MetricsBench {
    private val output: Path =
        Path(requireNotNull(System.getProperty("sbpf.metrics")) { "run with symex_gradle bench" })
    private val json = Json { prettyPrint = true }
    private val ix = InputSpec(ByteArray(32), BytesMode.Symbolic(8))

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

    // storesThenSymbolicLoad: the log of the read in the branch query grows by N (FormulaStatsTest checks exactly N).
    @Test
    fun updateLog() {
        clean("update-log")
        val logs = listOf(8, 64, 256).map { n ->
            measure("update-log", n, storesThenSymbolicLoad(n)).full.formulas!!.readingLog.max
        }
        assertTrue(logs.zipWithNext().all { (a, b) -> a < b }, "the log grows with N: $logs")
    }

    // r5 = ix as u64; r5 = r5 * 31 + (r5 >> 7), N times: the value branched on deepens with N.
    @Test
    fun arithmeticChain() {
        clean("arithmetic-chain")
        // The SMT time grows much faster than the depth: at N = 64 the branch query already runs into the 1 s solver
        // timeout, answers unknown, and usvm drops that side of the fork. N stays below it, and the runs check that.
        val depths = listOf(8, 16, 32).map { n ->
            val steps = List(n) {
                assign(1 + it, 5, bin(BinOp.Add, bin(BinOp.Mul, reg(5), imm(31uL)), bin(BinOp.Lshr, reg(5), imm(7uL))))
            }
            val ir = branchingProgram(load(0, 5, Width.W64, reg(2)), *steps.toTypedArray(), exit = branchOnZero(5))
            val report = measure("arithmetic-chain", n, ir)
            assertEquals(mapOf("Exited" to 2), report.time.machine.paths, "both sides of the branch at N = $n")
            assertTrue("unknown" !in report.time.smt.results, "no solver timeout at N = $n")
            report.full.formulas!!.queryDepth.max
        }
        assertTrue(depths.zipWithNext().all { (a, b) -> a < b }, "the depth grows with N: $depths")
    }

    // r1 = ix[0]; r3 = 0; while (r3 < r1) r3++, with loop limit L: L + 1 paths, the queries grow with L.
    @Test
    fun symbolicLoop() {
        clean("symbolic-loop")
        for (limit in listOf(3, 10, 30)) {
            val ir = countTo(load(0, 1, Width.W8, reg(2)))
            val options = SbpfMachine.defaultOptions.copy(loopIterationLimit = limit)
            val report = measure("symbolic-loop", limit, ir, options)
            assertEquals(mapOf("Exited" to limit + 1), report.time.machine.paths)
        }
    }

    // Reports of earlier runs with other N would mix with this run's.
    private fun clean(workload: String) {
        output.createDirectories()
        output.listDirectoryEntries("$workload-*.json").forEach { it.deleteExisting() }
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
        output.resolve("$workload-$n.json").writeText(json.encodeToString(report))
        println(summary(report))
        return report
    }

    private fun summary(report: Report): String {
        val time = report.time
        val formulas = report.full.formulas!!
        val format = "%-17s n=%-4d median %7.2f ms  paths %-3d queries %-4d smt %-4d (%6.2f ms, unknown %d)  " +
            "mem sym %-4d  log max %-4d  depth max %d"
        return format.format(
            Locale.ROOT,
            report.workload,
            report.n,
            report.medianRunNanos / 1e6,
            time.machine.paths.values.sum(),
            time.queries.count,
            time.smt.count,
            time.smt.nanos / 1e6,
            time.smt.results["unknown"] ?: 0,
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
