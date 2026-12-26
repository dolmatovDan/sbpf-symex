package org.sbpf.symex.machine.stats

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.IrBlock
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.assign
import org.sbpf.symex.machine.at
import org.sbpf.symex.machine.bin
import org.sbpf.symex.machine.block
import org.sbpf.symex.machine.function
import org.sbpf.symex.machine.imm
import org.sbpf.symex.machine.load
import org.sbpf.symex.machine.memory.MM_HEAP_START
import org.sbpf.symex.machine.memory.MM_STACK_START
import org.sbpf.symex.machine.module
import org.sbpf.symex.machine.paths
import org.sbpf.symex.machine.reg
import org.sbpf.symex.machine.registerExprs
import org.sbpf.symex.machine.store
import org.sbpf.symex.machine.symbolicInput
import org.sbpf.symex.machine.syscallProgram
import org.sbpf.symex.result.PathStatus
import org.usvm.collection.array.UAllocatedArrayReading
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyscallStatsTest {
    private val heap = imm(MM_HEAP_START)

    private class Reading(val length: Int, val count: Int)

    // Walk only the result of the load. Its index uses ix[1], and ix[0] can enter only via the destination key.
    private fun measure(name: String?, size: Int, dynamic: Boolean = false, same: Boolean = false): Reading {
        val dst = if (dynamic) bin(BinOp.Add, heap, reg(4)) else heap
        val setup = arrayOf(
            load(0, 4, Width.W8, reg(2)),
            load(1, 5, Width.W8, at(2, 1)),
            assign(2, 1, dst),
            assign(3, 2, if (same) dst else imm(MM_STACK_START)),
            assign(4, 3, imm(size.toULong())),
        )
        val read = load(100, 6, Width.W8, bin(BinOp.Add, heap, reg(5)))
        val program = if (name == null) {
            module(
                function(
                    "entrypoint",
                    block(0, *setup, exit = Exit.Next(100)),
                    block(100, read, exit = Exit.Return(101)),
                ),
            )
        } else {
            syscallProgram(name, *setup, after = listOf(read))
        }
        return SbpfMachine(program, input = symbolicInput(2), statsMode = StatsMode.Full).use { machine ->
            val term = machine.analyze().single().registerExprs()[6]
            val reads = FormulaWalker().walk(listOf(term)).readings
            val mem = reads.filterIsInstance<UAllocatedArrayReading<*, *, *>>().single()
            Reading(FormulaWalker.logLength(mem), reads.size)
        }
    }

    @Test
    fun oneUpdatePerRange() {
        val initial = measure(null, 0).length
        for (name in listOf("sol_memcpy_", "sol_memmove_", "sol_memset_")) {
            assertEquals(initial, measure(name, 0).length)
            assertEquals(initial + 1, measure(name, 5).length)
            assertEquals(initial + 1, measure(name, 4097).length)
        }
        assertEquals(initial, measure("sol_memmove_", 4097, same = true).length)
    }

    @Test
    fun adapterIndexIsVisited() {
        val fixed = measure("sol_memcpy_", 5)
        val dynamic = measure("sol_memcpy_", 5, dynamic = true)
        assertEquals(fixed.count + 1, dynamic.count)
    }

    @Test
    fun symbolicReadAfterCopiesReachesSolver() {
        val blocks = mutableListOf(
            block(
                0,
                load(0, 6, Width.W8, reg(2)),
                assign(1, 6, bin(BinOp.And, reg(6), imm(4uL))),
                assign(2, 2, imm(MM_STACK_START)),
                store(3, Width.W8, reg(2), imm(42uL, Width.W8)),
                exit = Exit.Next(4),
            ),
        )
        repeat(4) { i ->
            val pc = 4 * i + 4
            blocks += block(
                pc,
                assign(pc, 1, bin(BinOp.Add, imm(MM_HEAP_START + i.toULong()), reg(6))),
                assign(pc + 1, 2, if (i == 0) reg(2) else at(1, -1)),
                assign(pc + 2, 3, imm(1uL)),
                exit = Exit.Syscall(pc + 3, 0u, "sol_memcpy_", pc + 4),
            )
        }
        blocks += block(20, load(20, 0, Width.W8, imm(MM_HEAP_START + 3uL)), exit = Exit.Return(21))
        val program = module(function("entrypoint", *blocks.toTypedArray()))
        val paths = program.paths(mode = StatsMode.Full)
        assertEquals(setOf(0uL to 42uL, 4uL to 0uL), paths.map { it.registers[6] to it.registers[0] }.toSet())
    }

    @Test
    fun sharedSnapshotsPreserveBranches() {
        val blocks = mutableListOf<IrBlock>()
        // Each snapshot also contains all preceding snapshots. Avoid an exponential walk of their logs.
        blocks += block(0, load(0, 6, Width.W8, reg(2)), exit = Exit.Next(1))
        repeat(24) { i ->
            val pc = 4 * i + 1
            blocks += block(
                pc,
                assign(pc, 1, imm(MM_HEAP_START + i.toULong())),
                assign(pc + 1, 2, if (i == 0) reg(2) else at(1, -1)),
                assign(pc + 2, 3, imm(1uL)),
                exit = Exit.Syscall(pc + 3, 0u, "sol_memcpy_", pc + 4),
            )
        }
        blocks += block(
            97,
            load(97, 0, Width.W8, reg(1)),
            load(98, 7, Width.W8, bin(BinOp.Add, heap, reg(6))),
            exit = Exit.Return(99),
        )
        val program = module(function("entrypoint", *blocks.toTypedArray()))
        SbpfMachine(program, input = symbolicInput()).use { machine ->
            val term = machine.analyze().first().registerExprs()[7]
            val reads = FormulaWalker().walk(listOf(term)).readings
            val mem = reads.filterIsInstance<UAllocatedArrayReading<*, *, *>>().single()
            assertTrue(FormulaWalker.logLength(mem) >= 24)
        }
        for (mode in listOf(StatsMode.Off, StatsMode.Full)) {
            val paths = program.paths(mode = mode)
            assertEquals(2, paths.size)
            assertEquals(setOf(PathStatus.Success, PathStatus.Failure), paths.map { it.status }.toSet())
        }
    }
}
