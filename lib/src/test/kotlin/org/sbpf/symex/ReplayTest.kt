package org.sbpf.symex

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.memory.AccountSpec
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.Field
import org.sbpf.symex.machine.memory.InputEntry
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.result.PathResult
import org.sbpf.symex.result.PathStatus
import org.sbpf.symex.runner.SbpfRunner
import java.nio.file.Path
import kotlin.test.assertEquals

// Each path has its own concrete input. Check coverage independently of the order and values chosen by the solver.
class ReplayTest {
    private val runner = SbpfRunner.fromSystemProperty()

    // errors.s dispatches on byte 0. For op 0 the remaining eight bytes become r0, so both exits are reachable.
    @TestFactory
    fun errors(): List<DynamicTest> {
        val example = runner.examples.resolve("asm-errors/exit-builtin.json")
        val spec = runner.inputOf(example)
        val input = InputSpec(spec.programId, BytesMode.Symbolic(spec.ix.length), spec.entries)
        return replay(example, input) { paths ->
            assertEquals(6, paths.size)
            val (exits, faults) = paths.partition { it.input.instructionData.first() == 0.toByte() }
            assertEquals(setOf(PathStatus.Success, PathStatus.Failure), exits.map { it.status }.toSet())
            assertEquals(
                setOf("ProgramFailedToComplete", "AccountDataTooSmall", "ReadonlyDataModified", "ModifiedProgramId"),
                faults.map { it.error }.toSet(),
            )
        }
    }

    // accounts-write.s subtracts 100,000 from the first account, adds it to the second and overwrites eight bytes.
    // Depending on the starting balance the subtraction wraps, leaves too little for rent, or succeeds.
    @TestFactory
    fun transfer(): List<DynamicTest> {
        val example = runner.examples.resolve("asm-accounts/accounts-write.json")
        val spec = runner.inputOf(example)
        val first = (spec.entries.first() as InputEntry.Account).spec
        val source = AccountSpec(
            key = first.key,
            owner = first.owner,
            lamports = Field.Symbolic,
            data = BytesMode.Symbolic(first.data.length),
            isSigner = first.isSigner,
            isWritable = first.isWritable,
            executable = first.executable,
        )
        val input = InputSpec(spec.programId, spec.ix, listOf(InputEntry.Account(source)) + spec.entries.drop(1))
        return replay(example, input) { paths ->
            assertEquals(3, paths.size)
            assertEquals(
                setOf(null, "UnbalancedInstruction", "InsufficientFundsForRent"),
                paths.map { it.error }.toSet(),
            )
            for (path in paths) {
                val before = path.input.accounts.first().state
                val debit = if (path.status == PathStatus.Success) 100_000uL else 0uL
                assertEquals(before.lamports - debit, path.accounts.first().lamports)
            }
        }
    }

    private fun replay(example: Path, input: InputSpec, checkPaths: (List<PathResult>) -> Unit): List<DynamicTest> =
        runner.versionsOf(example).map { version ->
            DynamicTest.dynamicTest("${example.fileName} v$version") {
                val program = runner.programOf(example, version)
                val module = runner.lift(program)
                val paths = SbpfMachine(module, recordTrace = true, input = input).use { it.results() }
                for (path in paths) {
                    compareWithRunner(listOf(path), runner.run(program, path.input))
                }
                checkPaths(paths)
            }
        }
}
