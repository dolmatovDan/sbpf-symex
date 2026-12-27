package org.sbpf.symex.machine

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.DEFAULT_HEAP_SIZE
import org.sbpf.symex.machine.memory.MM_HEAP_START
import org.sbpf.symex.machine.memory.MM_INPUT_START
import org.sbpf.symex.machine.memory.MM_RODATA_V0_START
import org.sbpf.symex.machine.memory.MM_RODATA_V3_START
import org.sbpf.symex.machine.memory.MM_STACK_START
import org.sbpf.symex.machine.stats.StatsMode
import org.sbpf.symex.result.PathStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal val HEAP_END = MM_HEAP_START + DEFAULT_HEAP_SIZE

class SyscallCopyTest {
    private val heap = MM_HEAP_START
    private val names = listOf("sol_memcpy_", "sol_memmove_")

    private fun copy(name: String, dst: ULong, src: ULong, size: ULong) = syscallProgram(
        name,
        assign(0, 1, imm(dst)),
        assign(1, 2, imm(src)),
        assign(2, 3, imm(size)),
        rodata = byteArrayOf(42),
    )

    @Test
    fun overlappingSnapshotInBothDirections() {
        fun shifted(name: String, dst: Int, src: Int, size: Int) = pathOf(
            syscallProgram(
                name,
                store(0, Width.W64, imm(heap), imm(0x0807060504030201uL)),
                assign(1, 1, imm(heap + dst.toULong())),
                assign(2, 2, imm(heap + src.toULong())),
                assign(3, 3, imm(size.toULong())),
                after = listOf(load(100, 4, Width.W64, imm(heap))),
            ),
        )
        assertEquals(0x0806050403020101uL, shifted("sol_memmove_", 1, 0, 6).registers[4])
        assertEquals(0x0807070605040302uL, shifted("sol_memmove_", 0, 1, 6).registers[4])
        assertEquals(0x0807060504030201uL, shifted("sol_memmove_", 0, 0, 8).registers[4])
        for (offsets in listOf(0 to 1, 1 to 0, 0 to 0)) {
            assertEquals("CopyOverlapping", shifted("sol_memcpy_", offsets.first, offsets.second, 6).detail)
        }
        assertEquals(0x0403020104030201uL, shifted("sol_memcpy_", 4, 0, 4).registers[4])
    }

    @Test
    fun orderRightsAndLengths() {
        val bad = ULong.MAX_VALUE
        assertEquals("CopyOverlapping", pathOf(copy("sol_memcpy_", bad, bad, 1uL)).detail)
        assertEquals("CopyOverlapping", pathOf(copy("sol_memcpy_", heap, heap + 1uL, bad)).detail)
        assertTrue(pathOf(copy("sol_memmove_", bad, bad, 1uL)).detail.orEmpty().contains("store"))
        for (name in names) {
            assertEquals(PathStatus.Success, pathOf(copy(name, bad, bad, 0uL)).status)
            assertTrue(pathOf(copy(name, 0uL, heap, 1uL)).detail.orEmpty().contains("store"))
            assertTrue(pathOf(copy(name, heap, bad, 1uL)).detail.orEmpty().contains("load"))
            assertTrue(pathOf(copy(name, HEAP_END - 4096uL, MM_STACK_START, 4097uL)).detail.orEmpty().contains("store"))
            val data = MM_INPUT_START + 96uL
            val store = copy(name, data, heap, 1uL)
            assertEquals("ReadonlyDataModified", pathOf(store, accountInput(writable = false)).error)
            assertEquals("ExternalAccountDataModified", pathOf(store, accountInput(owned = false)).error)
            assertTrue(copy(name, data, heap, 2uL).unsupported(accountInput()).contains("growing"))
            val symbolic = syscallProgram(name, load(0, 3, Width.W8, reg(2)))
            assertTrue(symbolic.unsupported(symbolicInput()).contains("symbolic length"))
            for (length in listOf(0x80000000uL, 0x100000001uL, bad)) {
                val path = pathOf(copy(name, bad, 0uL, length))
                assertTrue(path.detail.orEmpty().contains("store of $length bytes"))
            }
        }
    }

    @Test
    fun largeCopyToEndIsIndependentOfLaterWrites() {
        for (name in names) {
            val program = syscallProgram(
                name,
                store(0, Width.W8, imm(MM_STACK_START + 4096uL), imm(42uL, Width.W8)),
                assign(1, 1, imm(HEAP_END - 4097uL)),
                assign(2, 2, imm(MM_STACK_START)),
                assign(3, 3, imm(4097uL)),
                after = listOf(
                    store(100, Width.W8, imm(MM_STACK_START + 4096uL), imm(7uL, Width.W8)),
                    load(101, 5, Width.W8, imm(HEAP_END - 1uL)),
                ),
            )
            assertEquals(42uL, pathOf(program).registers[5])
        }
    }

    @Test
    fun symbolicSourceSelectsRodataOrWritableMemory() {
        for (version in listOf(0, 3)) {
            val ro = if (version == 0) MM_RODATA_V0_START else MM_RODATA_V3_START
            val program = syscallProgram(
                "sol_memcpy_",
                load(0, 4, Width.W8, reg(2)),
                assign(1, 4, bin(BinOp.And, reg(4), imm(1uL))),
                assign(2, 1, imm(heap)),
                assign(3, 2, bin(BinOp.Add, imm(ro), bin(BinOp.Mul, reg(4), imm(MM_STACK_START - ro)))),
                assign(4, 3, imm(1uL)),
                store(5, Width.W8, imm(heap), imm(9uL, Width.W8)),
                version = version,
                rodata = byteArrayOf(42),
                after = listOf(load(100, 5, Width.W8, reg(1)), assign(101, 0, reg(5))),
            )
            assertEquals(
                setOf(0uL to 42uL, 1uL to 0uL),
                program.paths().map {
                    it.registers[4] to it.registers[5]
                }.toSet(),
            )
        }
    }

    @Test
    fun symbolicDestinationSplitsOverlapAndAccessFailure() {
        val program = syscallProgram(
            "sol_memcpy_",
            load(0, 4, Width.W8, reg(2)),
            assign(1, 2, imm(HEAP_END - 2uL)),
            assign(2, 1, bin(BinOp.Add, reg(2), reg(4))),
            assign(3, 3, imm(1uL)),
            store(4, Width.W8, reg(2), imm(42uL, Width.W8)),
            after = listOf(load(100, 5, Width.W8, imm(HEAP_END - 1uL))),
        )
        val paths = program.paths()
        assertEquals(3, paths.size)
        assertEquals(0uL, paths.single { it.detail == "CopyOverlapping" }.registers[4])
        val copied = paths.single { it.error == null }
        assertEquals(1uL, copied.registers[4])
        assertEquals(42uL, copied.registers[5])
        assertTrue(paths.single { it.detail.orEmpty().contains("store") }.registers[4] >= 2uL)
    }

    @Test
    fun largeLengthsKeepViolationCategory() {
        for (size in listOf(0x7fffffffuL, 0x80000000uL)) {
            SbpfMachine(copy("sol_memmove_", heap, 0uL, size), statsMode = StatsMode.Time).use {
                assertTrue(it.results().single().detail.orEmpty().contains("store of $size bytes"))
                assertEquals(mapOf("AccessViolation" to 1), it.stats()?.machine?.paths)
            }
        }
    }

    @Test
    fun copyFromUntouchedStackKeepsConcreteZeroLength() {
        for (name in names) {
            for (version in listOf(0, 3)) {
                val program = module(
                    function(
                        "entrypoint",
                        block(
                            0,
                            assign(0, 1, imm(heap)),
                            assign(1, 2, imm(MM_STACK_START)),
                            assign(2, 3, imm(1uL)),
                            exit = Exit.Syscall(3, 1u, name, 4),
                        ),
                        block(
                            4,
                            load(4, 3, Width.W8, reg(1)),
                            assign(5, 1, imm(ULong.MAX_VALUE)),
                            exit = Exit.Syscall(6, 1u, "sol_memset_", 7),
                        ),
                        block(7, exit = Exit.Return(7)),
                    ),
                    sbpfVersion = version,
                )
                val path = pathOf(program)
                assertEquals(PathStatus.Success, path.status)
                assertEquals(0uL, path.registers[3])
            }
        }
    }

    @Test
    fun copiedInputStillControlsExit() {
        for (name in names) {
            val program = syscallProgram(
                name,
                assign(0, 1, imm(heap)),
                assign(1, 3, imm(1uL)),
                after = listOf(load(100, 0, Width.W8, reg(1))),
            )
            assertEquals(setOf(PathStatus.Success, PathStatus.Failure), program.paths().map { it.status }.toSet())
        }
    }
}
