package org.sbpf.symex.machine

import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Stmt
import org.sbpf.symex.machine.memory.MM_RODATA_V0_START
import org.sbpf.symex.machine.memory.MM_RODATA_V3_START
import org.sbpf.symex.machine.stats.StatsMode
import org.sbpf.symex.result.PathStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

internal fun syscallProgram(
    name: String?,
    vararg setup: Stmt,
    after: List<Stmt> = emptyList(),
    next: Int? = 100,
    version: Int = 3,
    rodata: ByteArray = byteArrayOf(),
    exit: Exit = Exit.Return(100 + after.size),
): IrModule = module(
    function(
        "entrypoint",
        block(0, *setup, exit = Exit.Syscall(setup.size, 1u, name, next)),
        block(100, *after.toTypedArray(), exit = exit),
    ),
    sbpfVersion = version,
    rodata = rodata,
)

class SyscallLogTest {
    private fun log(
        data: ByteArray,
        version: Int = 3,
        length: ULong = data.size.toULong(),
        start: ULong = if (version == 0) MM_RODATA_V0_START else MM_RODATA_V3_START,
        next: Int? = 100,
        after: List<Stmt> = emptyList(),
    ) = syscallProgram(
        "sol_log_",
        assign(0, 0, imm(17uL)),
        assign(1, 1, imm(start)),
        assign(2, 2, imm(length)),
        assign(3, 5, imm(7uL)),
        version = version,
        rodata = data,
        after = after,
        next = next,
    )

    @Test
    fun rodataAndContinuation() {
        val message = "Ошибка перевода"
        for (version in listOf(0, 3)) {
            val path = pathOf(log(message.encodeToByteArray(), version))
            assertEquals(listOf(message), path.programLogs)
            assertEquals(PathStatus.Success, path.status)
            assertEquals(listOf(0uL, 1uL, 2uL, 3uL, 4uL, 100uL), path.pcs())
            assertEquals(17uL, path.trace[4][0])
            assertEquals(0uL, path.registers[0])
            assertEquals(path.trace[4].subList(1, 11), path.registers.drop(1))
        }
        val error = pathOf(log(message.encodeToByteArray(), after = listOf(assign(100, 0, imm(5uL)))))
        assertEquals("Custom(5)", error.error)
        assertEquals(listOf(message), error.programLogs)
    }

    @Test
    fun logsAreIndependentOfInstructionTracing() {
        val path = SbpfMachine(log("hi".encodeToByteArray()), recordTrace = false).use { it.results().single() }
        assertTrue(path.trace.isEmpty())
        assertEquals(listOf("hi"), path.programLogs)
    }

    @Test
    fun emptyOverrunAndBounds() {
        assertEquals(listOf(""), pathOf(log(byteArrayOf(), start = ULong.MAX_VALUE)).programLogs)
        val overrun = pathOf(log(byteArrayOf(65), next = null))
        assertEquals("ExecutionOverrun", overrun.detail)
        assertEquals(listOf("A"), overrun.programLogs)
        assertEquals(4uL, overrun.pcs().last())
        val invalid = pathOf(log(byteArrayOf(65), length = 2uL))
        assertTrue(assertNotNull(invalid.detail).startsWith("AccessViolation"))
        assertEquals(17uL, invalid.registers[0])
        assertTrue(invalid.programLogs.isEmpty())
    }

    @Test
    fun invalidStringStopsAtCall() {
        val program = log(byteArrayOf(0xc0.toByte(), 0x80.toByte()))
        SbpfMachine(program, recordTrace = true, statsMode = StatsMode.Time).use {
            val path = it.results().single()
            assertEquals("ProgramFailedToComplete", path.error)
            assertEquals("InvalidString", path.detail)
            assertEquals(4uL, path.pcs().last())
            assertEquals(17uL, path.registers[0])
            assertTrue(path.programLogs.isEmpty())
            assertEquals(mapOf("SyscallError.InvalidString" to 1), assertNotNull(it.stats()).machine.paths)
        }
    }

    @Test
    fun explicitLimits() {
        assertEquals(4096, pathOf(log(ByteArray(4096))).programLogs.single().length)
        assertTrue(log(ByteArray(4097)).unsupported().contains("4096"))
        assertTrue(log(byteArrayOf(), length = ULong.MAX_VALUE).unsupported().contains("4096"))
        for (name in listOf(null, "unmodeled")) {
            assertTrue(syscallProgram(name).unsupported().contains("pc 0"))
        }
    }
}
