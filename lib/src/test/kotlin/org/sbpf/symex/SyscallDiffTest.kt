package org.sbpf.symex

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.runner.SbpfRunner
import java.nio.file.Path
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SyscallDiffTest {
    private val runner = SbpfRunner.fromSystemProperty()
    private val example = Path.of(requireNotNull(javaClass.getResource("/syscalls/example.json")).toURI())

    private class Case(op: Int, val name: String, length: Int, payload: String = "68693132333435364142434445464748") {
        val ix = "%02x88%02x%02x".format(Locale.ROOT, op, length and 0xff, length shr 8) + payload
    }

    private val cases = listOf(
        Case(0, "sol_log_", 2),
        Case(0, "sol_log_", 0),
        Case(0, "sol_log_", 2, "c080"),
        Case(0, "sol_log_", 4097),
        Case(1, "sol_log_64_", 3),
        Case(2, "sol_log_pubkey", 0, "00".repeat(31) + "ff"),
        Case(3, "abort", 0),
        Case(4, "sol_panic_", 2),
        Case(4, "sol_panic_", 2, "c080"),
        Case(5, "sol_memcpy_", 4097),
        Case(5, "sol_memcpy_", 0),
        Case(6, "sol_memcpy_", 3),
        Case(7, "sol_memmove_", 6),
        Case(8, "sol_memmove_", 6),
        Case(9, "sol_memset_", 0),
        Case(9, "sol_memset_", 5),
        Case(9, "sol_memset_", 4097),
        Case(10, "sol_memcmp_", 4),
        Case(10, "sol_memcmp_", 0),
        Case(11, "sol_memcmp_", 3),
    )

    @TestFactory
    fun compareSyscalls(): List<DynamicTest> = runner.versionsOf(example).flatMap { version ->
        val module = runner.lift(runner.programOf(example, version))
        assertEquals(version, module.sbpfVersion)
        val exits = module.functions.flatMap { it.blocks }.map { it.exit }
        assertTrue(exits.none { it is Exit.Call || it is Exit.Callx })
        val calls = exits.filterIsInstance<Exit.Syscall>().associate { it.pc.toULong() to it.name }
        assertEquals(cases.map { it.name }.toSet(), calls.values.toSet())
        cases.map { case ->
            DynamicTest.dynamicTest("v$version ${case.name} ${case.ix}") {
                val overrides = mapOf("instruction_data" to JsonPrimitive(case.ix))
                val input = runner.inputOf(example, overrides)
                val paths = SbpfMachine(module, recordTrace = true, input = input).use { it.results() }
                val outcome = runner.run(example, version, overrides)
                compareWithRunner(paths, outcome)
                val path = paths.single()
                assertEquals(listOf(case.name), path.trace.mapNotNull { calls[it.last()] })
                val logs = outcome.logs
                    .filter {
                        it.startsWith("Program log: ")
                    }.map { it.removePrefix("Program log: ") }
                assertEquals(logs, path.programLogs)
            }
        }
    }
}
