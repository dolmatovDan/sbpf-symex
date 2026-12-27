package org.sbpf.symex.machine

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.AccountSpec
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.Field
import org.sbpf.symex.machine.memory.InputEntry
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.MM_HEAP_START
import org.sbpf.symex.machine.stats.StatsMode
import org.sbpf.symex.result.PathStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal fun symbolicInput(size: Int = 1) = InputSpec(PROGRAM_ID, BytesMode.Symbolic(size))

internal fun IrModule.paths(input: InputSpec = symbolicInput(), mode: StatsMode = StatsMode.Off) =
    SbpfMachine(this, input = input, recordTrace = true, statsMode = mode).use { it.results() }

internal fun IrModule.unsupported(input: InputSpec = InputSpec.EMPTY) = SbpfMachine(this, input = input).use {
    assertIs<SbpfResult.Unsupported>(it.analyze().single().result).reason
}

class SyscallUtf8Test {
    private fun log(size: Int) = syscallProgram(
        "sol_log_",
        assign(0, 1, reg(2)),
        assign(1, 2, imm(size.toULong())),
    )

    @Test
    fun constrainedInput() {
        val valid = listOf("00", "7f", "c280", "dfbf", "e0a080", "ed9fbf", "efbfbf", "f0908080", "f48fbfbf")
        val invalid = listOf("80", "c1bf", "c2", "e09fbf", "eda080", "f08fbfbf", "f4908080", "f5808080", "e280")
        for (text in valid + invalid) {
            val bytes = text.hexToByteArray()
            val path = pathOf(log(bytes.size), InputSpec(PROGRAM_ID, BytesMode.Concrete(bytes)))
            if (text in valid) {
                assertEquals(listOf(bytes.decodeToString()), path.programLogs, text)
            } else {
                assertEquals("InvalidString", path.detail, text)
            }
        }
    }

    @Test
    fun symbolicValidityAndAddress() {
        val paths = log(1).paths()
        assertEquals(2, paths.size)
        assertEquals("InvalidString", paths.single { it.status == PathStatus.Failure }.detail)
        assertTrue(paths.single { it.status == PathStatus.Success }.programLogs.single().single().code < 128)
        val address = syscallProgram(
            "sol_log_",
            load(0, 3, Width.W8, reg(2)),
            assign(1, 1, bin(BinOp.Add, imm(MM_HEAP_START - 1uL), reg(3))),
            assign(2, 2, imm(1uL)),
        ).paths()
        assertEquals(2, address.size)
        assertEquals(listOf("\u0000"), address.single { it.error == null }.programLogs)
        assertEquals(0uL, address.single { it.error != null }.registers[3])
    }

    @Test
    fun logsUseSnapshotAndFinalModel() {
        val call = Exit.Syscall(4, 0u, "sol_log_", 5)
        val program = module(
            function(
                "entrypoint",
                block(
                    0,
                    load(0, 3, Width.W8, reg(2)),
                    assign(1, 3, bin(BinOp.And, reg(3), imm(1uL))),
                    assign(2, 1, reg(2)),
                    assign(3, 2, imm(1uL)),
                    exit = call,
                ),
                block(
                    5,
                    store(5, Width.W8, reg(1), imm(65uL, Width.W8)),
                    exit = Exit.Branch(6, Expr.Cmp(CmpOp.Eq, reg(3), imm(0uL)), 7, 8),
                ),
                block(7, exit = Exit.Syscall(7, 0u, "sol_log_", 8)),
                block(8, exit = Exit.Return(8)),
            ),
        )
        val paths = program.paths()
        assertEquals(3, paths.size)
        for (path in paths.filter { it.error == null }) {
            val first = path.programLogs.first().single().code
            assertEquals(path.registers[3], (first and 1).toULong())
            if (first and 1 == 0) assertEquals("A", path.programLogs[1]) else assertEquals(1, path.programLogs.size)
        }
    }

    @Test
    fun symbolicReadDistinguishesAccountErrors() {
        fun account(writable: Boolean) = InputEntry.Account(
            AccountSpec(Field.Symbolic, PROGRAM_ID, Field.Symbolic, BytesMode.Symbolic(8), isWritable = writable),
        )
        val input = InputSpec(PROGRAM_ID, BytesMode.Symbolic(1), listOf(account(true), account(false), account(false)))
        // Four positions with the stride of an account: three spare areas and an address past the input.
        val paths = syscallProgram(
            "sol_log_",
            load(0, 3, Width.W8, reg(2)),
            assign(1, 4, bin(BinOp.And, reg(3), imm(3uL))),
            assign(2, 4, bin(BinOp.Mul, reg(4), imm(10344uL))),
            assign(3, 1, bin(BinOp.Add, at(1, 104), reg(4))),
            assign(4, 2, imm(1uL)),
        ).paths(input)
        val expected = listOf("AccountDataTooSmall", "InvalidRealloc", "ProgramFailedToComplete")
        assertEquals(expected, paths.map { it.error }.sortedBy { it })
        assertTrue(paths.all { it.programLogs.isEmpty() })
    }

    @Test
    fun symbolicSizeIsUnsupported() {
        val program = syscallProgram("sol_log_", load(0, 2, Width.W8, reg(2)))
        assertTrue(program.unsupported(symbolicInput()).contains("symbolic length"))
    }
}
