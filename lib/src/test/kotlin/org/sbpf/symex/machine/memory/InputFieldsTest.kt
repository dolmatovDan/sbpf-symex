package org.sbpf.symex.machine.memory

import io.ksmt.expr.KBitVec64Value
import org.sbpf.symex.ir.CmpOp
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.PROGRAM_ID
import org.sbpf.symex.machine.SbpfMachine
import org.sbpf.symex.machine.SbpfState
import org.sbpf.symex.machine.SbpfType
import org.sbpf.symex.machine.assign
import org.sbpf.symex.machine.at
import org.sbpf.symex.machine.block
import org.sbpf.symex.machine.function
import org.sbpf.symex.machine.imm
import org.sbpf.symex.machine.load
import org.sbpf.symex.machine.module
import org.sbpf.symex.machine.pathOf
import org.sbpf.symex.machine.program
import org.sbpf.symex.machine.reg
import org.usvm.UBvSort
import org.usvm.UExpr
import org.usvm.solver.UUnsatResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

// Accounts in the input region: the fields is_signer, key and lamports are input symbols written into mem byte by
// byte, the data comes from input0, the rest is layout. One account with 16 bytes of data at entry 0: flags at
// r1 + 8 (is_signer at 9), key 16, owner 48, lamports 80, data_len 88, data 96.
class InputFieldsTest {
    private fun account(
        key: Field<ByteArray> = Field.Symbolic,
        lamports: Field<ULong> = Field.Symbolic,
        data: BytesMode = BytesMode.Symbolic(16),
        isSigner: Field<Boolean> = Field.Symbolic,
    ) = InputEntry.Account(AccountSpec(key, ByteArray(32), lamports, data, isSigner))

    private fun inputWith(vararg entries: InputEntry) =
        InputSpec(PROGRAM_ID, BytesMode.Concrete(ByteArray(0)), entries.toList())

    private fun SbpfState.register(index: Int): UExpr<UBvSort> = memory.stack.readRegister(index, ctx.bv64Sort)

    // A 64-bit load of lamports folds back into the field symbol itself, not a concat of 8 byte reads.
    @Test
    fun lamportsLoadIsTheSymbol() {
        val ir = program(load(0, 3, Width.W64, at(1, 80)))
        SbpfMachine(ir, input = inputWith(account())).use { machine ->
            val state = machine.analyze().single()
            assertSame(state.accountField(0, AccountField.Lamports), state.register(3))
        }
    }

    // The first word of the key is the low 64 bits of the key symbol: the byte at the lowest address is the least
    // significant.
    @Test
    fun keyWordIsAnExtractOfTheSymbol() {
        val ir = program(load(0, 3, Width.W64, at(1, 16)))
        SbpfMachine(ir, input = inputWith(account())).use { machine ->
            val state = machine.analyze().single()
            val key = state.accountField(0, AccountField.Key)
            assertEquals(state.ctx.mkBvExtractExpr(63, 0, key), state.register(3))
        }
    }

    // Layout bytes are constants: data_len reads as a value without the solver, so the addresses a program computes
    // from it while parsing the input stay constant.
    @Test
    fun dataLenIsAConstant() {
        val ir = program(load(0, 3, Width.W64, at(1, 88)))
        SbpfMachine(ir, input = inputWith(account())).use { machine ->
            val value = machine.analyze().single().register(3)
            assertIs<KBitVec64Value>(value)
            assertEquals(16L, value.longValue)
        }
    }

    // Concrete fields and data constrain the symbols: the model gives the example's values.
    @Test
    fun concreteFieldsAndData() {
        val key = ByteArray(32) { (0x40 + it).toByte() }
        val data = ByteArray(16) { (0x10 + it).toByte() }
        val concrete =
            account(Field.Concrete(key), Field.Concrete(1_234_567uL), BytesMode.Concrete(data), Field.Concrete(true))
        val path = pathOf(
            program(
                load(0, 3, Width.W64, at(1, 80)),
                load(1, 4, Width.W64, at(1, 16)),
                load(2, 5, Width.W64, at(1, 96)),
                load(3, 6, Width.W8, at(1, 9)),
                load(4, 7, Width.W8, at(1, 111)),
            ),
            inputWith(concrete),
        )
        assertEquals(1_234_567uL, path.registers[3])
        assertEquals(0x4746454443424140uL, path.registers[4])
        assertEquals(0x1716151413121110uL, path.registers[5])
        assertEquals(1uL, path.registers[6])
        assertEquals(0x1FuL, path.registers[7], "the last data byte")
    }

    // Symbolic lamports: a branch on them gives both paths.
    @Test
    fun branchOnSymbolicLamports() {
        val ir = branchOn(Width.W64, 80, CmpOp.Ugt, 100uL)
        SbpfMachine(ir, input = inputWith(account())).use { machine ->
            assertEquals(2, machine.analyze().size)
        }
    }

    // is_signer is 0 or 1, as the serializer writes it: is_signer == 2 has no path.
    @Test
    fun isSignerIsABit() {
        val ir = branchOn(Width.W8, 9, CmpOp.Eq, 2uL)
        SbpfMachine(ir, input = inputWith(account())).use { machine ->
            val states = machine.analyze()
            assertEquals(1, states.size)
            assertEquals(0uL, pathOf(ir, inputWith(account(isSigner = Field.Concrete(false)))).registers[4])
        }
    }

    // Two full entries are two accounts: their keys differ on every path, otherwise the second would be a duplicate.
    @Test
    fun keysOfDistinctAccountsDiffer() {
        val ir = program(assign(0, 3, imm(0uL)))
        SbpfMachine(ir, input = inputWith(account(), account())).use { machine ->
            val state = machine.analyze().single()
            val copy = state.clone()
            copy.pathConstraints += state.ctx.mkEq(
                state.accountField(0, AccountField.Key),
                state.accountField(1, AccountField.Key),
            )
            assertIs<UUnsatResult<*>>(state.ctx.solver<SbpfType>().check(copy.pathConstraints))
        }
    }

    // A duplicate entry has no symbols of its own: its 8 bytes are the index of the original, then zeros, and its
    // account pointer is the original's. Two accounts without data (at r1 + 8 and r1 + 10344) and a duplicate of the
    // second (at r1 + 20680, the input ends with three pointers).
    @Test
    fun duplicateOfTheSecondAccount() {
        val input = inputWith(
            account(data = BytesMode.Symbolic(0)),
            account(data = BytesMode.Symbolic(0)),
            InputEntry.Duplicate(1),
        )
        val pointers = input.layout.pointersOffset.toLong()
        val ir = program(load(0, 3, Width.W64, at(1, 20680)), load(1, 4, Width.W64, at(1, pointers + 16)))
        SbpfMachine(ir, input = input).use { machine ->
            val state = machine.analyze().single()
            assertTrue(state.memoryModel.accounts[2] == null)
            assertEquals(1L, (state.register(3) as KBitVec64Value).longValue, "index of the original, then zeros")
            val original = MM_INPUT_START + 10344uL
            assertEquals(original.toLong(), (state.register(4) as KBitVec64Value).longValue, "the original's pointer")
        }
    }

    // r4 = 1 if `width` bits at r1 + offset `op` value, else 0.
    private fun branchOn(width: Width, offset: Long, op: CmpOp, value: ULong) = module(
        function(
            "entrypoint",
            block(
                0,
                load(0, 3, width, at(1, offset)),
                assign(1, 4, imm(0uL)),
                exit = Exit.Branch(2, Expr.Cmp(op, reg(3), imm(value)), thenTarget = 3, elseTarget = 4),
            ),
            block(3, assign(3, 4, imm(1uL)), exit = Exit.Next(target = 4)),
            block(4, exit = Exit.Return(4)),
        ),
    )
}
