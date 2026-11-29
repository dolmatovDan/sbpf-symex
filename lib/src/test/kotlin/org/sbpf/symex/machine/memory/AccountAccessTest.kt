package org.sbpf.symex.machine.memory

import org.sbpf.symex.ir.BinOp
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.ExtOp
import org.sbpf.symex.ir.Stmt
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.PROGRAM_ID
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.assign
import org.sbpf.symex.machine.at
import org.sbpf.symex.machine.bin
import org.sbpf.symex.machine.imm
import org.sbpf.symex.machine.load
import org.sbpf.symex.machine.pathOf
import org.sbpf.symex.machine.program
import org.sbpf.symex.machine.reg
import org.sbpf.symex.machine.store
import org.sbpf.symex.result.PathStatus
import org.sbpf.symex.result.toPathResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

// Access to an account's data and the names the runtime gives to violations there (memory-notes.md, 3.3): one account
// at entry 0 with 8 bytes of data at r1 + 96, its realloc spare from r1 + 104. Against the runner these names are
// checked by DiffTest on sbpf-ir's asm-accounts and asm-errors examples.
class AccountAccessTest {
    private fun input(writable: Boolean, owned: Boolean, ix: BytesMode = BytesMode.Concrete(ByteArray(0))) = InputSpec(
        PROGRAM_ID,
        ix,
        listOf(
            InputEntry.Account(
                AccountSpec(
                    key = Field.Symbolic,
                    owner = if (owned) PROGRAM_ID else ByteArray(32),
                    lamports = Field.Symbolic,
                    data = BytesMode.Symbolic(8),
                    isWritable = writable,
                ),
            ),
        ),
    )

    private fun errorOf(writable: Boolean, owned: Boolean, vararg statements: Stmt): String? =
        pathOf(program(*statements), input(writable, owned)).error

    private val storeData = store(0, Width.W8, at(1, 96), imm(1uL, Width.W8))
    private val loadPastData = load(0, 3, Width.W8, at(1, 104))
    private val storeIntoSpare = store(0, Width.W8, at(1, 104), imm(1uL, Width.W8))

    @Test
    fun storeIntoData() {
        assertEquals(null, errorOf(writable = true, owned = true, storeData))
        assertEquals("ReadonlyDataModified", errorOf(writable = false, owned = true, storeData))
        assertEquals("ReadonlyDataModified", errorOf(writable = false, owned = false, storeData), "is_writable first")
        assertEquals("ExternalAccountDataModified", errorOf(writable = true, owned = false, storeData))
    }

    @Test
    fun loadPastData() {
        assertEquals("AccountDataTooSmall", errorOf(writable = false, owned = true, loadPastData))
        assertEquals("AccountDataTooSmall", errorOf(writable = true, owned = false, loadPastData))
        assertEquals("InvalidRealloc", errorOf(writable = true, owned = true, loadPastData))
        val crossing = load(0, 3, Width.W64, at(1, 100))
        assertEquals("AccountDataTooSmall", errorOf(writable = false, owned = true, crossing), "crossing the data end")
    }

    // An access that starts in an account's address space but ends past it is not renamed either: a load of 8 bytes
    // at the last 4 bytes of the spare (spare 104 .. 10344, then rent_epoch).
    @Test
    fun accessCrossingTheSpaceEnd() {
        val crossing = load(0, 3, Width.W64, at(1, 104 + 10236))
        assertEquals("ProgramFailedToComplete", errorOf(writable = false, owned = true, crossing))
    }

    // Outside the accounts' data the runtime does not rename the error.
    @Test
    fun accessElsewhere() {
        val path = pathOf(program(load(0, 3, Width.W8, imm(0x500000000uL))), input(writable = true, owned = true))
        assertEquals(PathStatus.Failure, path.status)
        assertEquals("ProgramFailedToComplete", path.error)
        assertEquals("AccessViolation: load of 1 bytes at 0x500000000", path.detail)
    }

    // A store into the spare of an account whose data the program may change grows the data at the runtime; the
    // machine does not model that and says so.
    @Test
    fun storeIntoSpareIsNotSupported() {
        assertFailsWith<NotImplementedError> { errorOf(writable = true, owned = true, storeIntoSpare) }
        SbpfMachine(program(storeIntoSpare), input = input(writable = true, owned = true)).use { machine ->
            assertTrue(machine.analyze().single().result is SbpfResult.Unsupported, "a path of its own, not a crash")
        }
        assertEquals("ReadonlyDataModified", errorOf(writable = false, owned = true, storeIntoSpare))
    }

    // Symbolic offset 0..15 into the data of a writable foreign account (the program may not change it): inside the
    // data the load succeeds, past it the violation is named after the account.
    @Test
    fun symbolicLoadPastData() {
        val ir = program(
            load(0, 3, Width.W8, reg(2)),
            assign(1, 4, bin(BinOp.And, reg(3), imm(15uL))),
            load(2, 5, Width.W8, bin(BinOp.Add, at(1, 96), reg(4))),
        )
        SbpfMachine(ir, input = input(writable = true, owned = false, ix = BytesMode.Symbolic(1))).use { machine ->
            val states = machine.analyze()
            assertEquals(2, states.size)
            val violation = states.single { it.result is SbpfResult.AccessViolation }
            assertEquals("AccountDataTooSmall", violation.toPathResult().error)
        }
    }

    // A symbolic address that is either in a read-only account's data (k = 0) or far past the input (k >= 1): the
    // runtime names these violations differently, so they are two paths, one name each.
    @Test
    fun symbolicViolationsAreSplitByName() {
        val ir = program(
            load(0, 3, Width.W8, reg(2)),
            assign(1, 4, bin(BinOp.Mul, reg(3), imm(0x1000000uL))),
            store(2, Width.W8, bin(BinOp.Add, at(1, 96), reg(4)), imm(1uL, Width.W8)),
        )
        SbpfMachine(ir, input = input(writable = false, owned = true, ix = BytesMode.Symbolic(1))).use { machine ->
            val errors = machine.analyze().map { it.toPathResult().error }
            assertEquals(listOf("ProgramFailedToComplete", "ReadonlyDataModified"), errors.sortedBy { it })
        }
    }

    // Three accounts with 8 bytes of data each (entries of 10344 bytes): read-only, writable foreign, read-only. A
    // store at the data of entry k = ix[0] & 3 (k = 3 is past the input) is a violation everywhere; the two read-only
    // accounts share a name and a path, the others get one each.
    @Test
    fun violationClassesAreGroupedByName() {
        fun account(writable: Boolean, owned: Boolean) = InputEntry.Account(
            AccountSpec(
                key = Field.Symbolic,
                owner = if (owned) PROGRAM_ID else ByteArray(32),
                lamports = Field.Symbolic,
                data = BytesMode.Symbolic(8),
                isWritable = writable,
            ),
        )
        val input = InputSpec(
            PROGRAM_ID,
            BytesMode.Symbolic(1),
            listOf(account(false, true), account(true, false), account(false, true)),
        )
        val ir = program(
            load(0, 3, Width.W8, reg(2)),
            assign(1, 4, bin(BinOp.And, reg(3), imm(3uL))),
            assign(2, 4, bin(BinOp.Mul, reg(4), imm(10344uL))),
            store(3, Width.W8, bin(BinOp.Add, at(1, 96), reg(4)), imm(1uL, Width.W8)),
        )
        SbpfMachine(ir, input = input).use { machine ->
            val errors = machine.analyze().map { it.toPathResult().error }
            val expected = listOf("ExternalAccountDataModified", "ProgramFailedToComplete", "ReadonlyDataModified")
            assertEquals(expected, errors.sortedBy { it })
        }
    }

    // Symbolic offset 0..15 for a store into data the program may change: past the data it would grow it, which is a
    // path of its own (Unsupported), not an access violation.
    @Test
    fun symbolicStoreIntoSpare() {
        val ir = program(
            load(0, 3, Width.W8, reg(2)),
            assign(1, 4, bin(BinOp.And, reg(3), imm(15uL))),
            store(2, Width.W8, bin(BinOp.Add, at(1, 96), reg(4)), Expr.Ext(ExtOp.Trunc, Width.W8, reg(3))),
        )
        SbpfMachine(ir, input = input(writable = true, owned = true, ix = BytesMode.Symbolic(1))).use { machine ->
            val results = machine.analyze().map { it.result }
            assertEquals(2, results.size)
            assertTrue(results.any { it == SbpfResult.Exited })
            assertTrue(results.any { it is SbpfResult.Unsupported })
        }
    }
}
