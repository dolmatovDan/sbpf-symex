package org.sbpf.symex

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.ir.IrBlock
import org.sbpf.symex.ir.IrFunction
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.runner.SbpfRunner
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class CallDiffTest {
    private val runner = SbpfRunner.fromSystemProperty()
    private val examples = runner.examples.resolve("native-basic")

    // These paths return before the first syscall. div-by-zero also enters a nested function.
    @TestFactory
    fun directCalls() = listOf("bad-op", "short-data", "div-by-zero").flatMap { name ->
        val example = examples.resolve("$name.json")
        runner.versionsOf(example).map { version ->
            DynamicTest.dynamicTest("$name v$version") {
                val module = runner.lift(runner.programOf(example, version))
                val outcome = runner.run(example, version)
                val trace = requireNotNull(outcome.trace)
                val calls = module.exits().filterIsInstance<Exit.Call>().map { it.pc.toULong() }.toSet()
                assertTrue(trace.any { it.last() in calls }, "runner executed no call")
                val paths = SbpfMachine(module, recordTrace = true, input = runner.inputOf(example)).use {
                    it.results()
                }
                compareWithRunner(paths, outcome)
            }
        }
    }

    // alu64 executes a callx before the first syscall. Both traces include the pre-instruction state at that
    // syscall, but the synthetic stop has no comparable exit status or final registers.
    @TestFactory
    fun indirectCallPrefix(): List<DynamicTest> {
        val example = examples.resolve("alu64.json")
        return runner.versionsOf(example).map { version ->
            DynamicTest.dynamicTest("alu64 through first syscall v$version") {
                val module = runner.lift(runner.programOf(example, version))
                val trace = requireNotNull(runner.run(example, version).trace)
                val exits = module.exits().associateBy { it.pc }
                val stop = trace.indexOfFirst { exits[it.last().toInt()] is Exit.Syscall }
                assertTrue(stop >= 0, "runner executed no syscall")
                val prefix = trace.take(stop + 1)
                assertTrue(prefix.any { exits[it.last().toInt()] is Exit.Callx }, "no callx before syscall")
                val input = runner.inputOf(example)
                val path = SbpfMachine(module.stopAtSyscalls(), recordTrace = true, input = input).use {
                    it.results().single()
                }
                assertEquals("UnsupportedInstruction", path.detail)
                firstTraceDifference(prefix, path.trace)?.let { fail(it) }
            }
        }
    }

    private fun IrModule.exits() = functions.flatMap { function -> function.blocks.map { it.exit } }

    private fun IrModule.stopAtSyscalls(): IrModule {
        val stopped = functions.map { function ->
            val blocks = function.blocks.map transform@{ block ->
                val exit = block.exit
                if (exit !is Exit.Syscall) return@transform block
                val trap = Exit.Trap(exit.pc, Fault.UnsupportedInstruction)
                IrBlock(block.start, block.noreturn, block.statements, trap)
            }
            IrFunction(function.entry, function.name, blocks)
        }
        return IrModule(formatVersion, sbpfVersion, entrypoint, textVaddr, roRegion, addressTaken, stopped)
    }
}
