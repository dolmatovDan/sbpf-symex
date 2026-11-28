package org.sbpf.symex.result

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.SbpfState
import org.sbpf.symex.machine.memory.InputEntry
import org.sbpf.symex.machine.memory.InputLayout
import org.sbpf.symex.machine.memory.MM_INPUT_START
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
        is SbpfResult.Failed -> Triple(PathStatus.Failure, PROGRAM_FAILED, result.fault.name)
        is SbpfResult.AccessViolation -> {
            val addr = valueOf(result.addr)
            val kind = if (result.store) "store" else "load"
            val detail = "AccessViolation: $kind of ${result.width} bytes at 0x${addr.toString(16)}"
            Triple(PathStatus.Failure, accessViolationError(addr, result.width, result.store), detail)
        }
        is SbpfResult.InstructionError -> Triple(PathStatus.Failure, result.name, result.name)
        is SbpfResult.Unsupported -> throw NotImplementedError(result.reason)
    }
    return PathResult(status, error, detail, registers, traceValues())
}

private const val PROGRAM_FAILED = "ProgramFailedToComplete"

// An access of n bytes at addr that the VM rejected. Inside the address space of an account's data
// ([data, data + data_len + 10240)) the runtime names it after what the program may do with the data; elsewhere it
// is ProgramFailedToComplete (memory-notes.md, 3.3).
private fun SbpfState.accessViolationError(addr: ULong, n: Int, store: Boolean): String {
    val layout = memoryModel.layout
    val entry = layout.accountDataRange(addr) ?: return PROGRAM_FAILED
    val laid = layout.input.layout.entries[entry] as InputLayout.AccountEntry
    val spaceEnd = MM_INPUT_START + (laid.spare + InputLayout.MAX_PERMITTED_DATA_INCREASE).toULong()
    if (addr + n.toULong() > spaceEnd) return PROGRAM_FAILED
    val account = (layout.input.entries[entry] as InputEntry.Account).spec
    val canChange = layout.input.canChangeData(account)
    return when {
        store && !account.isWritable -> "ReadonlyDataModified"
        store && !canChange -> "ExternalAccountDataModified"
        store -> "InvalidRealloc"
        canChange -> "InvalidRealloc"
        else -> "AccountDataTooSmall"
    }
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
