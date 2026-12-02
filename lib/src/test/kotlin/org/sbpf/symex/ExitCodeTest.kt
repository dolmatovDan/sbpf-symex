package org.sbpf.symex

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.runner.SbpfRunner
import java.util.Locale
import kotlin.test.assertEquals

// The names of nonzero exit codes against the runner: every builtin error (its number shifted left by 32), Custom(0)
// at 1 << 32, custom codes and codes that are neither. The program is sbpf-ir's asm-errors (op 0: r0 from instruction
// data bytes 1..9), the example asm-errors/exit-builtin with another instruction_data; v3 only, the decoding does
// not depend on the version.
class ExitCodeTest {
    private val runner = SbpfRunner.fromSystemProperty()

    private val codes: List<ULong> =
        (1uL..27uL).map { it shl 32 } + listOf(1uL, 6000uL, 0xFFFFFFFFuL, (1uL shl 32) or 1uL, ULong.MAX_VALUE)

    @TestFactory
    fun exitCodes(): List<DynamicTest> {
        val template = runner.examples.resolve("asm-errors/exit-builtin.json")
        val module = runner.lift(runner.programOf(template, 3))
        return codes.map { code ->
            DynamicTest.dynamicTest("r0 = 0x${code.toString(16)}") {
                // Op 0 and the code in little-endian.
                val bytes = (0 until 8).map { ((code shr (8 * it)) and 0xFFuL).toInt() }
                val ix = "00" + bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
                val overrides = mapOf("instruction_data" to JsonPrimitive(ix))
                val input = runner.inputOf(template, overrides)
                val path = SbpfMachine(module, input = input).use { it.results() }.single()
                assertEquals(runner.run(template, 3, overrides).error, path.error, "r0 = 0x${code.toString(16)}")
            }
        }
    }
}
