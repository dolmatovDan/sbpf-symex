package org.sbpf.symex.machine

import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.result.PathStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CallxTest {
    private val versions = listOf(0 to 0x100000120uL, 3 to 0x100000000uL)

    private fun indirect(address: ULong, version: Int, text: ULong) = module(
        function(
            "entrypoint",
            block(0, assign(0, 3, imm(address)), exit = Exit.Callx(1, reg = 3, next = 2)),
            block(2, exit = Exit.Return(2)),
            block(3, assign(3, 0, imm(1uL)), assign(4, 4, imm(42uL)), exit = Exit.Return(5)),
        ),
        sbpfVersion = version,
        textVaddr = text,
    )

    @Test
    fun roundsDownInsideBlockWithoutAddressTaken() {
        for ((version, text) in versions) {
            for (offset in listOf(0uL, 7uL)) {
                val path = pathOf(indirect(text + 4uL * 8uL + offset, version, text))
                assertEquals(PathStatus.Success, path.status)
                assertEquals(42uL, path.registers[4])
                assertEquals(listOf(0uL, 1uL, 4uL, 5uL, 2uL), path.pcs())
                assertEquals(entryRegisters()[10] + 4096uL, path.trace[2][10])
            }
        }
    }

    @Test
    fun boundsBeforeNarrowing() = versions.forEach { (version, base) ->
        val end = base + 6uL * 8uL
        assertEquals(listOf(0uL, 1uL, 5uL, 2uL), pathOf(indirect(end - 1uL, version, base)).pcs())
        for (address in listOf(base - 1uL, end, base + (1uL shl 35) + 32uL, ULong.MAX_VALUE)) {
            val path = pathOf(indirect(address, version, base))
            assertEquals("ProgramFailedToComplete", path.error)
            assertEquals("CallOutsideTextSegment", path.detail)
            assertEquals(listOf(0uL, 1uL), path.pcs())
            assertEquals(entryRegisters()[10] + 4096uL, path.registers[10])
        }
    }

    @Test
    fun landsOnCheckBeforeInstruction() = versions.forEach { (version, base) ->
        val ir = module(
            function(
                "entrypoint",
                block(0, assign(0, 3, imm(base + 24uL)), exit = Exit.Callx(1, 3, 2)),
                block(2, exit = Exit.Return(2)),
                block(
                    3,
                    check(3, Expr.Cmp(CmpOp.Ne, reg(4), imm(0uL))),
                    assign(3, 4, imm(1uL)),
                    exit = Exit.Return(4),
                ),
            ),
            sbpfVersion = version,
            textVaddr = base,
        )
        val path = pathOf(ir)
        assertEquals("DivideByZero", path.detail)
        assertEquals(listOf(0uL, 1uL, 3uL), path.pcs())
    }

    @Test
    fun secondSlotOfFinalLddwIsInsideText() = versions.forEach { (version, base) ->
        fun call(slot: ULong) = module(
            function(
                "entrypoint",
                block(0, assign(0, 3, imm(base + slot * 8uL)), exit = Exit.Callx(1, 3, 2)),
                block(2, exit = Exit.Return(2)),
                block(3, assign(3, 4, imm(ULong.MAX_VALUE)), exit = Exit.Next(5)),
                block(5, exit = Exit.Trap(5, Fault.ExecutionOverrun)),
            ),
            sbpfVersion = version,
            textVaddr = base,
        )
        assertEquals("ExecutionOverrun", pathOf(call(3uL)).detail)
        val second = pathOf(call(4uL))
        assertEquals("UnsupportedInstruction", second.detail)
        assertEquals(listOf(0uL, 1uL, 4uL), second.pcs())
        assertEquals("CallOutsideTextSegment", pathOf(call(5uL)).detail)
    }

    @Test
    fun missingInstructionInPartialIr() = versions.forEach { (version, base) ->
        val ir = module(
            function(
                "entrypoint",
                block(0, assign(0, 3, imm(base + 24uL)), exit = Exit.Callx(1, 3, 2)),
                block(2, exit = Exit.Return(2)),
                block(5, exit = Exit.Return(5)),
            ),
            sbpfVersion = version,
            textVaddr = base,
        )
        SbpfMachine(ir).use { assertIs<SbpfResult.Unsupported>(it.analyze().single().result) }
    }

    @Test
    fun lastCallxReturnsPastEnd() = versions.forEach { (version, base) ->
        val ir = module(
            function("callee", block(0, exit = Exit.Return(0))),
            function("entrypoint", block(1, assign(1, 9, imm(base)), exit = Exit.Callx(2, 9, null))),
            entrypoint = 1,
            sbpfVersion = version,
            textVaddr = base,
        )
        val path = pathOf(ir)
        assertEquals("ExecutionOverrun", path.detail)
        assertEquals(listOf(1uL, 2uL, 0uL), path.pcs())
    }

    @Test
    fun depthPrecedesBadAddress() = versions.forEach { (version, base) ->
        val ir = module(
            function(
                "entrypoint",
                block(0, exit = Exit.Branch(0, Expr.Cmp(CmpOp.Ult, reg(10), imm(0x200040000uL)), 1, 3)),
                block(1, exit = Exit.Call(1, 0, 2)),
                block(2, exit = Exit.Return(2)),
                block(3, exit = Exit.Callx(3, 0, null)),
            ),
            sbpfVersion = version,
            textVaddr = base,
        )
        val path = pathOf(ir)
        assertEquals(3uL, path.pcs().last())
        assertEquals("CallDepthExceeded", path.detail)
        assertEquals(0x200040000uL, path.registers[10])
    }
}
