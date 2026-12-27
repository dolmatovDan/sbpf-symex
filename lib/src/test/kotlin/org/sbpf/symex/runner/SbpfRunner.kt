package org.sbpf.symex.runner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.sbpf.symex.ir.IrJson
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.parseIr
import org.sbpf.symex.machine.memory.AccountSpec
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.Field
import org.sbpf.symex.machine.memory.InputEntry
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.decodeBase58
import org.sbpf.symex.machine.memory.decodeHex
import org.sbpf.symex.result.ConcreteInput
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.Path
import kotlin.io.path.absolute
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.io.path.writeText

// The sbpf-ir lifter and runner (the sbpf-lift binary), run live: the reference the machine is compared against.
// sbpf-lift is built by the Gradle task buildSbpfLift; the path to sbpf-ir comes in the sbpf.ir property.
class SbpfRunner(sbpfIr: Path) {
    private val binary = sbpfIr.resolve("target/release/sbpf-lift")

    // Runner examples: tests/examples/<contract>/*.json.
    val examples: Path = sbpfIr.resolve("tests/examples")

    // Strict parsing: without fixtures this is the only place where tests notice a new lifter field.
    fun lift(program: Path): IrModule =
        parseIr(execute("lift", program.toString()), Json(IrJson) { ignoreUnknownKeys = false })

    // overrides replace fields of the example (e.g. instruction_data), so that a test can vary one example.
    fun run(example: Path, version: Int, overrides: Map<String, JsonElement> = emptyMap()): Outcome =
        run(programOf(example, version), JsonObject(readExample(example) + overrides))

    // Replay a path without consulting the example: every input value comes from the path's model.
    fun run(program: Path, input: ConcreteInput): Outcome = run(program, input.toRunnerJson())

    private fun run(program: Path, input: JsonObject): Outcome = withTempDir { dir ->
        // The temporary file lives in a different directory, so the program path must be absolute.
        val json = JsonObject(input + ("program" to JsonPrimitive(program.absolute().toString())))
        val file = dir.resolve("input.json").apply { writeText(json.toString()) }
        OutcomeJson.decodeFromString<Outcome>(execute("run", file.toString(), "--registers", "--trace"))
    }

    // sBPF versions the example runs on: an example on .v0.so is built for v0 and v3, one on .v3.so only for v3
    // (jmp32 exists only in v3).
    fun versionsOf(example: Path): List<Int> = programBaseAndVersions(example).second

    // The machine's input for the example: the program id, the instruction data and the accounts, all concrete, so the
    // symbolic run sees the same input region as the runner. A repeated key is a duplicate of its first entry, and the
    // flags of a key are ORed over its entries, as the runtime compiles the message (memory-notes.md, 3).
    fun inputOf(example: Path, overrides: Map<String, JsonElement> = emptyMap()): InputSpec {
        val json = readExample(example) + overrides
        val programId = decodeBase58(json.getValue("program_id").jsonPrimitive.content)
        val ix = decodeHex(json.getValue("instruction_data").jsonPrimitive.content)
        val accounts = json["accounts"]?.jsonArray.orEmpty().map { it.jsonObject }
        val keys = accounts.map { it.getValue("key").jsonPrimitive.content }
        fun flag(account: JsonObject, name: String) = account[name]?.jsonPrimitive?.boolean ?: false
        fun anyFlag(key: String, name: String) = accounts.indices.any { keys[it] == key && flag(accounts[it], name) }
        val entries = accounts.mapIndexed { index, account ->
            val key = keys[index]
            val first = keys.indexOf(key)
            if (first < index) return@mapIndexed InputEntry.Duplicate(first)
            // rent_epoch is not read: the program always sees u64::MAX there.
            InputEntry.Account(
                AccountSpec(
                    key = Field.Concrete(decodeBase58(key)),
                    owner = decodeBase58(account.getValue("owner").jsonPrimitive.content),
                    lamports = Field.Concrete(account.getValue("lamports").jsonPrimitive.content.toULong()),
                    data = BytesMode.Concrete(decodeHex(account["data"]?.jsonPrimitive?.content.orEmpty())),
                    isSigner = Field.Concrete(anyFlag(key, "is_signer")),
                    isWritable = anyFlag(key, "is_writable"),
                    executable = flag(account, "executable"),
                ),
            )
        }
        return InputSpec(programId, BytesMode.Concrete(ix), entries)
    }

    // The program for a given version is the sibling .v<version>.so of the one in the example.
    fun programOf(example: Path, version: Int): Path {
        val (base, versions) = programBaseAndVersions(example)
        require(version in versions) { "$example: no program for v$version" }
        return example.absolute().parent.resolve("$base.v$version.so").normalize()
    }

    // The program path without the version suffix, and the versions it is built for.
    private fun programBaseAndVersions(example: Path): Pair<String, List<Int>> {
        val program = readExample(example).getValue("program").jsonPrimitive.content
        return when {
            program.endsWith(".v0.so") -> program.removeSuffix(".v0.so") to listOf(0, 3)
            program.endsWith(".v3.so") -> program.removeSuffix(".v3.so") to listOf(3)
            else -> throw IllegalArgumentException("$example: program $program is neither .v0.so nor .v3.so")
        }
    }

    private fun readExample(example: Path) = Json.parseToJsonElement(example.readText()).jsonObject

    // Output goes to a file (-o), stderr to a file, stdout is discarded: no need to read the streams in parallel
    // as TSA's executeCommandWithTimeout does, and a full pipe buffer won't hang the process. The timeout keeps
    // a hung runner from hanging the tests.
    private fun execute(vararg args: String): String = withTempDir { dir ->
        val output = dir.resolve("output.json")
        val errors = dir.resolve("stderr.txt").toFile()
        val command = listOf(binary.toString(), *args, "-o", output.toString())
        val process = ProcessBuilder(command)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(errors)
            .start()
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("${command.joinToString(" ")}: no answer in $TIMEOUT_SECONDS s")
        }
        check(process.exitValue() == 0) {
            "${command.joinToString(" ")}: exit code ${process.exitValue()}\n${errors.readText()}"
        }
        output.readText()
    }

    @OptIn(ExperimentalPathApi::class)
    private fun <T> withTempDir(block: (Path) -> T): T {
        val dir = createTempDirectory("sbpf-runner")
        try {
            return block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    companion object {
        private const val TIMEOUT_SECONDS = 60L

        fun fromSystemProperty() = SbpfRunner(
            Path(requireNotNull(System.getProperty("sbpf.ir")) { "sbpf.ir is not set: run tests via Gradle" }),
        )
    }
}
