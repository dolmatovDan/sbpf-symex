package org.sbpf.symex.runner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.sbpf.symex.compareWithRunner
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.Field
import org.sbpf.symex.machine.memory.InputEntry
import org.sbpf.symex.machine.memory.decodeBase58
import org.sbpf.symex.machine.pathOf
import org.sbpf.symex.result.AccountInput
import org.sbpf.symex.result.AccountResult
import org.sbpf.symex.result.ConcreteInput
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

// Only our wrapper is tested here: the runner's own behavior is covered by sbpf-ir tests (asm, registers_and_trace).
class SbpfRunnerTest {
    private val runner = SbpfRunner.fromSystemProperty()
    private val alu64 = runner.examples.resolve("asm/alu64.json")

    // The example points to .v0.so: for v3 the lifter must receive a different file.
    @Test
    fun programOfVersion() {
        for (version in listOf(0, 3)) {
            assertEquals(version, runner.lift(runner.programOf(alu64, version)).sbpfVersion)
        }
        assertEquals(listOf(0, 3), runner.versionsOf(alu64))
    }

    // An example on .v3.so runs only on v3. It is written here so the test does not depend on sbpf-ir having one.
    @Test
    fun programOfV3Only() {
        val program = runner.programOf(alu64, 3)
        val example = createTempFile(suffix = ".json")
        try {
            example.writeText(JsonObject(mapOf("program" to JsonPrimitive(program.toString()))).toString())
            assertEquals(listOf(3), runner.versionsOf(example))
            assertEquals(program, runner.programOf(example, 3))
            assertFailsWith<IllegalArgumentException> { runner.programOf(example, 0) }
        } finally {
            example.deleteExisting()
        }
    }

    // The input the machine gets is the example's: instruction data from hex (whole bytes only), the program id from
    // base58, the accounts with a repeated key as a duplicate of its first entry and the key's flags ORed.
    @Test
    fun inputOfExample() {
        val memory = runner.inputOf(runner.examples.resolve("asm/memory.json"))
        val ix = memory.ix
        assertIs<BytesMode.Concrete>(ix)
        val expected = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88.toByte(), 0x99.toByte())
        assertContentEquals(expected, ix.bytes)
        assertEquals(0x02, memory.programId[0].toInt())
        assertEquals(0, runner.inputOf(alu64).ix.length)
        val example = createTempFile(suffix = ".json")
        try {
            val header = """{"program": "x.v0.so", "program_id": "Asm1111111111111111111111111111111111111111","""
            example.writeText("""$header "instruction_data": "", "accounts": []}""")
            assertEquals(0, runner.inputOf(example).ix.length)
            val owner = """"owner": "11111111111111111111111111111111", "lamports": 1"""
            val a = """{"key": "A1ice11111111111111111111111111111111111111", $owner, "data": "0102"}"""
            val aWritable = """{"key": "A1ice11111111111111111111111111111111111111", $owner, "is_writable": true}"""
            val b = """{"key": "Bob1111111111111111111111111111111111111111", $owner, "is_signer": true}"""
            example.writeText("""$header "instruction_data": "", "accounts": [$a, $b, $aWritable]}""")
            val entries = runner.inputOf(example).entries
            val first = assertIs<InputEntry.Account>(entries[0]).spec
            assertTrue(first.isWritable, "is_writable of the repeated key")
            assertContentEquals(byteArrayOf(1, 2), assertIs<BytesMode.Concrete>(first.data).bytes)
            val second = assertIs<InputEntry.Account>(entries[1]).spec
            assertEquals(true, assertIs<Field.Concrete<Boolean>>(second.isSigner).value)
            assertEquals(0, assertIs<InputEntry.Duplicate>(entries[2]).of)
            // An odd number of hex digits would otherwise silently become an extra byte.
            example.writeText("""$header "instruction_data": "abc"}""")
            assertFailsWith<IllegalArgumentException> { runner.inputOf(example) }
        } finally {
            example.deleteExisting()
        }
    }

    @Test
    fun replayJsonKeepsUnsignedValuesAndLeadingZeros() {
        val key = ByteArray(32) { 0xFF.toByte() }
        val state = AccountResult(key, ByteArray(32), ULong.MAX_VALUE, byteArrayOf(0, -1), executable = true)
        val account = AccountInput(state, isSigner = true, isWritable = false)
        val id = ByteArray(32).apply { this[31] = 1 }
        val input = ConcreteInput(id, byteArrayOf(-128, 1), listOf(account))
        val json = Json.parseToJsonElement(input.toRunnerJson().toString()).jsonObject
        assertEquals("1".repeat(31) + "2", json.getValue("program_id").jsonPrimitive.content)
        assertEquals("8001", json.getValue("instruction_data").jsonPrimitive.content)
        val entry = json.getValue("accounts").jsonArray.single().jsonObject
        assertContentEquals(key, decodeBase58(entry.getValue("key").jsonPrimitive.content))
        assertEquals("1".repeat(32), entry.getValue("owner").jsonPrimitive.content)
        assertEquals("18446744073709551615", entry.getValue("lamports").toString())
        assertEquals("00ff", entry.getValue("data").jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), entry["executable"])
        assertEquals(JsonPrimitive(true), entry["is_signer"])
        assertEquals(JsonPrimitive(false), entry["is_writable"])
    }

    @Test
    fun replayConcreteExampleWithDuplicates() {
        val example = runner.examples.resolve("asm-accounts/accounts-read.json")
        val program = runner.programOf(example, 3)
        val path = pathOf(runner.lift(program), runner.inputOf(example))
        val entries = path.input.toRunnerJson().getValue("accounts").jsonArray
        assertEquals(3, entries.size)
        assertEquals(entries[0], entries[1])
        assertEquals(JsonPrimitive(true), entries[0].jsonObject["is_writable"])
        assertEquals(JsonPrimitive(""), entries[0].jsonObject["data"])
        compareWithRunner(listOf(path), runner.run(program, path.input))
    }

    @Test
    fun replayEmptyInstructionWithoutAccounts() {
        val program = runner.programOf(alu64, 0)
        val path = pathOf(runner.lift(program), runner.inputOf(alu64))
        assertTrue(path.input.accounts.isEmpty())
        assertTrue(path.input.instructionData.isEmpty())
        compareWithRunner(listOf(path), runner.run(program, path.input))
    }
}
