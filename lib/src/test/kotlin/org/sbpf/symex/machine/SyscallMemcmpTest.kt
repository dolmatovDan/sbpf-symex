package org.sbpf.symex.machine

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.MM_HEAP_START
import org.sbpf.symex.machine.memory.MM_STACK_START
import org.sbpf.symex.result.PathStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyscallMemcmpTest {
    private val heap = MM_HEAP_START
    private val name = "sol_memcmp_"

    private fun compare(left: ULong, right: ULong, size: ULong, output: ULong) = syscallProgram(
        name,
        assign(0, 1, imm(left)),
        assign(1, 2, imm(right)),
        assign(2, 3, imm(size)),
        assign(3, 4, imm(output)),
    )

    @Test
    fun firstUnsignedDifferenceWrittenInPlace() {
        fun result(a: ULong, b: ULong, n: ULong) = pathOf(
            syscallProgram(
                name,
                assign(0, 1, imm(heap)),
                assign(1, 2, imm(heap + 8uL)),
                assign(2, 3, imm(n)),
                assign(3, 4, reg(1)),
                store(4, Width.W64, reg(1), imm(a)),
                store(5, Width.W64, reg(2), imm(b)),
                after = listOf(load(100, 5, Width.W64, reg(1))),
            ),
        ).registers[5]
        assertEquals(0x87654321000000ffuL, result(0x876543210000ff01uL, 0xff0001uL, 8uL))
        assertEquals(0x87654321ffffff01uL, result(0x8765432100ff0001uL, 0xff01uL, 8uL))
        assertEquals(0uL, result(0xffffffffuL, 0xffffffffuL, 4uL))
        assertEquals(0uL, result(0xffffffffuL, 0uL, 0uL))
    }

    @Test
    fun readsBeforeCheckingOutput() {
        fun detail(first: ULong, second: ULong, size: ULong, output: ULong) =
            pathOf(compare(first, second, size, output)).detail
        assertEquals("AccessViolation: load of 3 bytes at 0x11", detail(17uL, 18uL, 3uL, 19uL))
        assertEquals("AccessViolation: load of 3 bytes at 0x12", detail(heap, 18uL, 3uL, 19uL))
        assertEquals("AccessViolation: store of 4 bytes at 0x13", detail(17uL, 18uL, 0uL, 19uL))
        assertEquals("UnalignedPointer", detail(heap, heap, 3uL, heap + 1uL))
        assertEquals(PathStatus.Success, pathOf(compare(17uL, 18uL, 0uL, heap)).status)
        assertEquals(PathStatus.Success, pathOf(compare(heap, MM_STACK_START, 4096uL, heap)).status)
        assertTrue(compare(heap, heap, 4097uL, heap).unsupported().contains("4096"))
        assertTrue(compare(heap, heap, ULong.MAX_VALUE, heap).unsupported().contains("4096"))
        assertTrue(
            syscallProgram(name, load(0, 3, Width.W8, reg(2))).unsupported(symbolicInput()).contains("symbolic length"),
        )
    }

    @Test
    fun alignmentFork() {
        val program = syscallProgram(
            name,
            load(0, 5, Width.W8, reg(2)),
            assign(1, 4, bin(BinOp.Add, imm(heap), bin(BinOp.And, reg(5), imm(1uL)))),
            assign(2, 3, imm(0uL)),
            store(3, Width.W32, imm(heap), imm(42uL, Width.W32)),
            after = listOf(load(100, 5, Width.W32, imm(heap))),
        )
        val paths = program.paths()
        assertEquals(2, paths.size)
        val success = paths.single { it.status == PathStatus.Success }
        assertEquals(heap, success.registers[4])
        assertEquals(0uL, success.registers[5])
        assertEquals(heap + 1uL, paths.single { it.detail == "UnalignedPointer" }.registers[4])
    }

    @Test
    fun symbolicComparisonHasThreeSigns() {
        val program = module(
            function(
                "entrypoint",
                block(
                    0,
                    assign(0, 1, reg(2)),
                    assign(1, 2, at(2, 1)),
                    assign(2, 3, imm(1uL)),
                    assign(3, 4, imm(heap)),
                    exit = Exit.Syscall(4, 1u, name, 5),
                ),
                block(
                    5,
                    load(5, 6, Width.W32, reg(4)),
                    load(6, 7, Width.W8, reg(1)),
                    load(7, 8, Width.W8, reg(2)),
                    exit = Exit.Branch(8, Expr.Cmp(CmpOp.Eq, reg(6), imm(0uL)), 10, 9),
                ),
                block(9, exit = Exit.Branch(9, Expr.Cmp(CmpOp.Ugt, reg(6), imm(0x7fffffffuL)), 11, 12)),
                block(10, exit = Exit.Return(10)),
                block(11, exit = Exit.Return(11)),
                block(12, exit = Exit.Return(12)),
            ),
        )
        val paths = program.paths(symbolicInput(2))
        assertEquals(setOf(-1, 0, 1), paths.map { it.registers[7].compareTo(it.registers[8]) }.toSet())
        for (path in paths) {
            val r = path.registers
            assertEquals(0uL, r[0])
            assertEquals((r[7] - r[8]).toUInt().toULong(), r[6])
        }
    }
}
