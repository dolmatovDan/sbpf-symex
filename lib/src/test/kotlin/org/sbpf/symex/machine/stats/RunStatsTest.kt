package org.sbpf.symex.machine.stats

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.assign
import org.sbpf.symex.machine.bin
import org.sbpf.symex.machine.block
import org.sbpf.symex.machine.check
import org.sbpf.symex.machine.function
import org.sbpf.symex.machine.imm
import org.sbpf.symex.machine.load
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.IxMode
import org.sbpf.symex.machine.module
import org.sbpf.symex.machine.reg
import org.sbpf.symex.result.RunStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The machine and solver sections of the report count what the run does.
class RunStatsTest {
    private val loopLimit = 3

    // r1 = ix[0]; r3 = 0; while (r3 < r1) r3++: a loop with a symbolic bound, cut at loopLimit iterations.
    private val symbolicLoop = module(
        function(
            "entrypoint",
            block(0, load(0, 1, Width.W8, reg(2)), assign(1, 3, imm(0uL)), exit = Exit.Next(2)),
            block(2, exit = Exit.Branch(2, Expr.Cmp(CmpOp.Ult, reg(3), reg(1)), 3, 4)),
            block(3, assign(3, 3, bin(BinOp.Add, reg(3), imm(1uL))), exit = Exit.Next(2, pc = 4)),
            block(4, exit = Exit.Return(5)),
        ),
    )

    // r1 = 5; check r1 != 0; if (r1 < 10) r2 = 1 else r2 = 2: every condition is a constant.
    private val concreteProgram = module(
        function(
            "entrypoint",
            block(
                0,
                assign(0, 1, imm(5uL)),
                check(1, Expr.Cmp(CmpOp.Ne, reg(1), imm(0uL))),
                exit = Exit.Branch(1, Expr.Cmp(CmpOp.Ult, reg(1), imm(10uL)), 2, 3),
            ),
            block(2, assign(2, 2, imm(1uL)), exit = Exit.Next(4, pc = 3)),
            block(3, assign(3, 2, imm(2uL)), exit = Exit.Next(4)),
            block(4, exit = Exit.Return(4)),
        ),
    )

    private fun measure(
        ir: IrModule,
        mode: StatsMode = StatsMode.Time,
        input: InputSpec = InputSpec.EMPTY,
    ): RunStats {
        val options = SbpfMachine.defaultOptions.copy(loopIterationLimit = loopLimit)
        return SbpfMachine(ir, options, input = input, statsMode = mode).use { machine ->
            machine.analyze()
            assertNotNull(machine.stats())
        }
    }

    // A symbolic loop: loopLimit + 1 paths. The branch on r3 = 0..loopLimit forks with both sides feasible, so each
    // of those steps splits a state off with one SMT check; the initial state adds one more check and query.
    @Test
    fun symbolicLoopForksWithSmt() {
        val stats = measure(symbolicLoop, input = InputSpec(ByteArray(32), IxMode.Symbolic(1)))
        val forks = loopLimit + 1
        assertEquals(mapOf("Exited" to forks), stats.machine.paths)
        assertEquals(forks, stats.machine.forks.total)
        assertEquals(forks, stats.machine.forks.forkedStates)
        assertEquals(forks, stats.machine.forks.stepsWithSmtCheck)
        assertEquals(forks + 1, stats.queries.count)
        assertEquals(0, stats.queries.trivial)
        assertEquals(forks + 1, stats.smt.count)
        // The run includes the initial state, whose constraints are the first query.
        assertTrue(stats.queries.nanos in 1..stats.machine.runNanos, "query time within the run")
        assertTrue(stats.smt.nanos <= stats.queries.nanos, "SMT time within the query time")
    }

    // On constant conditions every fork asks usvm, and usvm answers from the constraints alone: the only SMT check
    // is the one of the initial state.
    @Test
    fun concreteForksAreTrivialQueries() {
        val stats = measure(concreteProgram)
        assertEquals(mapOf("Exited" to 1), stats.machine.paths)
        // check and branch: two forks, one query each, none split the state.
        assertEquals(2, stats.machine.forks.total)
        assertEquals(0, stats.machine.forks.forkedStates)
        assertEquals(0, stats.machine.forks.stepsWithSmtCheck)
        assertEquals(3, stats.queries.count)
        assertEquals(2, stats.queries.trivial)
        assertEquals(1, stats.smt.count)
    }

    // Off is the default: no report, and measuring does not change the paths.
    @Test
    fun offMeasuresNothing() {
        val off = SbpfMachine(concreteProgram).use { machine ->
            machine.results().also { assertNull(machine.stats()) }
        }
        val measured = SbpfMachine(concreteProgram, statsMode = StatsMode.Time).use { it.results() }
        assertEquals(off.map { it.registers }, measured.map { it.registers })
        assertEquals(1uL, off.single().registers[2])
    }

    // A step that throws ends the run, but the report of what ran before it stays.
    @Test
    fun reportSurvivesFailedRun() {
        val ir = module(
            function(
                "entrypoint",
                block(0, assign(0, 1, imm(0uL)), exit = Exit.Call(1, target = 3, next = 2)),
                block(2, exit = Exit.Return(2)),
            ),
            function("callee", block(3, exit = Exit.Return(3))),
        )
        SbpfMachine(ir, statsMode = StatsMode.Time).use { machine ->
            assertFailsWith<NotImplementedError> { machine.analyze() }
            val stats = assertNotNull(machine.stats())
            assertEquals(1uL, stats.machine.steps, "the assign before the call")
            assertEquals(1, stats.queries.count, "the initial state")
            assertTrue(stats.machine.runNanos > 0)
        }
    }
}
