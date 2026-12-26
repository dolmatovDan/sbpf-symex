package org.sbpf.symex.result

import io.ksmt.utils.asExpr
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.SbpfState
import org.sbpf.symex.machine.byteValue
import org.sbpf.symex.machine.memory.AccountField
import org.sbpf.symex.machine.memory.InputLayout
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.accountField
import org.sbpf.symex.machine.memory.initialInputByte
import org.sbpf.symex.machine.memory.inputByte
import org.sbpf.symex.machine.memory.inputValue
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
    // The original input evaluated in the same model as the registers and trace.
    val input: ConcreteInput,
    // The accounts after the run, like accounts in the runner's response: no duplicates, in the order of their first
    // entry; on Failure the accounts as they were, since the runtime rolls the changes back.
    val accounts: List<AccountResult> = emptyList(),
    val programLogs: List<String> = emptyList(),
)

// All values are materialized before the machine closes. Repeated entries share the same account and effective flags.
class ConcreteInput(
    val programId: ByteArray,
    val instructionData: ByteArray,
    val accounts: List<AccountInput>,
)

class AccountInput(val state: AccountResult, val isSigner: Boolean, val isWritable: Boolean)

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
        is SbpfResult.SyscallError -> Triple(PathStatus.Failure, "ProgramFailedToComplete", result.detail(this))
        is SbpfResult.Failed -> Triple(PathStatus.Failure, "ProgramFailedToComplete", result.fault.name)
        is SbpfResult.AccessViolation -> {
            val addr = valueOf(result.addr)
            val kind = if (result.store) "store" else "load"
            val detail = "AccessViolation: $kind of ${result.width} bytes at 0x${addr.toString(16)}"
            val name = if (result.width > Int.MAX_VALUE.toULong()) {
                "ProgramFailedToComplete"
            } else {
                memoryModel.layout.accessViolationName(addr, result.width.toInt(), result.store)
            }
            Triple(PathStatus.Failure, name, detail)
        }
        is SbpfResult.InstructionError -> Triple(PathStatus.Failure, result.name, result.name)
        is SbpfResult.Unsupported -> throw NotImplementedError(result.reason)
    }
    val input = concreteInput()
    val accounts = memoryModel.layout.input.layout.accounts.map { laid ->
        val initial = input.accounts[laid.entry].state
        if (status == PathStatus.Success) finalAccount(laid, initial) else initial.snapshot()
    }
    return PathResult(
        status,
        error,
        detail,
        registers,
        traceValues(),
        input,
        accounts,
        programLogs = programLogs.map { it.render(this) },
    )
}

// Even the instruction bytes can be overwritten in mem. Only input0 and the account field symbols keep their values.
private fun SbpfState.concreteInput(): ConcreteInput {
    val spec = memoryModel.layout.input
    val accounts = buildList<AccountInput> {
        for (entry in spec.layout.entries) {
            when (entry) {
                is InputLayout.AccountEntry -> add(initialAccount(entry))
                is InputLayout.DuplicateEntry -> add(get(entry.of))
            }
        }
    }
    return ConcreteInput(spec.programId.copyOf(), initialBytes(spec.layout.ixOffset, spec.ix.length), accounts)
}

private fun SbpfState.initialBytes(offset: Int, length: Int) =
    ByteArray(length) { byteValue(initialInputByte(offset + it)) }

private fun SbpfState.initialAccount(laid: InputLayout.AccountEntry): AccountInput {
    val keySymbol = accountField(laid.entry, AccountField.Key)
    val state = AccountResult(
        key = ByteArray(InputSpec.PUBKEY_SIZE) {
            byteValue(ctx.mkBvExtractExpr(8 * it + 7, 8 * it, keySymbol).asExpr(ctx.bv8Sort))
        },
        owner = laid.account.owner.copyOf(),
        lamports = valueOf(accountField(laid.entry, AccountField.Lamports)),
        data = initialBytes(laid.data, laid.dataLength),
        executable = laid.account.executable,
    )
    val signer = byteValue(accountField(laid.entry, AccountField.IsSigner).asExpr(ctx.bv8Sort))
    return AccountInput(state, signer == 1.toByte(), laid.account.isWritable)
}

// A rollback restores the original values, but clients may edit the result without changing the replay input.
private fun AccountResult.snapshot() = AccountResult(key.copyOf(), owner.copyOf(), lamports, data.copyOf(), executable)

// The runtime takes back only owner, lamports and data, never an overwritten key (serialization.rs:612-698).
// A run that changes the serialized data length does not end in success (RuntimeChecks).
private fun SbpfState.finalAccount(laid: InputLayout.AccountEntry, initial: AccountResult): AccountResult {
    fun bytes(offset: Int, length: Int) = ByteArray(length) { byteValue(inputByte(offset + it)) }
    return AccountResult(
        key = initial.key.copyOf(),
        owner = bytes(laid.owner, InputSpec.PUBKEY_SIZE),
        lamports = valueOf(inputValue(laid.lamports, 8)),
        data = bytes(laid.data, laid.dataLength),
        executable = initial.executable,
    )
}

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
