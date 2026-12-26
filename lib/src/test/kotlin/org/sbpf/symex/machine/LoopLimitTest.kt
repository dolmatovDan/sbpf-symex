package org.sbpf.symex.machine

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.result.PathStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// The loop limiter: paths with more symbolic iterations than the limit are dropped, concrete loops run to the end.
class LoopLimitTest {
    private fun options(limit: Int?) = SbpfMachine.defaultOptions.copy(loopIterationLimit = limit)

    private val symbolicByte = InputSpec(ByteArray(32), BytesMode.Symbolic(1))

    // A loop bounded by the first byte of the instruction data: with limit L exactly the paths with 0..L
    // iterations finish, one per bound value.
    @Test
    fun symbolicLoopIsCut() {
        val ir = countTo(load(0, 1, Width.W8, reg(2)))
        for (limit in listOf(0, 3)) {
            val paths = SbpfMachine(ir, options(limit), input = symbolicByte).use { it.results() }
            assertEquals(limit + 1, paths.size, "paths with limit $limit")
            assertTrue(paths.all { it.status == PathStatus.Success })
            // Each path exits with r3 == bound after r3 iterations.
            assertEquals((0..limit).map { it.toULong() }.toSet(), paths.map { it.registers[3] }.toSet())
            assertTrue(paths.all { it.registers[1] == it.registers[3] })
        }
    }

    // The loop at 4 has no incoming edge from any function entry. Only callx can reach it.
    @Test
    fun indirectLoop() {
        val ir = module(
            function(
                "entrypoint",
                block(
                    0,
                    load(0, 1, Width.W8, reg(2)),
                    assign(1, 4, imm(0x100000020uL)),
                    exit = Exit.Callx(2, 4, 3),
                ),
                block(3, exit = Exit.Return(3)),
                block(4, exit = Exit.Branch(4, Expr.Cmp(CmpOp.Ult, reg(3), reg(1)), 5, 7)),
                block(5, assign(5, 3, bin(BinOp.Add, reg(3), imm(1uL))), exit = Exit.Next(4, pc = 6)),
                block(7, exit = Exit.Return(7)),
            ),
        )
        for (limit in listOf(0, 3)) {
            val paths = SbpfMachine(ir, options(limit), input = symbolicByte).use { it.results() }
            assertEquals((0..limit).map { it.toULong() }, paths.map { it.registers[3] }.sorted())
        }
    }

    // The target (10) precedes the loop in control flow, but follows its body in text. Both arms of the
    // symbolic branch rejoin before the concrete loop test, so even a zero limit must retain all paths.
    @Test
    fun indirectLoopWithPrologueAfterBody() {
        val ir = module(
            function(
                "entrypoint",
                block(
                    0,
                    load(0, 1, Width.W8, reg(2)),
                    assign(1, 4, imm(0x100000050uL)),
                    exit = Exit.Callx(2, 4, 3),
                ),
                block(3, exit = Exit.Return(3)),
                block(4, exit = Exit.Next(7, pc = 4)),
                block(5, exit = Exit.Branch(5, Expr.Cmp(CmpOp.Eq, reg(1), reg(3)), 4, 6)),
                block(6, exit = Exit.Next(7, pc = 6)),
                block(
                    7,
                    assign(7, 3, bin(BinOp.Add, reg(3), imm(1uL))),
                    exit = Exit.Branch(8, Expr.Cmp(CmpOp.Ult, reg(3), imm(2uL)), 5, 9),
                ),
                block(9, exit = Exit.Return(9)),
                block(10, exit = Exit.Next(5, pc = 10)),
            ),
        )
        val paths = SbpfMachine(ir, options(0), input = symbolicByte).use { it.results() }
        assertEquals(listOf(2uL, 2uL, 2uL), paths.map { it.registers[3] })
        assertEquals(setOf(0uL, 1uL, 2uL), paths.map { it.registers[1].coerceAtMost(2uL) }.toSet())
    }

    // A loop with a constant bound forks nowhere, so its iterations are not counted: 100 of them pass a limit of 2.
    @Test
    fun concreteLoopRunsToTheEnd() {
        val path = SbpfMachine(countTo(assign(0, 1, imm(100uL))), options(2)).use { it.results() }.single()
        assertEquals(PathStatus.Success, path.status)
        assertEquals(100uL, path.registers[3])
    }

    // No limit: a loop with a byte bound has 256 outcomes.
    @Test
    fun noLimit() {
        val paths = SbpfMachine(countTo(load(0, 1, Width.W8, reg(2))), options(null), input = symbolicByte)
            .use { it.results() }
        assertEquals(256, paths.size)
    }
}
