package org.sbpf.symex.machine

import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.MM_STACK_START
import org.sbpf.symex.result.PathStatus
import kotlin.test.Test
import kotlin.test.assertEquals

class CallTest {
    @Test
    fun nestedFrames() {
        fun setRegisters(firstPc: Int, base: Int) = Array(10) { i -> assign(firstPc + i, i, imm((base + i).toULong())) }

        for (version in listOf(0, 3)) {
            val ir = module(
                function(
                    "entrypoint",
                    block(0, *setRegisters(0, 10), exit = Exit.Call(10, target = 13, next = 11)),
                    block(11, assign(11, 0, imm(0uL)), exit = Exit.Return(12)),
                ),
                function(
                    "outer",
                    block(13, *setRegisters(13, 20), exit = Exit.Call(23, target = 25, next = 24)),
                    block(24, exit = Exit.Return(24)),
                ),
                function("inner", block(25, *setRegisters(25, 30), exit = Exit.Return(35))),
                sbpfVersion = version,
            )
            val path = pathOf(ir)
            assertEquals(PathStatus.Success, path.status)
            fun registersAt(pc: Int) = path.trace.single { it.last() == pc.toULong() }.dropLast(1)
            fun expected(first: Int, saved: Int, depth: Int) =
                (0..9).map { (it + if (it < 6) first else saved).toULong() } +
                    (MM_STACK_START + 4096uL * depth.toULong())
            assertEquals(expected(10, 10, 2), registersAt(13))
            assertEquals(expected(20, 20, 3), registersAt(25))
            assertEquals(expected(30, 20, 2), registersAt(24))
            assertEquals(expected(30, 10, 1), registersAt(11))
        }
    }

    @Test
    fun sharedMemoryAcrossFrames() = listOf(0, 3).forEach { version ->
        val ir = module(
            function(
                "entrypoint",
                block(0, assign(0, 1, at(10, -8)), exit = Exit.Call(1, target = 4, next = 2)),
                block(2, load(2, 2, Width.W64, at(10, -8)), exit = Exit.Return(3)),
            ),
            function(
                "write",
                block(
                    4,
                    store(4, Width.W64, reg(1), imm(42uL)),
                    store(5, Width.W64, at(10, -8), imm(77uL)),
                    exit = Exit.Return(6),
                ),
            ),
            sbpfVersion = version,
        )
        assertEquals(42uL, pathOf(ir).registers[2])
    }

    @Test
    fun recursiveEntryDepth() = listOf(0, 3).forEach { version ->
        fun recurse(frames: Int) = module(
            function(
                "entrypoint",
                block(
                    0,
                    exit = Exit.Branch(
                        0,
                        Expr.Cmp(CmpOp.Ult, reg(10), imm(MM_STACK_START + frames.toULong() * 4096uL)),
                        1,
                        2,
                    ),
                ),
                block(1, exit = Exit.Call(1, target = 0, next = 2)),
                block(2, exit = Exit.Return(2)),
            ),
            sbpfVersion = version,
        )
        val ok = pathOf(recurse(64))
        assertEquals(PathStatus.Success, ok.status)
        assertEquals(64, ok.pcs().count { it == 2uL })
        val failed = pathOf(recurse(65))
        assertEquals("ProgramFailedToComplete", failed.error)
        assertEquals("CallDepthExceeded", failed.detail)
        assertEquals(64, failed.pcs().count { it == 1uL })
        assertEquals(MM_STACK_START + 0x40000uL, failed.registers[10])
    }

    @Test
    fun lastCallOverrunsOnlyOnReturn() = listOf(0, 3).forEach { version ->
        fun lastCall(exit: Exit) = module(
            function("callee", block(0, assign(0, 0, imm(1uL)), exit = exit)),
            function("entrypoint", block(2, exit = Exit.Call(2, target = 0, next = null))),
            entrypoint = 2,
            sbpfVersion = version,
        )
        val path = pathOf(lastCall(Exit.Return(1)))
        assertEquals("ExecutionOverrun", path.detail)
        assertEquals(listOf(2uL, 0uL, 1uL), path.pcs())
        assertEquals(entryRegisters()[10], path.registers[10])
        assertEquals("UnsupportedInstruction", pathOf(lastCall(Exit.Trap(1, Fault.UnsupportedInstruction))).detail)
    }
}
