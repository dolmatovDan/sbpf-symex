package org.sbpf.symex.result

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.ExtOp
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.PROGRAM_ID
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.assign
import org.sbpf.symex.machine.at
import org.sbpf.symex.machine.bin
import org.sbpf.symex.machine.imm
import org.sbpf.symex.machine.load
import org.sbpf.symex.machine.memory.AccountSpec
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.Field
import org.sbpf.symex.machine.memory.InputEntry
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.pathOf
import org.sbpf.symex.machine.program
import org.sbpf.symex.machine.reg
import org.sbpf.symex.machine.store
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

// The accounts of a finished path, as the runner reports them: read back from the input region after a successful
// run, the initial ones after a failed one. Account 0 (the program's, writable, 8 bytes of data) is at r1 + 8: lamports
// r1 + 80, data r1 + 96; account 1 (foreign, writable, no data) follows at r1 + 10352: lamports r1 + 10424; entry 2
// duplicates account 0.
class AccountsResultTest {
    private val key0 = ByteArray(32) { 0x11 }
    private val key1 = ByteArray(32) { 0x22 }
    private val data0 = ByteArray(8) { (it + 1).toByte() }

    private fun input(ix: ByteArray = ByteArray(0)) = InputSpec(
        PROGRAM_ID,
        BytesMode.Concrete(ix),
        listOf(
            account(key0, PROGRAM_ID, 2_000_000uL, data0),
            account(key1, ByteArray(32), 1_000_000uL, ByteArray(0)),
            InputEntry.Duplicate(0),
        ),
    )

    private fun account(key: ByteArray, owner: ByteArray, lamports: ULong, data: ByteArray) = InputEntry.Account(
        AccountSpec(Field.Concrete(key), owner, Field.Concrete(lamports), BytesMode.Concrete(data), isWritable = true),
    )

    // Moves 100 lamports from account 0 to account 1 and writes 0xAB into data[0] of account 0.
    private val transfer = arrayOf(
        load(0, 3, Width.W64, at(1, 80)),
        assign(1, 3, bin(BinOp.Sub, reg(3), imm(100uL))),
        store(2, Width.W64, at(1, 80), reg(3)),
        load(3, 4, Width.W64, at(1, 10424)),
        assign(4, 4, bin(BinOp.Add, reg(4), imm(100uL))),
        store(5, Width.W64, at(1, 10424), reg(4)),
        store(6, Width.W8, at(1, 96), imm(0xABuL, Width.W8)),
    )

    @Test
    fun afterSuccess() {
        val path = pathOf(program(*transfer), input())
        assertEquals(PathStatus.Success, path.status)
        assertEquals(2, path.accounts.size, "the duplicate is not a separate account")
        val original = path.input.accounts
        assertEquals(3, original.size)
        assertEquals(2_000_000uL, original[0].state.lamports)
        assertEquals(1_000_000uL, original[1].state.lamports)
        assertContentEquals(data0, original[0].state.data)
        assertContentEquals(data0, original[2].state.data)
        val (a, b) = path.accounts
        assertContentEquals(key0, a.key)
        assertContentEquals(PROGRAM_ID, a.owner)
        assertEquals(1_999_900uL, a.lamports)
        assertContentEquals(byteArrayOf(0xAB.toByte()) + data0.copyOfRange(1, 8), a.data)
        assertContentEquals(key1, b.key)
        assertContentEquals(ByteArray(32), b.owner)
        assertEquals(1_000_100uL, b.lamports)
        assertContentEquals(ByteArray(0), b.data)
    }

    // The runtime does not take the key back from the input: a key the program overwrote stays the original.
    @Test
    fun keyIsNotTakenBack() {
        val path = pathOf(program(store(0, Width.W64, at(1, 16), imm(0x5555555555555555uL))), input())
        assertEquals(PathStatus.Success, path.status)
        assertContentEquals(key0, path.accounts[0].key)
        assertContentEquals(key0, path.input.accounts.first().state.key)
    }

    // The same writes, then exit with r0 = 1: the runtime rolls them back, the accounts are the initial ones.
    @Test
    fun initialAfterFailure() {
        val path = pathOf(program(*transfer, assign(7, 0, imm(1uL))), input())
        assertEquals("Custom(1)", path.error)
        val (a, b) = path.accounts
        assertContentEquals(key0, a.key)
        assertEquals(2_000_000uL, a.lamports)
        assertContentEquals(data0, a.data)
        assertEquals(1_000_000uL, b.lamports)
    }

    @Test
    fun changingResultArraysDoesNotChangeReplayInput() {
        val success = pathOf(program(*transfer), input())
        val failure = pathOf(program(*transfer, assign(7, 0, imm(1uL))), input())
        for (path in listOf(success, failure)) {
            val result = path.accounts.first()
            result.key.fill(0)
            result.owner.fill(0)
            result.data.fill(0)
            val original = path.input.accounts.first().state
            assertContentEquals(key0, original.key)
            assertContentEquals(PROGRAM_ID, original.owner)
            assertContentEquals(data0, original.data)
        }
    }

    // A store by an address computed from instruction data (symbolic, constrained to the example's byte 3) lands in
    // the data like a constant one.
    @Test
    fun storeBySymbolicAddress() {
        val ir = program(
            load(0, 3, Width.W8, reg(2)),
            assign(1, 4, bin(BinOp.And, reg(3), imm(7uL))),
            store(2, Width.W8, bin(BinOp.Add, at(1, 96), reg(4)), Expr.Ext(ExtOp.Trunc, Width.W8, reg(3))),
        )
        val data = pathOf(ir, input(ix = byteArrayOf(3))).accounts[0].data
        assertContentEquals(data0.copyOf().also { it[3] = 3 }, data)
    }

    // Duplicate.of indexes entries, including earlier duplicates. The second full account is at index 2.
    @Test
    fun repeatedEntriesKeepTheirFlags() {
        val programId = PROGRAM_ID.copyOf()
        val owner = ByteArray(32) { 7 }
        val empty = BytesMode.Concrete(ByteArray(0))
        val a = account(key0, programId, 1_000_000uL, ByteArray(0))
        val b = InputEntry.Account(
            AccountSpec(
                Field.Concrete(key1),
                owner,
                Field.Concrete(ULong.MAX_VALUE),
                empty,
                isSigner = Field.Concrete(true),
                executable = true,
            ),
        )
        val entries = listOf(a, InputEntry.Duplicate(0), b, InputEntry.Duplicate(2))
        val path = pathOf(program(), InputSpec(programId, empty, entries))
        programId.fill(0)
        owner.fill(0)
        assertContentEquals(PROGRAM_ID, path.input.programId)
        assertContentEquals(ByteArray(0), path.input.instructionData)
        assertEquals(2, path.accounts.size)
        assertContentEquals(key0, path.accounts[0].key)
        assertContentEquals(key1, path.accounts[1].key)
        assertEquals(4, path.input.accounts.size)
        path.input.accounts.forEachIndexed { index, entry ->
            val second = index >= 2
            assertContentEquals(if (second) key1 else key0, entry.state.key)
            assertContentEquals(if (second) ByteArray(32) { 7 } else PROGRAM_ID, entry.state.owner)
            assertContentEquals(ByteArray(0), entry.state.data)
            assertEquals(if (second) ULong.MAX_VALUE else 1_000_000uL, entry.state.lamports)
            assertEquals(second, entry.state.executable)
            assertEquals(second, entry.isSigner)
            assertEquals(!second, entry.isWritable)
        }
    }

    // Exit with the original signer bit. Overwriting the flag and instruction data must not change the replay input.
    @Test
    fun symbolicInputMatchesRegistersAfterClose() {
        val spec = AccountSpec(Field.Symbolic, PROGRAM_ID, Field.Symbolic, BytesMode.Symbolic(1), Field.Symbolic)
        val input = InputSpec(PROGRAM_ID, BytesMode.Symbolic(1), listOf(InputEntry.Account(spec)))
        val ir = program(
            load(0, 0, Width.W8, at(1, 9)),
            load(1, 3, Width.W8, reg(2)),
            load(2, 4, Width.W8, at(1, 16)),
            load(3, 5, Width.W64, at(1, 80)),
            load(4, 6, Width.W8, at(1, 96)),
            store(5, Width.W8, at(1, 9), imm(1uL, Width.W8)),
            store(6, Width.W8, reg(2), imm(0xABuL, Width.W8)),
        )
        val paths = SbpfMachine(ir, input = input).use { it.results() }
        assertEquals(2, paths.size)
        assertEquals(setOf(null, "Custom(1)"), paths.map { it.error }.toSet())
        for (path in paths) {
            val entry = path.input.accounts.single()
            assertEquals(path.status == PathStatus.Failure, entry.isSigner)
            assertEquals(path.registers[3].toByte(), path.input.instructionData.single())
            assertEquals(path.registers[4].toByte(), entry.state.key.first())
            assertEquals(path.registers[5], entry.state.lamports)
            assertEquals(path.registers[6].toByte(), entry.state.data.single())
        }
    }
}
