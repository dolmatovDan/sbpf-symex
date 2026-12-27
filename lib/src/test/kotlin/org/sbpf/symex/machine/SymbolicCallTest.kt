package org.sbpf.symex.machine

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.stats.StatsMode
import org.sbpf.symex.result.PathStatus
import org.usvm.solver.USatResult
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SymbolicCallTest {
    private val input = InputSpec(PROGRAM_ID, BytesMode.Symbolic(1))
    private val base = 0x100000120uL
    private val noSolverForks = SbpfMachine.defaultOptions.copy(useSolverForForks = false)

    // r3 = address of slot 5 + (ix[0] & mask). Slot 5 is a known candidate, 6 and 7 are not.
    private fun dispatch(mask: ULong = 255uL, version: Int = 0) = module(
        function(
            "entrypoint",
            block(
                0,
                load(0, 3, Width.W8, reg(2)),
                assign(1, 3, bin(BinOp.And, reg(3), imm(mask))),
                assign(2, 3, bin(BinOp.Add, reg(3), imm(base + 40uL))),
                exit = Exit.Callx(3, 3, 4),
            ),
            block(4, exit = Exit.Return(4)),
        ),
        function(
            "candidate",
            block(5, assign(5, 4, imm(1uL)), assign(6, 5, imm(2uL)), exit = Exit.Return(7)),
        ),
        sbpfVersion = version,
        textVaddr = base,
        addressTaken = listOf(0, 5),
    )

    // The address is in slots 4..35. Only the appended blocks lie in that range.
    private fun dispatchTo(targets: IntRange) = module(
        function(
            "entrypoint",
            block(
                0,
                load(0, 3, Width.W8, reg(2)),
                assign(1, 3, bin(BinOp.Add, reg(3), imm(base + 32uL))),
                exit = Exit.Callx(2, 3, 3),
            ),
            block(3, exit = Exit.Return(3)),
            *targets.map { block(it, exit = Exit.Return(it)) }.toTypedArray(),
        ),
        textVaddr = base,
    )

    // All 32 slots are possible. A step budget through the first callx step must stop before enumerating them.
    @Test
    fun wideTargetRespectsStepLimit() {
        val targets = 4..35
        val ir = dispatchTo(targets)
        val options = SbpfMachine.defaultOptions.copy(stepLimit = 3uL)
        SbpfMachine(ir, options, input = input, statsMode = StatsMode.Time).use { machine ->
            val failure = assertFailsWith<IllegalStateException> { machine.results() }
            assertContains(failure.message.orEmpty(), "step limit")
            val forks = checkNotNull(machine.stats()).machine.forks
            assertEquals(2, forks.forkedStates)
        }
        val paths = SbpfMachine(ir, recordTrace = true, input = input).use { it.results() }
        assertEquals(targets.toList(), paths.map { it.pcs()[3].toInt() }.sorted())
        for (path in paths) {
            val pc = (path.registers[3] - base) / 8uL
            assertEquals(listOf(0uL, 1uL, 2uL, pc, 3uL), path.pcs())
            assertEquals(PathStatus.Success, path.status)
        }
    }

    @Test
    fun allTargetsOutsideText() {
        val ir = dispatchTo(IntRange.EMPTY)
        val path = SbpfMachine(ir, recordTrace = true, input = input).use { it.results().single() }
        assertEquals("ProgramFailedToComplete", path.error)
        assertEquals("CallOutsideTextSegment", path.detail)
        assertEquals(entryRegisters()[10] + 4096uL, path.registers[10])
        assertEquals(listOf(0uL, 1uL, 2uL), path.pcs())
    }

    @Test
    fun reachableSlotsAndOutsideText() {
        for (version in listOf(0, 3)) {
            val paths = SbpfMachine(dispatch(version = version), recordTrace = true, input = input).use { it.results() }
            val success = paths.filter { it.status == PathStatus.Success }
            assertEquals(listOf(5uL, 6uL, 7uL), success.map { it.pcs()[4] }.sorted())
            for (path in success) {
                val slot = path.pcs()[4]
                assertEquals(slot, (path.registers[3] - base) / 8uL)
                assertEquals(if (slot == 5uL) 1uL else 0uL, path.registers[4])
                assertEquals(if (slot <= 6uL) 2uL else 0uL, path.registers[5])
                assertEquals(4uL, path.pcs().last())
            }
            val outside = paths.single { it.status == PathStatus.Failure }
            assertEquals("CallOutsideTextSegment", outside.detail)
            assertTrue(outside.registers[3] >= base + 64uL)
            assertEquals(listOf(0uL, 1uL, 2uL, 3uL), outside.pcs())
        }
    }

    @Test
    fun offsetsRemainFreeOnTheSamePath() {
        SbpfMachine(dispatch(), recordTrace = true, input = input).use { machine ->
            val state = machine.analyze().single { it.trace.getOrNull(4)?.pc == 6 }
            val ctx = state.ctx
            for (offset in listOf(0L, 7L)) {
                val copy = state.clone()
                val address = copy.memory.stack.readRegister(3, ctx.bv64Sort)
                copy.pathConstraints += ctx.mkEq(address, ctx.mkBv(base.toLong() + 48 + offset))
                assertIs<USatResult<*>>(ctx.solver<SbpfType>().check(copy.pathConstraints))
            }
        }
    }

    @Test
    fun noSolverForksRequiresConcreteSlot() {
        SbpfMachine(dispatch(8uL), noSolverForks, input = input).use {
            val unsupported = assertIs<SbpfResult.Unsupported>(it.analyze().single().result)
            assertContains(unsupported.reason, "useSolverForForks=true")
        }
        SbpfMachine(dispatch(0uL), noSolverForks, input = input).use {
            assertEquals(1uL, it.results().single().registers[4])
        }
    }

    @Test
    fun depthPrecedesSymbolicResolution() {
        val ir = module(
            function(
                "entrypoint",
                block(0, exit = Exit.Branch(0, Expr.Cmp(CmpOp.Ult, reg(10), imm(0x200040000uL)), 1, 3)),
                block(1, exit = Exit.Call(1, 0, 2)),
                block(2, exit = Exit.Return(2)),
                block(
                    3,
                    load(3, 3, Width.W8, reg(2)),
                    assign(4, 3, bin(BinOp.Add, reg(3), imm(base))),
                    exit = Exit.Callx(5, 3, null),
                ),
            ),
            textVaddr = base,
        )
        for (options in listOf(SbpfMachine.defaultOptions, noSolverForks)) {
            val path = SbpfMachine(ir, options, recordTrace = true, input = input).use { it.results().single() }
            assertEquals(5uL, path.pcs().last())
            assertEquals("CallDepthExceeded", path.detail)
        }
    }

    @Test
    fun forkInsideNestedCallee() {
        fun leaf(pc: Int, value: ULong) = block(
            pc,
            assign(pc, 0, imm(value)),
            assign(pc + 1, 5, imm(value)),
            assign(pc + 2, 6, imm(99uL)),
            assign(pc + 3, 9, imm(99uL)),
            store(pc + 4, Width.W64, reg(1), reg(5)),
            exit = Exit.Return(pc + 5),
        )
        val ir = module(
            function(
                "entrypoint",
                block(0, assign(0, 1, at(10, -8)), assign(1, 6, imm(11uL)), exit = Exit.Call(2, 6, 3)),
                block(3, load(3, 4, Width.W64, at(10, -8)), assign(4, 0, imm(0uL)), exit = Exit.Return(5)),
            ),
            function(
                "outer",
                block(
                    6,
                    assign(6, 6, imm(22uL)),
                    assign(7, 9, imm(base + 80uL)),
                    exit = Exit.Callx(8, 9, 9),
                ),
                block(9, exit = Exit.Return(9)),
            ),
            function(
                "inner",
                block(
                    10,
                    load(10, 3, Width.W8, reg(2)),
                    exit = Exit.Branch(11, Expr.Cmp(CmpOp.Eq, reg(3), imm(0uL)), 12, 18),
                ),
                leaf(12, 1uL),
                leaf(18, 2uL),
            ),
            textVaddr = base,
        )
        val paths = SbpfMachine(ir, recordTrace = true, input = input).use { it.results() }
        assertEquals(listOf(1uL, 2uL), paths.map { it.registers[5] }.sorted())
        for (path in paths) {
            val value = if (path.registers[3] == 0uL) 1uL else 2uL
            val outer = path.trace.single { it.last() == 9uL }
            assertEquals(value, outer[0])
            assertEquals(22uL, outer[6])
            assertEquals(base + 80uL, outer[9])
            assertEquals(entryRegisters()[10] + 4096uL, outer[10])
            assertEquals(listOf(9uL, 3uL, 4uL, 5uL), path.pcs().takeLast(4))
            assertEquals(value, path.registers[4])
            assertEquals(value, path.registers[5])
            assertEquals(11uL, path.registers[6])
            assertEquals(0uL, path.registers[9])
            assertEquals(entryRegisters()[10], path.registers[10])
        }
    }
}
