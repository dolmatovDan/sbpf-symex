package org.sbpf.symex.machine

import io.ksmt.expr.KBitVec64Value
import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Stmt
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.AccountField
import org.sbpf.symex.machine.memory.AccountSpec
import org.sbpf.symex.machine.memory.BytesMode
import org.sbpf.symex.machine.memory.Field
import org.sbpf.symex.machine.memory.InputEntry
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.accountField
import org.sbpf.symex.machine.memory.decodeBase58
import org.sbpf.symex.machine.memory.inputValue
import org.sbpf.symex.result.PathStatus
import org.sbpf.symex.result.toPathResult
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// The runtime's checks after exit (memory-notes.md, 4): one rule per test, each broken by a program that writes the
// input region directly. Account 0 is at r1 + 8 (owner 48, lamports 80, data_len 88, data 96); with 8 bytes of data
// account 1 follows at r1 + 10352 (lamports 10424). Against the runner these errors are checked by DiffTest on
// sbpf-ir's asm-accounts examples.
class RuntimeChecksTest {
    private val other = ByteArray(32) { 0x77 }

    private fun account(
        key: Int,
        lamports: Field<ULong> = Field.Concrete(2_000_000uL),
        data: ByteArray = ByteArray(8),
        writable: Boolean = true,
        owned: Boolean = true,
        keyBytes: ByteArray = ByteArray(32) { key.toByte() },
    ) = InputEntry.Account(
        AccountSpec(
            Field.Concrete(keyBytes),
            if (owned) PROGRAM_ID else other,
            lamports,
            BytesMode.Concrete(data),
            isWritable = writable,
        ),
    )

    private fun inputOf(vararg entries: InputEntry, ix: BytesMode = BytesMode.Concrete(ByteArray(0))) =
        InputSpec(PROGRAM_ID, ix, entries.toList())

    // lamports at offset += delta (modulo 2^64).
    private fun addLamports(pc: Int, offset: Long, delta: Long) = arrayOf<Stmt>(
        load(pc, 3, Width.W64, at(1, offset)),
        assign(pc + 1, 3, bin(BinOp.Add, reg(3), imm(delta.toULong()))),
        store(pc + 2, Width.W64, at(1, offset), reg(3)),
    )

    private fun errorOf(input: InputSpec, vararg statements: Stmt): String? = pathOf(program(*statements), input).error

    @Test
    fun onlyRootExitChecksBalance() = listOf(0, 3).forEach { version ->
        val input = inputOf(account(1), account(2))
        fun transfer(credit: Long) = module(
            function(
                "entrypoint",
                block(0, exit = Exit.Call(0, target = 5, next = 1)),
                block(1, *addLamports(1, 10424, credit), exit = Exit.Return(4)),
            ),
            function("debit", block(5, *addLamports(5, 80, -100), exit = Exit.Return(8))),
            sbpfVersion = version,
        )
        val path = pathOf(transfer(100), input)
        assertEquals(PathStatus.Success, path.status)
        assertEquals(listOf(1_999_900uL, 2_000_100uL), path.accounts.map { it.lamports })
        assertEquals("UnbalancedInstruction", pathOf(transfer(99), input).error)
    }

    @Test
    fun balancedTransfer() {
        val ir = program(*addLamports(0, 80, -100), *addLamports(3, 10424, 100))
        val path = pathOf(ir, inputOf(account(1), account(2)))
        assertEquals(PathStatus.Success, path.status)
        assertEquals(listOf(1_999_900uL, 2_000_100uL), path.accounts.map { it.lamports })
    }

    @Test
    fun readonlyLamportChange() {
        assertEquals("ReadonlyLamportChange", errorOf(inputOf(account(1, writable = false)), *addLamports(0, 80, 1)))
    }

    // A program may not take lamports from an account it does not own; this is checked before is_writable.
    @Test
    fun externalAccountLamportSpend() {
        val foreign = inputOf(account(1, owned = false))
        assertEquals("ExternalAccountLamportSpend", errorOf(foreign, *addLamports(0, 80, -1)))
        val readOnly = inputOf(account(1, owned = false, writable = false))
        assertEquals("ExternalAccountLamportSpend", errorOf(readOnly, *addLamports(0, 80, -1)))
        // Crediting a foreign writable account is allowed (and here unbalanced).
        assertEquals("UnbalancedInstruction", errorOf(foreign, *addLamports(0, 80, 1)))
    }

    @Test
    fun unbalanced() {
        assertEquals("UnbalancedInstruction", errorOf(inputOf(account(1)), *addLamports(0, 80, 1)))
    }

    @Test
    fun dataLength() {
        fun setLength(length: ULong) = store(0, Width.W64, at(1, 88), imm(length))
        assertEquals("InvalidRealloc", errorOf(inputOf(account(1)), setLength(8uL + 10241uL)))
        val readOnly = inputOf(account(1, writable = false))
        assertEquals("InvalidRealloc", errorOf(readOnly, setLength(8uL + 10241uL)), "the limit is checked first")
        assertEquals("ReadonlyDataModified", errorOf(readOnly, setLength(4uL)))
        assertEquals("ExternalAccountDataModified", errorOf(inputOf(account(1, owned = false)), setLength(4uL)))
        // A permitted change resizes the data: not modeled.
        assertFailsWith<NotImplementedError> { errorOf(inputOf(account(1)), setLength(16uL)) }
    }

    // The owner of a writable account the program owns may change if its data is zeroed.
    @Test
    fun owner() {
        val newOwner = (0 until 4).flatMap { word ->
            listOf(
                assign(2 * word, 3, imm(0x7777777777777777uL)),
                store(2 * word + 1, Width.W64, at(1, 48L + 8 * word), reg(3)),
            )
        }.toTypedArray()
        val path = pathOf(program(*newOwner), inputOf(account(1)))
        assertEquals(PathStatus.Success, path.status)
        assertContentEquals(other, path.accounts.single().owner)
        assertEquals("ModifiedProgramId", errorOf(inputOf(account(1, data = ByteArray(8) { 1 })), *newOwner))
        // Below the rent-exempt minimum, the relaxed rent rule holds only for an unchanged owner.
        val poor = inputOf(account(1, lamports = Field.Concrete(500_000uL)))
        assertEquals(null, errorOf(poor, assign(0, 3, imm(0uL))), "the same account, owner untouched")
        assertEquals("InsufficientFundsForRent", errorOf(poor, *newOwner))
        assertEquals("ModifiedProgramId", errorOf(inputOf(account(1, writable = false)), *newOwner))
        val ownerByte = store(0, Width.W8, at(1, 48), imm(1uL, Width.W8))
        assertEquals("ModifiedProgramId", errorOf(inputOf(account(1, owned = false)), ownerByte))
    }

    // Rent-exempt minimum for 8 bytes of data: (128 + 8) * 6960 = 946 560.
    @Test
    fun rent() {
        fun transfer(amount: Long) = arrayOf(*addLamports(0, 80, -amount), *addLamports(3, 10424, amount))
        val poor = inputOf(account(1, lamports = Field.Concrete(1_000_000uL)), account(2))
        assertEquals("InsufficientFundsForRent", errorOf(poor, *transfer(100_000)), "below the minimum, fewer")
        assertEquals(null, errorOf(poor, *transfer(1_000_000)), "drained to 0")
        val empty = inputOf(account(1), account(2, lamports = Field.Concrete(0uL)))
        assertEquals("InsufficientFundsForRent", errorOf(empty, *transfer(100)), "an empty account gets too little")
        // The incinerator is exempt from the check: the same transfer into it passes.
        val incinerator = decodeBase58("1nc1nerator11111111111111111111111111111111")
        val burn = inputOf(account(1), account(2, lamports = Field.Concrete(0uL), keyBytes = incinerator))
        assertEquals(null, errorOf(burn, *transfer(100)), "into the incinerator")
        val below = inputOf(account(1), account(2, lamports = Field.Concrete(500_000uL)))
        assertEquals(null, errorOf(below, *transfer(100)), "below the minimum before, more after")
    }

    // Symbolic lamports of a foreign writable account, decreased by a symbolic byte k: k = 0 passes, a real decrease
    // is a spend, and a wrap-around (k > lamports) is an increase that leaves the instruction unbalanced. Each outcome
    // has a model where its rule really is broken.
    @Test
    fun symbolicLamports() {
        val ir = program(
            load(0, 4, Width.W8, reg(2)),
            load(1, 3, Width.W64, at(1, 80)),
            assign(2, 3, bin(BinOp.Sub, reg(3), reg(4))),
            store(3, Width.W64, at(1, 80), reg(3)),
        )
        val input = inputOf(account(1, lamports = Field.Symbolic, owned = false), ix = BytesMode.Symbolic(1))
        SbpfMachine(ir, input = input).use { machine ->
            val states = machine.analyze()
            assertEquals(3, states.size)
            val outcomes = states.associateBy { it.toPathResult().error }
            assertEquals(setOf(null, "ExternalAccountLamportSpend", "UnbalancedInstruction"), outcomes.keys)
            fun lamports(state: SbpfState, after: Boolean): ULong {
                val expr = if (after) state.inputValue(80, 8) else state.accountField(0, AccountField.Lamports)
                return (state.models.single().eval(expr) as KBitVec64Value).longValue.toULong()
            }
            val spend = outcomes.getValue("ExternalAccountLamportSpend")
            assertTrue(lamports(spend, after = true) < lamports(spend, after = false))
            val unbalanced = outcomes.getValue("UnbalancedInstruction")
            assertTrue(lamports(unbalanced, after = true) > lamports(unbalanced, after = false))
        }
    }
}
