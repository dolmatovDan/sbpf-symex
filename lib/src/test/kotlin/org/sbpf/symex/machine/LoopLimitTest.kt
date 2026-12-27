package org.sbpf.symex.machine

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.IrBlock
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

    // The branch at 1 belongs to the caller. It must still count after both returns.
    @Test
    fun callerForkSurvivesNestedReturns() {
        val ir = module(
            function(
                "entrypoint",
                block(0, load(0, 1, Width.W8, reg(2)), exit = Exit.Next(1)),
                block(1, exit = Exit.Branch(1, Expr.Cmp(CmpOp.Ult, reg(3), reg(1)), 2, 5)),
                block(2, assign(2, 3, bin(BinOp.Add, reg(3), imm(1uL))), exit = Exit.Call(3, 6, 4)),
                block(4, exit = Exit.Next(1, pc = 4)),
                block(5, exit = Exit.Return(5)),
            ),
            function("outer", block(6, exit = Exit.Call(6, 8, 7)), block(7, exit = Exit.Return(7))),
            function("inner", block(8, exit = Exit.Return(8))),
        )
        for (limit in listOf(0, 3)) {
            val paths = SbpfMachine(ir, options(limit), input = symbolicByte).use { it.results() }
            assertEquals((0..limit).map { it.toULong() }, paths.map { it.registers[3] }.sorted())
        }
    }

    // Both frames branch at pc 1, but only the inner one forks there. The outer loop runs once concretely.
    @Test
    fun recursiveForkDoesNotCountInCaller() {
        val ir = module(
            function("entrypoint", block(0, assign(0, 3, imm(1uL)), exit = Exit.Next(1))),
            function(
                "recursive",
                block(1, exit = Exit.Branch(1, Expr.Cmp(CmpOp.Eq, reg(3), imm(0uL)), 8, 2)),
                block(2, exit = Exit.Branch(2, Expr.Cmp(CmpOp.Ne, reg(7), imm(0uL)), 8, 3)),
                block(3, assign(3, 7, imm(1uL)), load(4, 3, Width.W8, reg(2)), exit = Exit.Call(5, 1, 6)),
                block(6, assign(6, 3, imm(0uL)), exit = Exit.Next(1, pc = 7)),
                // Dispatch can add several forks at the same path depth. Both nested calls must be matched
                // before discarding the recursive frame's branch at 1.
                block(
                    8,
                    load(8, 4, Width.W8, at(2, 1)),
                    assign(9, 4, bin(BinOp.And, reg(4), imm(24uL))),
                    assign(10, 4, bin(BinOp.Add, reg(4), imm(0x100000070uL))),
                    exit = Exit.Callx(11, 4, 12),
                ),
                block(12, exit = Exit.Call(12, 14, 13)),
                block(13, exit = Exit.Return(13)),
            ),
            function(
                "leaf",
                block(14, exit = Exit.Return(14)),
                block(15, exit = Exit.Return(15)),
                block(16, exit = Exit.Return(16)),
                block(17, exit = Exit.Return(17)),
            ),
        )
        val input = InputSpec(ByteArray(32), BytesMode.Symbolic(2))
        val paths = SbpfMachine(ir, options(0), recordTrace = true, input = input).use { it.results() }
        val combinations = paths.groupBy { path -> path.pcs().count { it == 2uL } }
        assertEquals(setOf(1, 2), combinations.keys)
        for (group in combinations.values) {
            val targets = group.map { path -> path.pcs().let { it[it.indexOf(11uL) + 1] } }
            assertEquals(listOf(14uL, 15uL, 16uL, 17uL), targets.sorted())
        }
        assertTrue(paths.all { it.status == PathStatus.Success })
    }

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

    // Only callx reaches the loop at 5. The callx itself is reached only after the direct call returns.
    @Test
    fun indirectLoop() {
        val ir = module(
            function(
                "entrypoint",
                block(
                    0,
                    load(0, 1, Width.W8, reg(2)),
                    assign(1, 4, imm(0x100000028uL)),
                    exit = Exit.Call(2, 9, 3),
                ),
                block(3, exit = Exit.Callx(3, 4, 4)),
                block(4, exit = Exit.Return(4)),
                block(5, exit = Exit.Branch(5, Expr.Cmp(CmpOp.Ult, reg(3), reg(1)), 6, 8)),
                block(6, assign(6, 3, bin(BinOp.Add, reg(3), imm(1uL))), exit = Exit.Next(5, pc = 7)),
                block(8, exit = Exit.Return(8)),
            ),
            function("leaf", block(9, exit = Exit.Return(9))),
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
        checkIndirectLoop(block(10, exit = Exit.Next(5, pc = 10)))
    }

    // Even when every block has a predecessor, the loop at 5 has a unique entrance from the prologue.
    @Test
    fun indirectLoopWithCyclicPrologue() {
        checkIndirectLoop(
            block(
                10,
                assign(10, 5, bin(BinOp.Add, reg(5), imm(1uL))),
                exit = Exit.Branch(11, Expr.Cmp(CmpOp.Ult, reg(5), imm(2uL)), 10, 12),
            ),
            block(12, exit = Exit.Next(5, pc = 12)),
        )
    }

    private fun checkIndirectLoop(vararg prologue: IrBlock) {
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
                *prologue,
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
