package org.sbpf.symex.result

import io.ksmt.utils.asExpr
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.SbpfState
import org.sbpf.symex.machine.byteValue
import org.sbpf.symex.machine.memory.AccountField
import org.sbpf.symex.machine.memory.InputEntry
import org.sbpf.symex.machine.memory.InputLayout
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.accountField
import org.sbpf.symex.machine.memory.initialInputByte
import org.sbpf.symex.machine.memory.inputByte
import org.sbpf.symex.machine.memory.memoryModel
import org.sbpf.symex.machine.registers
import org.sbpf.symex.machine.traceValues
import org.sbpf.symex.machine.valueOf

// Values match status in the runner's response: tests parse its JSON directly into this enum.
@Serializable
enum class PathStatus {
    @SerialName("success") Success,
    @SerialName("failure") Failure,
}

// Outcome of a finished path in runner terms (sbpf-ir/docs/runner.md): compared against Mollusk's response.
class PathResult(
    val status: PathStatus,
    // On Failure: the instruction error as the runner names it (the Debug form of InstructionError).
    val error: String?,
    // On Failure: what happened inside the machine (the IR fault, the access, the exit code), for tests and messages.
    val detail: String?,
    // r0–r10 at the end of the path.
    val registers: List<ULong>,
    // r0–r10 and pc before each instruction; empty if the trace was not recorded.
    val trace: List<List<ULong>>,
    // The accounts after the run, like accounts in the runner's response: no duplicates, in the order of their first
    // entry; on Failure the accounts as they were, since the runtime rolls the changes back.
    val accounts: List<AccountResult> = emptyList(),
)

// An account in runner terms: key and owner as 32 bytes, lamports, data, executable.
class AccountResult(
    val key: ByteArray,
    val owner: ByteArray,
    val lamports: ULong,
    val data: ByteArray,
    val executable: Boolean,
)

// Errors are named the way the runtime reports them: a VM error is ProgramFailedToComplete, except an access to an
// account's data, which the runtime names after the account (vm.rs:393-440); a nonzero r0 is decoded like
// InstructionError::from(u64).
fun SbpfState.toPathResult(): PathResult {
    val registers = registers()
    val (status, error, detail) = when (val result = requireNotNull(result) { "path is not finished" }) {
        SbpfResult.Exited -> Triple(PathStatus.Success, null, null)
        SbpfResult.ErrorCode -> {
            val code = registers[0]
            Triple(PathStatus.Failure, exitCodeError(code), "exit with r0 = 0x${code.toString(16)}")
        }
        is SbpfResult.Failed -> Triple(PathStatus.Failure, "ProgramFailedToComplete", result.fault.name)
        is SbpfResult.AccessViolation -> {
            val addr = valueOf(result.addr)
            val kind = if (result.store) "store" else "load"
            val detail = "AccessViolation: $kind of ${result.width} bytes at 0x${addr.toString(16)}"
            val name = memoryModel.layout.accessViolationName(addr, result.width, result.store)
            Triple(PathStatus.Failure, name, detail)
        }
        is SbpfResult.InstructionError -> Triple(PathStatus.Failure, result.name, result.name)
        is SbpfResult.Unsupported -> throw NotImplementedError(result.reason)
    }
    return PathResult(status, error, detail, registers, traceValues(), accounts(after = status == PathStatus.Success))
}

// The full input entries. After a successful run owner, lamports and data are read back from the input region in mem,
// where the program wrote them directly; before it (a failed run is rolled back) they come from the input symbols.
// The key is never taken back: the runtime reads only lamports, data_len and owner (serialization.rs:612-698), so a
// key the program overwrote stays the original. Values come from the path's model. The data length is the one
// serialized: a run that changes it does not end in success (RuntimeChecks).
private fun SbpfState.accounts(after: Boolean): List<AccountResult> {
    val input = memoryModel.layout.input
    return input.layout.entries.mapIndexedNotNull { index, laid ->
        if (laid !is InputLayout.AccountEntry) return@mapIndexedNotNull null
        val spec = (input.entries[index] as InputEntry.Account).spec
        val keySymbol = accountField(index, AccountField.Key)
        val key = ByteArray(InputSpec.PUBKEY_SIZE) {
            byteValue(ctx.mkBvExtractExpr(8 * it + 7, 8 * it, keySymbol).asExpr(ctx.bv8Sort))
        }
        fun bytes(offset: Int, length: Int) = ByteArray(length) { byteValue(inputByte(offset + it)) }
        if (after) {
            AccountResult(
                key = key,
                owner = bytes(laid.owner, InputSpec.PUBKEY_SIZE),
                lamports = littleEndian(bytes(laid.lamports, 8)),
                data = bytes(laid.data, laid.dataLength),
                executable = spec.executable,
            )
        } else {
            AccountResult(
                key = key,
                owner = spec.owner,
                lamports = valueOf(accountField(index, AccountField.Lamports)),
                data = ByteArray(laid.dataLength) { byteValue(initialInputByte(laid.data + it)) },
                executable = spec.executable,
            )
        }
    }
}

private fun littleEndian(bytes: ByteArray): ULong =
    bytes.foldIndexed(0uL) { i, acc, byte -> acc or ((byte.toULong() and 0xFFuL) shl (8 * i)) }

// InstructionError::from(u64) (solana-instruction-error 2.5.0): builtin errors are their number shifted left by 32
// (solana-program-error 3.0.1), a value with the upper 32 bits clear is Custom, anything else InvalidError.
internal fun exitCodeError(code: ULong): String {
    val builtin = code shr 32
    if (code and 0xFFFFFFFFuL == 0uL && builtin in 1uL..BUILTIN_ERRORS.size.toULong()) {
        return BUILTIN_ERRORS[(builtin - 1uL).toInt()]
    }
    return if (builtin == 0uL) "Custom($code)" else "InvalidError"
}

// In the order of their numbers, starting from 1 (CUSTOM_ZERO is Custom(0)).
private val BUILTIN_ERRORS = listOf(
    "Custom(0)",
    "InvalidArgument",
    "InvalidInstructionData",
    "InvalidAccountData",
    "AccountDataTooSmall",
    "InsufficientFunds",
    "IncorrectProgramId",
    "MissingRequiredSignature",
    "AccountAlreadyInitialized",
    "UninitializedAccount",
    "NotEnoughAccountKeys",
    "AccountBorrowFailed",
    "MaxSeedLengthExceeded",
    "InvalidSeeds",
    "BorshIoError",
    "AccountNotRentExempt",
    "UnsupportedSysvar",
    "IllegalOwner",
    "MaxAccountsDataAllocationsExceeded",
    "InvalidRealloc",
    "MaxInstructionTraceLengthExceeded",
    "BuiltinProgramsMustConsumeComputeUnits",
    "InvalidAccountOwner",
    "ArithmeticOverflow",
    "Immutable",
    "IncorrectAuthority",
)
