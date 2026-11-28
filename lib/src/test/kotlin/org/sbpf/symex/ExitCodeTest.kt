package org.sbpf.symex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.runner.SbpfRunner
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.assertEquals

// The names of nonzero exit codes against the runner: every builtin error (its number shifted left by 32), Custom(0)
// at 1 << 32, custom codes and codes that are neither. The program is sbpf-ir's asm-errors (op 0: r0 from instruction
// data bytes 1..9), the example a copy of asm-errors/exit-builtin with another code; v3 only, the decoding does not
// depend on the version.
class ExitCodeTest {
    private val runner = SbpfRunner.fromSystemProperty()

    private val codes: List<ULong> =
        (1uL..27uL).map { it shl 32 } + listOf(1uL, 6000uL, 0xFFFFFFFFuL, (1uL shl 32) or 1uL, ULong.MAX_VALUE)

    @OptIn(ExperimentalPathApi::class)
    @TestFactory
    fun exitCodes(): List<DynamicTest> {
        val template = runner.examples.resolve("asm-errors/exit-builtin.json")
        val program = runner.programOf(template, 3)
        val module = runner.lift(program)
        val json = Json.parseToJsonElement(template.readText()).jsonObject
        return codes.map { code ->
            DynamicTest.dynamicTest("r0 = 0x${code.toString(16)}") {
                val dir = createTempDirectory("exit-code")
                try {
                    val example = write(dir, json, program, code)
                    val path = SbpfMachine(module, input = runner.inputOf(example)).use { it.results() }.single()
                    assertEquals(runner.run(example, 3).error, path.error, "r0 = 0x${code.toString(16)}")
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    }

    // The template with an absolute program path (the copy lives elsewhere) and op 0 with the code in little-endian.
    private fun write(dir: Path, template: JsonObject, program: Path, code: ULong): Path {
        val ix = "00" + (0 until 8).joinToString("") { "%02x".format(((code shr (8 * it)) and 0xFFuL).toInt()) }
        val example = JsonObject(
            template + mapOf(
                "program" to JsonPrimitive(program.toString()),
                "instruction_data" to JsonPrimitive(ix),
            ),
        )
        return dir.resolve("exit-code.json").apply { writeText(example.toString()) }
    }
}
