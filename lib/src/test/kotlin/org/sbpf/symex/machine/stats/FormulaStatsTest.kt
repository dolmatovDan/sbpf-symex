package org.sbpf.symex.machine.stats

import io.ksmt.expr.KExpr
import io.ksmt.sort.KBv64Sort
import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.ExtOp
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Stmt
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.REGISTER_COUNT
import org.sbpf.symex.machine.SbpfComponents
import org.sbpf.symex.machine.SbpfContext
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.assign
import org.sbpf.symex.machine.bin
import org.sbpf.symex.machine.branchOnZero
import org.sbpf.symex.machine.branchingProgram
import org.sbpf.symex.machine.check
import org.sbpf.symex.machine.imm
import org.sbpf.symex.machine.load
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.reg
import org.sbpf.symex.machine.store
import org.sbpf.symex.machine.storesThenSymbolicLoad
import org.sbpf.symex.result.FormulaStats
import org.sbpf.symex.result.RunStats
import org.usvm.UMachineOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// The formula walk: depth and size on hand-built terms, and what the machine reports with StatsMode.Full.
class FormulaStatsTest {
    private fun <T> withContext(block: SbpfContext.() -> T): T =
        SbpfContext(SbpfComponents(UMachineOptions())).use { it.block() }

    private fun SbpfContext.symbol(i: Int): KExpr<KBv64Sort> = mkConst("y$i", bv64Sort)

    // add(…add(add(y0, y1), y2)…, yN): every add is one level deeper than its left argument.
    @Test
    fun depthOfChain() = withContext {
        var expr = mkBvAddExpr(symbol(0), symbol(1))
        repeat(9) { expr = mkBvAddExpr(expr, symbol(it + 2)) }
        val shape = FormulaWalker().walk(listOf(expr))
        assertEquals(11, shape.depth)
        // 10 adds and 11 symbols.
        assertEquals(21, shape.size)
    }

    // e_{k+1} = e_k * e_k: a tree of 2^k leaves, a DAG of k + 1 nodes.
    @Test
    fun sharedSubtermsCountOnce() = withContext {
        var expr = symbol(0)
        repeat(30) { expr = mkBvMulExpr(expr, expr) }
        val walker = FormulaWalker()
        val shape = walker.walk(listOf(expr))
        assertEquals(31, shape.size)
        assertEquals(31, shape.depth)
        assertEquals(31L, walker.uniqueTerms)
        // Walking the same term again adds no unique terms.
        walker.walk(listOf(expr))
        assertEquals(31L, walker.uniqueTerms)
    }

    // The walk keeps its own stack: a deep term does not overflow the JVM one.
    @Test
    fun deepTermDoesNotOverflow() = withContext {
        var expr = symbol(0)
        repeat(100_000) { expr = mkBvAddExpr(expr, symbol(it + 1)) }
        assertEquals(100_001, FormulaWalker().depth(expr))
    }

    private val ix8 = InputSpec(ByteArray(32), BytesMode.Symbolic(8))

    private fun measure(ir: IrModule): RunStats =
        SbpfMachine(ir, input = ix8, statsMode = StatsMode.Full).use { machine ->
            machine.analyze()
            assertNotNull(machine.stats())
        }

    private fun measure(vararg statements: Stmt, exit: (Int) -> Exit = { Exit.Return(it) }): RunStats =
        measure(branchingProgram(*statements, exit = exit))

    private val RunStats.f: FormulaStats get() = assertNotNull(formulas)

    // ldxb r3, [r2]; ldxb r5, [r1 + (f^k(r3) & 0xff)] with f(e) = e ^ (e >> 1); stxdw [r10-8], r5: the depth of the
    // address of a symbolic load is part of the loaded value.
    private fun loadDepth(k: Int): Int {
        val address = (0 until k).fold(reg(3) as Expr) { e, _ -> bin(BinOp.Xor, e, bin(BinOp.Lshr, e, imm(1uL))) }
        val stats = measure(
            load(0, 3, Width.W8, reg(2)),
            load(1, 5, Width.W8, bin(BinOp.Add, reg(1), bin(BinOp.And, address, imm(0xffuL)))),
            store(2, Width.W64, bin(BinOp.Add, reg(10), imm((-8L).toULong())), reg(5)),
        )
        return stats.f.storedValueDepth.max
    }

    @Test
    fun symbolicLoadCarriesAddressDepth() {
        assertTrue(loadDepth(4) >= loadDepth(1) + 3, "deeper address, deeper value")
    }

    // ldxb r3, [r2]; r4 = r3; r4 = r4 + (r4 >> 1), k times; if (r4 == 0): two paths. The input byte is a read of
    // input0 at a constant index (depth 2), r3 its zero extension (3); each step adds 2: r4 has depth 3 + 2k. The
    // branch query is the path constraints plus the negated condition, not(eq(r4, 0)), 5 + 2k deep. Every query also
    // carries 4 assertions of usvm itself: input0 is not null, and the types of the three array references.
    @Test
    fun machineReportsQueriesAndRegisters() {
        val k = 3
        val steps = List(k) { assign(2 + it, 4, bin(BinOp.Add, reg(4), bin(BinOp.Lshr, reg(4), imm(1uL)))) }
        val stats = measure(
            load(0, 3, Width.W8, reg(2)),
            assign(1, 4, reg(3)),
            *steps.toTypedArray(),
            exit = branchOnZero(4),
        )
        assertEquals(mapOf("Exited" to 2), stats.machine.paths)
        with(stats.f) {
            // The initial query (usvm's 4 only) and the branch one.
            assertEquals(mapOf(4 to 1, 5 to 1), queryAssertions.values)
            assertEquals(5 + 2 * k, queryDepth.max)
            assertEquals(1, queryReadings.max)
            assertEquals(1, uniqueReadingLog.count)
            // r0–r10 of both paths; r4 is the deepest, r3 next.
            assertEquals(2 * REGISTER_COUNT, registerDepth.count)
            assertEquals(3 + 2 * k, registerDepth.max)
        }
    }

    // storesThenSymbolicLoad: the read that reaches the solver carries the N stores in its log, on top of what the
    // initial state wrote.
    private fun logAfterStores(n: Int): Int = measure(storesThenSymbolicLoad(n)).f.readingLog.max

    @Test
    fun readingLogGrowsWithStores() {
        val base = logAfterStores(0)
        assertEquals(base + 8, logAfterStores(8))
        assertEquals(base + 64, logAfterStores(64))
    }

    // Loads by constant addresses resolve through the log without the solver: the only read in the queries is the
    // input byte, with an empty log.
    @Test
    fun constantReadsStayOutOfQueries() {
        val slot = bin(BinOp.Add, reg(10), imm((-8L).toULong()))
        val stats = measure(
            load(0, 3, Width.W8, reg(2)),
            store(1, Width.W64, slot, reg(3)),
            load(2, 4, Width.W64, slot),
            exit = branchOnZero(4),
        )
        assertEquals(1, stats.f.queryReadings.max)
        assertEquals(0, stats.f.readingLog.max)
    }

    // ldxdw r3, [r2]; stxdw [r10-8], r3; ldxdw r4, [r10-8]: mergedExtract folds the bytes back, so r4 is as deep as
    // r3 rather than a concat of extracts.
    @Test
    fun storeLoadRoundTripKeepsDepth() {
        val slot = bin(BinOp.Add, reg(10), imm((-8L).toULong()))
        val ir = branchingProgram(
            load(0, 3, Width.W64, reg(2)),
            store(1, Width.W64, slot, reg(3)),
            load(2, 4, Width.W64, slot),
        )
        SbpfMachine(ir, input = ix8).use { machine ->
            val state = machine.analyze().single()
            val walker = FormulaWalker()
            val depth = { i: Int -> walker.depth(state.memory.stack.readRegister(i, state.ctx.bv64Sort)) }
            assertEquals(depth(3), depth(4))
        }
    }

    // Forks on constant conditions make trivial queries (already false), which never reach the SMT solver: only the
    // initial query is walked.
    @Test
    fun trivialQueriesAreNotWalked() {
        val stats = measure(
            assign(0, 1, imm(5uL)),
            check(1, Expr.Cmp(CmpOp.Ne, reg(1), imm(0uL))),
            exit = branchOnZero(1),
        )
        assertEquals(3, stats.queries.count)
        assertEquals(2, stats.queries.trivial)
        assertEquals(1, stats.f.queryAssertions.count)
    }

    // ldxb r3, [r2]; ldxb r5, [r1 + r3]; stxdw [r10-8], r5: the read behind r5 is stored, never branched on, so it
    // does not reach the solver; the only solver read is the input byte in the bounds query of the second load.
    @Test
    fun onlyQueryReadsAreSolverReads() {
        val stats = measure(
            load(0, 3, Width.W8, reg(2)),
            load(1, 5, Width.W8, bin(BinOp.Add, reg(1), reg(3))),
            store(2, Width.W64, bin(BinOp.Add, reg(10), imm((-8L).toULong())), reg(5)),
        )
        assertEquals(1, stats.f.uniqueReadingLog.count)
        assertEquals(1, stats.f.storedValueDepth.count)
    }

    // r5 = a stack byte at a symbolic address (a read of mem); stored at another symbolic address, or a constant
    // stored instead; then a third symbolic load, branched on. The read behind r5 is inside the log of the branched
    // read, so it reaches the solver too: one read more than with the constant.
    private fun readsWhenStoring(value: Expr): Int {
        val at = { offset: Long -> bin(BinOp.Add, bin(BinOp.Add, reg(10), imm(offset.toULong())), reg(3)) }
        return measure(
            load(0, 3, Width.W8, reg(2)),
            load(1, 5, Width.W8, at(-0x300L)),
            store(2, Width.W8, at(-0x200L), value),
            load(3, 6, Width.W8, at(-0x100L)),
            exit = branchOnZero(6),
        ).f.queryReadings.max
    }

    @Test
    fun readsInLogsReachTheSolver() {
        val constant = readsWhenStoring(imm(7uL, Width.W8))
        assertEquals(constant + 1, readsWhenStoring(Expr.Ext(ExtOp.Trunc, Width.W8, reg(5))))
    }

    // A store to an unmapped address ends in an AccessViolation and stores nothing: no stored value is counted.
    @Test
    fun failedStoreIsNotCounted() {
        val stats = measure(store(0, Width.W64, imm(0uL), reg(1)))
        assertEquals(mapOf("AccessViolation" to 1), stats.machine.paths)
        assertEquals(0, stats.f.storedValueDepth.count)
    }

    // With Full, the walk of the bounds query of a symbolic access is nested in the access and reported apart.
    @Test
    fun walkTimeIsSeparateFromMemory() {
        val stats = measure(load(0, 3, Width.W8, reg(2)), load(1, 5, Width.W8, bin(BinOp.Add, reg(1), reg(3))))
        with(stats.memory) {
            assertTrue(walkNanos > 0, "the bounds query is walked inside the access")
            assertTrue(solverNanos + walkNanos <= nanos)
        }
        assertTrue(stats.memory.walkNanos <= stats.f.walkNanos)
    }
}
