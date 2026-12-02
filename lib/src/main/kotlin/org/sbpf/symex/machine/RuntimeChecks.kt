package org.sbpf.symex.machine

import org.sbpf.symex.machine.memory.AccountField
import org.sbpf.symex.machine.memory.InputLayout
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.accountField
import org.sbpf.symex.machine.memory.decodeBase58
import org.sbpf.symex.machine.memory.inputByte
import org.sbpf.symex.machine.memory.inputValue
import org.sbpf.symex.machine.memory.memoryModel
import org.sbpf.symex.machine.memory.pubkeyValue
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UExpr
import java.math.BigInteger

// What the runtime checks after the program exits with r0 = 0, before it commits the accounts (memory-notes.md, 4):
// it reads lamports, data_len and owner back from the input region of each full entry
// (deserialize_parameters_for_abiv1, serialization.rs:612-698) and applies the rules of instruction_accounts.rs, then
// requires the lamports of the instruction to balance (transaction.rs:483-489); Mollusk then checks rent (rent.rs,
// rent_calculator.rs). Each rule is a fork: the side that breaks it ends with the error the runner reports, the
// original continues on the side that keeps it. Returns false when no path is left past the checks: the original took
// a breaking side.
fun SbpfStepScope.runtimeChecks(ctx: SbpfContext): Boolean {
    val input = calcOnState { memoryModel.layout.input }
    val accounts = input.layout.accounts.map { laid -> calcOnState { AccountState(this, laid, input.programId) } }
    for (account in accounts) {
        if (!account.deserializationChecks(this, ctx)) return false
    }
    with(ctx) {
        // The deltas fit 128 bits with room to spare: at most 255 accounts of at most 2^64 lamports.
        val delta = accounts.fold(mkBv(BigInteger.ZERO, mkBvSortWide()) as UExpr<UBvSort>) { sum, account ->
            mkBvAddExpr(sum, mkBvSubExpr(wide(account.lamportsAfter), wide(account.lamportsBefore)))
        }
        fork(mkEq(delta, mkBv(BigInteger.ZERO, mkBvSortWide())), "UnbalancedInstruction") ?: return false
        fork(mkAnd(accounts.map { it.rentOk(ctx) }), "InsufficientFundsForRent") ?: return false
    }
    return true
}

// One full input entry: the values before the run and what the program left in the input region.
private class AccountState(state: SbpfState, laid: InputLayout.AccountEntry, programId: ByteArray) {
    val entry = laid.entry
    val spec = laid.account
    val owned = spec.owner.contentEquals(programId)
    val writable = spec.isWritable
    val dataLength = laid.dataLength
    val key = state.accountField(entry, AccountField.Key)
    val lamportsBefore = state.accountField(entry, AccountField.Lamports)
    val lamportsAfter = state.inputValue(laid.lamports, 8)
    val dataLenAfter = state.inputValue(laid.dataLen, 8)
    val ownerBefore: UExpr<UBvSort> = state.ctx.pubkeyValue(spec.owner)
    val ownerAfter = state.inputValue(laid.owner, InputSpec.PUBKEY_SIZE)

    // Needed only for an account the program may reassign: reading the whole data on every exit would be wasted.
    val dataZero: UBoolExpr by lazy {
        with(state.ctx) {
            mkAnd(List(laid.dataLength) { mkEq(state.inputByte(laid.data + it), mkBv(0.toByte())) })
        }
    }

    // In the order of deserialization: lamports, data_len, then owner last, so that the changes before it happen on
    // behalf of the old owner.
    fun deserializationChecks(scope: SbpfStepScope, ctx: SbpfContext): Boolean = with(ctx) {
        // set_lamports (instruction_accounts.rs:120-143): a program may only take lamports from accounts it owns,
        // and may change no balance of a read-only account.
        if (!owned) {
            val notDecreased = mkNot(mkBvUnsignedLessExpr(lamportsAfter, lamportsBefore))
            scope.fork(notDecreased, "ExternalAccountLamportSpend") ?: return false
        }
        if (!writable) scope.fork(mkEq(lamportsAfter, lamportsBefore), "ReadonlyLamportChange") ?: return false
        // The new length may grow by at most MAX_PERMITTED_DATA_INCREASE and stay within 10 MiB
        // (serialization.rs:657-661).
        val before = dataLength.toLong()
        val tooLong = mkOr(
            mkBvUnsignedGreaterExpr(dataLenAfter, mkBv(before + InputLayout.MAX_PERMITTED_DATA_INCREASE, 64u)),
            mkBvUnsignedGreaterExpr(dataLenAfter, mkBv(MAX_PERMITTED_DATA_LENGTH, 64u)),
        )
        scope.fork(mkNot(tooLong), "InvalidRealloc") ?: return false
        // set_data_length -> can_data_be_changed (instruction_accounts.rs:338-357). A permitted change would resize the
        // data, which the machine does not model.
        val sameLength = mkEq(dataLenAfter, mkBv(before, 64u))
        val resize = when {
            !writable -> SbpfResult.InstructionError("ReadonlyDataModified")
            !owned -> SbpfResult.InstructionError("ExternalAccountDataModified")
            else -> SbpfResult.Unsupported("data_len of entry $entry changed: resizing data is not supported yet")
        }
        scope.check(sameLength) { result = resize } ?: return false
        // set_owner (instruction_accounts.rs:91-111): only the owner of a writable account with zeroed data.
        val sameOwner = mkEq(ownerAfter, ownerBefore)
        val ownerOk = if (owned && writable) mkOr(sameOwner, dataZero) else sameOwner
        scope.fork(ownerOk, "ModifiedProgramId") ?: return false
        true
    }

    // Mollusk's rent check with relax_post_exec_min_balance_check (all_enabled): the account is fine with no
    // lamports, at or above the rent-exempt minimum, or, if it had lamports before and kept its owner and length, with
    // no fewer lamports than before. The length cannot have changed here: the checks above end those paths.
    fun rentOk(ctx: SbpfContext): UBoolExpr = with(ctx) {
        val zero = mkBv(0L, 64u)
        val minimum = mkBv((ACCOUNT_STORAGE_OVERHEAD + dataLength) * LAMPORTS_PER_BYTE_FOR_EXEMPTION, 64u)
        mkOr(
            mkEq(key, pubkeyValue(INCINERATOR)),
            mkEq(lamportsAfter, zero),
            mkBvUnsignedGreaterOrEqualExpr(lamportsAfter, minimum),
            mkAnd(
                mkNot(mkEq(lamportsBefore, zero)),
                mkEq(ownerAfter, ownerBefore),
                mkBvUnsignedGreaterOrEqualExpr(lamportsAfter, lamportsBefore),
            ),
        )
    }
}

private fun SbpfStepScope.fork(ok: UBoolExpr, error: String): Unit? =
    check(ok) { result = SbpfResult.InstructionError(error) }

// A fork whose breaking side ends the path; a condition that folded to true is no fork at all, so a rule that cannot
// break (no accounts, nothing changed) costs no solver query.
fun SbpfStepScope.check(ok: UBoolExpr, onBroken: SbpfState.() -> Unit): Unit? =
    if (ok == ok.ctx.trueExpr) Unit else fork(ok, blockOnFalseState = onBroken)

private fun SbpfContext.mkBvSortWide() = mkBvSort(128u)

private fun SbpfContext.wide(x: UExpr<UBvSort>): UExpr<UBvSort> = mkBvZeroExtensionExpr(64, x)

// solana-system-interface: the largest account data.
private const val MAX_PERMITTED_DATA_LENGTH = 10L * 1024 * 1024

// Rent::default (solana-rent): minimum_balance(len) = (128 + len) * lamports_per_byte_year * exemption_threshold,
// 3480 * 2 = 6960 lamports per byte.
private const val ACCOUNT_STORAGE_OVERHEAD = 128L
private const val LAMPORTS_PER_BYTE_FOR_EXEMPTION = 6960L

// solana_sdk_ids::incinerator: exempt from the rent check.
private val INCINERATOR = decodeBase58("1nc1nerator11111111111111111111111111111111")
