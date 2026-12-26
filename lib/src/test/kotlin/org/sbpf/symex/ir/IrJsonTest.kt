package org.sbpf.symex.ir

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class IrJsonTest {
    private val strict = Json(IrJson) { ignoreUnknownKeys = false }

    private inline fun <reified T> decode(text: String) = strict.decodeFromString<T>(text)

    private val emptyBlock =
        """{"start": 0, "noreturn": false, "statements": [], "exit": {"kind": "return", "pc": 0}}"""

    private fun module(block: String = emptyBlock, extra: String = "") = """{
        "format_version": 1,
        "sbpf_version": 3,
        "entrypoint": 0,
        "text_vaddr": "0x100000000",
        "ro_region": {"vaddr": "0x0", "data": "c2JwZg=="},
        "address_taken": [76, 1891],
        "functions": [{"entry": 0, "name": "entrypoint", "blocks": [$block]}]$extra
    }"""

    private val r10 = """{"kind": "reg", "reg": 10}"""

    private fun assignBlock(dst: Int, value: String = r10) = """{"start": 0, "noreturn": false,
        "exit": {"kind": "return", "pc": 1},
        "statements": [{"kind": "assign", "pc": 0, "dst": $dst, "value": $value}]}"""

    private fun loadBlock(dst: Int) = """{"start": 0, "noreturn": false, "exit": {"kind": "return", "pc": 1},
        "statements": [{"kind": "load", "pc": 0, "dst": $dst, "w": 64, "addr": $r10}]}"""

    private fun branchBlock(cond: String) = """{"start": 0, "noreturn": false, "statements": [],
        "exit": {"kind": "branch", "pc": 0, "then": 0, "else": 0, "cond": $cond}}"""

    private fun callxBlock(reg: Int) = """{"start": 0, "noreturn": false, "statements": [],
        "exit": {"kind": "callx", "pc": 0, "reg": $reg, "next": null}}"""

    // Block bb_85 from the example in docs/ir.md.
    @Test
    fun docExampleBlock() {
        val block = decode<IrBlock>(
            """{
              "start": 85,
              "noreturn": false,
              "statements": [
                { "kind": "check", "pc": 85, "error": "DivideByZero",
                  "cond": { "kind": "cmp", "op": "ne",
                    "a": { "kind": "reg", "reg": 3 }, "b": { "kind": "const", "value": "0x0", "w": 64 } } },
                { "kind": "assign", "pc": 85, "dst": 2,
                  "value": { "kind": "bin", "op": "udiv",
                    "a": { "kind": "reg", "reg": 2 }, "b": { "kind": "reg", "reg": 3 } } },
                { "kind": "store", "pc": 86, "w": 64,
                  "addr": { "kind": "bin", "op": "add",
                    "a": { "kind": "reg", "reg": 1 }, "b": { "kind": "const", "value": "0x8", "w": 64 } },
                  "value": { "kind": "reg", "reg": 2 } },
                { "kind": "assign", "pc": 87, "dst": 2, "value": { "kind": "const", "value": "0x0", "w": 64 } }
              ],
              "exit": { "kind": "next", "target": 88 }
            }""",
        )
        assertEquals(85, block.start)
        assertEquals(false, block.noreturn)
        assertEquals(4, block.statements.size)

        val check = assertIs<Stmt.Check>(block.statements[0])
        assertEquals(85, check.pc)
        assertEquals("ne(r3, 0)", check.cond.toString())
        assertSame(Fault.DivideByZero, check.error)

        val div = assertIs<Stmt.Assign>(block.statements[1])
        assertEquals(85, div.pc)
        assertEquals(2, div.dst)
        assertEquals("udiv(r2, r3)", div.value.toString())

        val store = assertIs<Stmt.Store>(block.statements[2])
        assertEquals(86, store.pc)
        assertSame(Width.W64, store.width)
        assertEquals("add(r1, 8)", store.addr.toString())
        assertEquals("r2", store.value.toString())

        val zero = assertIs<Stmt.Assign>(block.statements[3])
        assertEquals(87, zero.pc)
        assertEquals("0", zero.value.toString())

        val exit = assertIs<Exit.Next>(block.exit)
        assertEquals(88, exit.target)
        assertNull(exit.pc)
    }

    @Test
    fun load() {
        val load = assertIs<Stmt.Load>(
            decode<Stmt>("""{"kind": "load", "pc": 10, "dst": 1, "w": 8, "addr": {"kind": "reg", "reg": 2}}"""),
        )
        assertEquals(10, load.pc)
        assertEquals(1, load.dst)
        assertSame(Width.W8, load.width)
        assertEquals("r2", load.addr.toString())
    }

    @Test
    fun exits() {
        val ja = assertIs<Exit.Next>(decode<Exit>("""{"kind": "next", "target": 88, "pc": 92}"""))
        assertEquals(88, ja.target)
        assertEquals(92, ja.pc)

        val branch = assertIs<Exit.Branch>(
            decode<Exit>(
                """{"kind": "branch", "pc": 84, "then": 90, "else": 85,
                    "cond": {"kind": "cmp", "op": "eq", "a": {"kind": "reg", "reg": 3},
                        "b": {"kind": "const", "value": "0x0", "w": 64}}}""",
            ),
        )
        assertEquals(84, branch.pc)
        assertEquals("eq(r3, 0)", branch.cond.toString())
        assertEquals(90, branch.thenTarget)
        assertEquals(85, branch.elseTarget)

        val call = assertIs<Exit.Call>(decode<Exit>("""{"kind": "call", "pc": 7, "target": 84, "next": null}"""))
        assertEquals(7, call.pc)
        assertEquals(84, call.target)
        assertNull(call.next)

        val callx = assertIs<Exit.Callx>(decode<Exit>("""{"kind": "callx", "pc": 7, "reg": 5, "next": 8}"""))
        assertEquals(5, callx.reg)
        assertEquals(8, callx.next)

        // A syscall hash is u32: values from 2³¹ up do not fit in Int.
        val syscall = assertIs<Exit.Syscall>(
            decode<Exit>("""{"kind": "syscall", "pc": 7, "hash": 4000000000, "name": null, "next": 8}"""),
        )
        assertEquals(4_000_000_000u, syscall.hash)
        assertNull(syscall.name)
        assertEquals(8, syscall.next)

        val named = assertIs<Exit.Syscall>(
            decode<Exit>("""{"kind": "syscall", "pc": 7, "hash": 544561597, "name": "sol_log_", "next": 8}"""),
        )
        assertEquals("sol_log_", named.name)

        assertEquals(89, assertIs<Exit.Return>(decode<Exit>("""{"kind": "return", "pc": 89}""")).pc)

        val trap = assertIs<Exit.Trap>(decode<Exit>("""{"kind": "trap", "pc": 9, "error": "ExecutionOverrun"}"""))
        assertEquals(9, trap.pc)
        assertSame(Fault.ExecutionOverrun, trap.error)
    }

    @Test
    fun callFaultsAreNotIrFaults() {
        fun check(error: String) = """{"kind":"check","pc":0,"error":"$error",
            "cond":{"kind":"cmp","op":"ne","a":$r10,"b":{"kind":"const","value":"0x0","w":64}}}"""
        fun trap(error: String) = """{"kind":"trap","pc":1,"error":"$error"}"""
        for (json in listOf(IrJson, strict)) {
            assertIs<Stmt.Check>(json.decodeFromString<Stmt>(check("DivideByZero")))
            assertIs<Exit.Trap>(json.decodeFromString<Exit>(trap("ExecutionOverrun")))
            for (error in listOf("CallDepthExceeded", "CallOutsideTextSegment")) {
                assertFailsWith<SerializationException> { json.decodeFromString<Stmt>(check(error)) }
                assertFailsWith<SerializationException> { json.decodeFromString<Exit>(trap(error)) }
            }
        }
    }

    @Test
    fun nullableFieldsAreRequired() {
        assertFailsWith<SerializationException> { decode<Exit>("""{"kind": "call", "pc": 7, "target": 84}""") }
        assertFailsWith<SerializationException> {
            decode<Exit>("""{"kind": "syscall", "pc": 7, "hash": 1, "next": 8}""")
        }
    }

    @Test
    fun moduleHeader() {
        val module = parseIr(module(), strict)
        assertEquals(1, module.formatVersion)
        assertEquals(3, module.sbpfVersion)
        assertEquals(0, module.entrypoint)
        assertEquals(0x1_0000_0000uL, module.textVaddr)
        assertEquals(0uL, module.roRegion.vaddr)
        assertContentEquals("sbpf".encodeToByteArray(), module.roRegion.data)
        assertEquals(listOf(76, 1891), module.addressTaken)
        assertEquals("entrypoint", module.functions.single().name)
    }

    @Test
    fun formatVersion() {
        // The version is checked before parsing: the remaining fields of a new format may be anything.
        val newer = assertFailsWith<SerializationException> { parseIr("""{"format_version": 2, "functions": "?"}""") }
        assertContains(newer.message!!, "format_version 2")

        val missing = assertFailsWith<SerializationException> {
            parseIr(module().replace("\"format_version\": 1,", ""))
        }
        assertContains(missing.message!!, "format_version")

        assertFailsWith<SerializationException> {
            parseIr(module().replace("\"format_version\": 1", "\"format_version\": \"1\""))
        }
    }

    @Test
    fun registerRanges() {
        parseIr(module(assignBlock(9)), strict)
        parseIr(module(loadBlock(9)), strict)
        parseIr(module(callxBlock(9)), strict)
        for (bad in listOf(module(assignBlock(-1)), module(loadBlock(10)), module(callxBlock(10)))) {
            assertFailsWith<SerializationException>(bad) { parseIr(bad) }
        }
        val error = assertFailsWith<SerializationException> { parseIr(module(assignBlock(10))) }
        assertContains(error.message!!, "pc 0")
    }

    // Values in expressions are checked when the module is loaded: in statements and in the branch condition.
    @Test
    fun exprValues() {
        val badReg = """{"kind": "reg", "reg": 11}"""
        val negReg = """{"kind": "reg", "reg": -1}"""
        val wideConst = """{"kind": "const", "value": "0x100", "w": 8}"""
        val nested = """{"kind": "bin", "op": "add", "a": $r10, "b": $badReg}"""
        parseIr(module(assignBlock(0, r10)), strict)
        for (value in listOf(badReg, negReg, wideConst, nested)) {
            val text = module(assignBlock(0, value))
            assertFailsWith<SerializationException>(text) { parseIr(text) }
        }
        val cond = """{"kind": "cmp", "op": "eq", "a": $badReg, "b": $r10}"""
        val error = assertFailsWith<SerializationException> { parseIr(module(branchBlock(cond))) }
        assertContains(error.message!!, "r11")
    }

    @Test
    fun sbpfVersion() {
        parseIr(module().replace("\"sbpf_version\": 3", "\"sbpf_version\": 0"))
        val error = assertFailsWith<SerializationException> {
            parseIr(module().replace("\"sbpf_version\": 3", "\"sbpf_version\": 2"))
        }
        assertContains(error.message!!, "sbpf_version 2")
    }

    @Test
    fun notAnObject() {
        val error = assertFailsWith<SerializationException> { parseIr("[1]") }
        assertContains(error.message!!, "not a JSON object")
    }

    @Test
    fun badBase64() {
        assertFailsWith<SerializationException> { parseIr(module().replace("c2JwZg==", "c2JwZg=")) }
    }

    @Test
    fun unknownFields() {
        val cases = listOf(
            module(extra = """, "future": 1"""),
            module(
                block = """{"start": 0, "noreturn": false, "exit": {"kind": "return", "pc": 1},
                    "statements": [{"kind": "assign", "pc": 0, "dst": 0, "value": $r10, "future": 1}]}""",
            ),
            module(
                block = """{"start": 0, "noreturn": false, "statements": [],
                    "exit": {"kind": "return", "pc": 0, "future": 1}}""",
            ),
        )
        for (text in cases) {
            assertFailsWith<SerializationException>(text) { parseIr(text, strict) }
            parseIr(text)
        }
    }

    @Test
    fun equalStatementsAreDistinct() {
        val text = """{"kind": "assign", "pc": 0, "dst": 2, "value": {"kind": "const", "value": "0x0", "w": 64}}"""
        assertNotEquals(decode<Stmt>(text), decode<Stmt>(text))
    }
}
