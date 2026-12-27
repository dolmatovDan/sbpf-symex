package org.sbpf.symex.machine

import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.AccountSpec
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.Field
import org.sbpf.symex.machine.memory.InputEntry
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.result.PathStatus
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal fun accountInput(writable: Boolean = true, owned: Boolean = true): InputSpec {
    val account = AccountSpec(
        Field.Concrete(ByteArray(32) { 1 }),
        if (owned) PROGRAM_ID else ByteArray(32),
        Field.Concrete(2_000_000uL),
        BytesMode.Concrete(byteArrayOf(42)),
        isWritable = writable,
    )
    return InputSpec(PROGRAM_ID, BytesMode.Concrete(byteArrayOf()), listOf(InputEntry.Account(account)))
}

class SyscallFailureTest {
    @Test
    fun abortRollsBackAndNeverContinues() {
        val program = syscallProgram(
            "abort",
            store(0, Width.W8, at(1, 96), imm(12uL, Width.W8)),
            assign(1, 0, imm(123uL)),
        )
        val path = pathOf(program, accountInput())
        assertEquals(PathStatus.Failure, path.status)
        assertEquals("Abort", path.detail)
        assertEquals(listOf(0uL, 1uL, 2uL), path.pcs())
        assertEquals(123uL, path.registers[0])
        assertContentEquals(byteArrayOf(42), path.accounts.single().data)
    }

    @Test
    fun panicChecksFileBeforeFailing() {
        fun panic(size: ULong, bytes: ByteArray) = pathOf(
            syscallProgram(
                "sol_panic_",
                assign(0, 1, imm(0uL)),
                assign(1, 2, imm(size)),
                assign(2, 3, imm(123uL)),
                assign(3, 4, imm(45uL)),
                rodata = bytes,
            ),
        )
        val path = panic(4uL, "a.rs".encodeToByteArray())
        assertEquals("ProgramFailedToComplete", path.error)
        assertEquals("Panic: a.rs:123:45", path.detail)
        assertEquals(4uL, path.pcs().last())
        assertTrue(path.programLogs.isEmpty())
        assertEquals("InvalidString", panic(1uL, byteArrayOf(-1)).detail)
        assertTrue(panic(1uL, byteArrayOf()).detail.orEmpty().startsWith("AccessViolation"))
    }

    @Test
    fun unsignedArgumentsAndLeadingZeros() {
        val numbers = syscallProgram(
            "sol_log_64_",
            assign(0, 1, imm(ULong.MAX_VALUE)),
            load(1, 3, Width.W8, reg(2)),
            assign(2, 2, imm(0uL)),
            assign(3, 4, imm(10uL)),
            assign(4, 5, imm(255uL)),
        )
        assertEquals(listOf("0xffffffffffffffff, 0x0, 0x3, 0xa, 0xff"), pathOf(numbers, input(3)).programLogs)
        fun key(bytes: ByteArray) = pathOf(syscallProgram("sol_log_pubkey", assign(0, 1, imm(0uL)), rodata = bytes))
        assertEquals(listOf("1".repeat(32)), key(ByteArray(32)).programLogs)
        assertEquals(listOf("1".repeat(31) + "2"), key(ByteArray(31) + 1.toByte()).programLogs)
        assertTrue(key(ByteArray(31)).detail.orEmpty().startsWith("AccessViolation"))
    }
}
