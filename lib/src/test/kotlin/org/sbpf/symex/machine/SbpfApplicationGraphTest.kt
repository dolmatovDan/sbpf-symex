package org.sbpf.symex.machine

import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.Fault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SbpfApplicationGraphTest {
    // main: [0] two assigns -> branch to 3 / 5; [3] empty, next -> 5; [5] assign -> call fail, return to 8;
    // [8] empty, return. fail: [7] empty, trap.
    private val s0 = assign(0, 1, imm(1uL))
    private val s1 = assign(1, 2, imm(2uL))
    private val branch = Exit.Branch(2, Expr.Cmp(CmpOp.Eq, reg(1), reg(2)), thenTarget = 3, elseTarget = 5)
    private val next3 = Exit.Next(target = 5, pc = 3)
    private val s5 = assign(5, 0, reg(1))
    private val call = Exit.Call(6, target = 7, next = 8)
    private val ret = Exit.Return(8)
    private val trap = Exit.Trap(7, Fault.UnsupportedInstruction)

    private val main = function(
        "main",
        block(0, s0, s1, exit = branch),
        block(3, exit = next3),
        block(5, s5, exit = call),
        block(8, exit = ret),
    )
    private val fail = function("fail", block(7, exit = trap))
    private val graph = SbpfApplicationGraph(module(main, fail))

    @Test
    fun successors() {
        assertEquals(listOf(s1), graph.successors(s0).toList())
        assertEquals(listOf(branch), graph.successors(s1).toList())
        // then, then else; for the empty block 3 the first step is its exit.
        assertEquals(listOf(next3, s5), graph.successors(branch).toList())
        assertEquals(listOf(s5), graph.successors(next3).toList())
        assertEquals(listOf(call), graph.successors(s5).toList())
        assertEquals(listOf(ret), graph.successors(call).toList())
        assertEquals(emptyList(), graph.successors(ret).toList())
        assertEquals(emptyList(), graph.successors(trap).toList())
    }

    @Test
    fun predecessors() {
        assertEquals(setOf(branch, next3), graph.predecessors(s5).toSet())
        assertEquals(emptyList(), graph.predecessors(s0).toList())
    }

    @Test
    fun functions() {
        assertEquals(listOf(s0), graph.entryPoints(main).toList())
        assertEquals(listOf(trap), graph.entryPoints(fail).toList())
        assertEquals(listOf(ret), graph.exitPoints(main).toList())
        assertEquals(listOf(trap), graph.exitPoints(fail).toList())
        assertEquals(main, graph.methodOf(ret))
        assertEquals(fail, graph.methodOf(trap))
        assertEquals(listOf(s0, s1, branch, next3, s5, call, ret), graph.statementsOf(main).toList())
    }

    @Test
    fun lastCallReturnSiteIsOutsideText() {
        for (last in listOf(Exit.Call(0, 0, null), Exit.Callx(0, 1, null))) {
            val caller = function("entrypoint", block(0, exit = last))
            val g = SbpfApplicationGraph(module(caller))
            val site = g.returnSite(last)
            assertEquals(site, g.returnSite(last))
            assertEquals(caller, g.methodOf(site))
            assertEquals(emptyList(), g.successors(site).toList())
            assertEquals(1, g.textSlots)
            assertEquals(null, g.instructionAt(1))
        }
    }

    @Test
    fun calls() {
        assertEquals(listOf(fail), graph.callees(call).toList())
        assertEquals(emptyList(), graph.callees(s5).toList())
        assertEquals(listOf(call), graph.callers(fail).toList())
        assertEquals(emptyList(), graph.callers(main).toList())
    }

    // Identical statements are distinct steps. With a data class, a and b would be the same graph key.
    @Test
    fun stepsAreKeyedByIdentity() {
        val value = imm(1uL)
        val a = assign(0, 1, value)
        val b = assign(0, 1, value)
        val exit = Exit.Return(1)
        val g = SbpfApplicationGraph(module(function("f", block(0, a, b, exit = exit))))
        assertEquals(listOf(b), g.successors(a).toList())
        assertEquals(listOf(exit), g.successors(b).toList())
    }

    // Where an exit leads: the block's first statement, or the exit itself for an empty block.
    @Test
    fun blockEntry() {
        assertEquals(s0, graph.blockEntry(0))
        assertEquals(next3, graph.blockEntry(3))
        assertEquals(trap, graph.blockEntry(7))
        assertFailsWith<IllegalArgumentException> { graph.blockEntry(4) }
    }

    @Test
    fun secondSlotTrapHasNoSuccessors() {
        val f = function("f", block(0, assign(0, 3, imm(1uL)), exit = Exit.Return(2)))
        val g = SbpfApplicationGraph(module(f))
        val second = requireNotNull(g.instructionAt(1))
        assertEquals(f, g.methodOf(second))
        assertEquals(emptyList(), g.successors(second).toList())
    }

    @Test
    fun missingTarget() {
        assertFailsWith<IllegalArgumentException> {
            SbpfApplicationGraph(module(function("f", block(0, exit = Exit.Next(target = 9)))))
        }
    }
}
