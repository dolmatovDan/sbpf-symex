package org.sbpf.symex.machine.stats

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Stmt
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.bin
import org.sbpf.symex.machine.block
import org.sbpf.symex.machine.function
import org.sbpf.symex.machine.imm
import org.sbpf.symex.machine.load
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.module
import org.sbpf.symex.machine.reg
import org.sbpf.symex.machine.store
import org.sbpf.symex.result.RunStats
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// The memory section counts loads and stores by address kind and separates the solver time of the bounds forks.
class MemoryStatsTest {
    private val stackSlot = bin(BinOp.Add, reg(10), imm((-8L).toULong()))

    // r1 + r3, where r3 is the symbolic first byte of the instruction data.
    private val symbolicAddress = bin(BinOp.Add, reg(1), reg(3))

    private fun program(vararg statements: Stmt) =
        module(function("entrypoint", block(0, *statements, exit = Exit.Return(statements.size))))

    private val symbolicByte = InputSpec(ByteArray(32), BytesMode.Symbolic(1))

    private fun measure(vararg statements: Stmt): RunStats =
        SbpfMachine(program(*statements), input = symbolicByte, statsMode = StatsMode.Time).use { machine ->
            machine.analyze()
            assertNotNull(machine.stats())
        }

    // stxdw [r10-8]; ldxb r3, [r2]; ldxdw r4, [r10-8]; ldxb r5, [r1+r3]; stb [r1+r3], 1.
    // The symbolic load forks: past the input it is an AccessViolation, and the store runs on the other side only.
    @Test
    fun countsByKind() {
        val stats = measure(
            store(0, Width.W64, stackSlot, imm(7uL)),
            load(1, 3, Width.W8, reg(2)),
            load(2, 4, Width.W64, stackSlot),
            load(3, 5, Width.W8, symbolicAddress),
            store(4, Width.W8, symbolicAddress, imm(1uL, Width.W8)),
        )
        assertEquals(mapOf("AccessViolation" to 1, "Exited" to 1), stats.machine.paths)
        with(stats.memory) {
            assertEquals(2, constLoads)
            assertEquals(1, constStores)
            assertEquals(1, symbolicLoads)
            assertEquals(1, symbolicStores)
            assertTrue(solverNanos > 0, "the bounds forks query the solver")
            assertTrue(solverNanos <= nanos, "nested solver time within the access time")
            assertTrue(solverNanos <= stats.queries.nanos)
        }
    }

    // Constant addresses are checked in Kotlin: no query is nested in the accesses.
    @Test
    fun constantAccessesDoNotQuery() {
        val stats = measure(
            store(0, Width.W64, stackSlot, imm(7uL)),
            load(1, 4, Width.W64, stackSlot),
        )
        with(stats.memory) {
            assertEquals(1, constLoads)
            assertEquals(1, constStores)
            assertEquals(0, symbolicLoads + symbolicStores)
            assertEquals(0L, solverNanos)
            assertTrue(nanos > 0)
        }
    }
}
