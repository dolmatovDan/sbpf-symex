package org.sbpf.symex.machine

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.MM_HEAP_START
import org.sbpf.symex.machine.memory.MM_INPUT_START
import org.sbpf.symex.result.PathStatus
import org.sbpf.symex.result.toPathResult
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SyscallMemsetTest {
    private val heap = MM_HEAP_START

    private fun fill(dst: ULong, size: ULong) = syscallProgram(
        "sol_memset_",
        assign(0, 1, imm(dst)),
        assign(1, 2, imm(0xab42uL)),
        assign(2, 3, imm(size)),
    )

    @Test
    fun fillsOnlyTheRequestedBytes() {
        for (size in listOf(1, 5, 4096, 4097)) {
            val program = syscallProgram(
                "sol_memset_",
                assign(0, 1, imm(heap + 1uL)),
                assign(1, 2, imm(0xab42uL)),
                assign(2, 3, imm(size.toULong())),
                after = listOf(
                    load(100, 4, Width.W16, at(1, -1)),
                    load(101, 5, Width.W16, at(1, size - 1L)),
                ),
            )
            val path = pathOf(program)
            assertEquals(0uL, path.registers[0])
            assertEquals(0x4200uL, path.registers[4])
            assertEquals(0x42uL, path.registers[5])
        }
    }

    @Test
    fun validatesBeforeNarrowing() {
        assertEquals(PathStatus.Success, pathOf(fill(ULong.MAX_VALUE, 0uL)).status)
        assertEquals(PathStatus.Success, pathOf(fill(HEAP_END - 4097uL, 4097uL)).status)
        for (size in listOf(4098uL, 0x100000001uL, ULong.MAX_VALUE)) {
            assertTrue(pathOf(fill(HEAP_END - 4097uL, size)).detail.orEmpty().contains("store of $size bytes"))
        }
        val data = MM_INPUT_START + 96uL
        assertEquals("ReadonlyDataModified", pathOf(fill(data, 1uL), accountInput(writable = false)).error)
        assertEquals("ExternalAccountDataModified", pathOf(fill(data, 1uL), accountInput(owned = false)).error)
        assertTrue(fill(data, 2uL).unsupported(accountInput()).contains("growing"))
        val program = syscallProgram("sol_memset_", load(0, 3, Width.W8, reg(2)))
        assertTrue(program.unsupported(symbolicInput()).contains("symbolic length"))
        assertFailsWith<NotImplementedError> { program.paths() }
    }

    @Test
    fun symbolicDestinationSplitsGrowthFromWrite() {
        val program = syscallProgram(
            "sol_memset_",
            load(0, 4, Width.W8, reg(2)),
            assign(1, 1, bin(BinOp.Add, at(1, 96), bin(BinOp.And, reg(4), imm(1uL)))),
            assign(2, 2, imm(13uL)),
            assign(3, 3, imm(1uL)),
        )
        val input = InputSpec(PROGRAM_ID, BytesMode.Symbolic(1), accountInput().entries)
        SbpfMachine(program, input = input).use { machine ->
            val states = machine.analyze()
            assertEquals(2, states.size)
            val unsupported = states.map { it.result }.filterIsInstance<SbpfResult.Unsupported>().single()
            assertTrue(unsupported.reason.contains("growing"))
            val success = states.single { it.result == SbpfResult.Exited }.toPathResult()
            assertContentEquals(byteArrayOf(13), success.accounts.single().data)
        }
    }

    @Test
    fun symbolicValueReachesBothEnds() {
        for (edge in listOf(0, 4096)) {
            val program = syscallProgram(
                "sol_memset_",
                assign(0, 1, imm(heap)),
                load(1, 2, Width.W8, reg(2)),
                assign(2, 3, imm(4097uL)),
                after = listOf(load(100, 0, Width.W8, at(1, edge.toLong()))),
            )
            val paths = program.paths()
            assertEquals(setOf(PathStatus.Success, PathStatus.Failure), paths.map { it.status }.toSet())
            paths.forEach { assertEquals(it.registers[2], it.registers[0]) }
        }
    }

    @Test
    fun symbolicDestinationCanMissFirstByte() {
        val program = syscallProgram(
            "sol_memset_",
            load(0, 4, Width.W8, reg(2)),
            assign(1, 4, bin(BinOp.And, reg(4), imm(1uL))),
            assign(2, 1, bin(BinOp.Add, imm(heap), reg(4))),
            assign(3, 2, imm(42uL)),
            assign(4, 3, imm(4097uL)),
            after = listOf(load(100, 0, Width.W8, imm(heap))),
        )
        assertEquals(setOf(0uL to 42uL, 1uL to 0uL), program.paths().map { it.registers[4] to it.registers[0] }.toSet())
    }
}
