package org.sbpf.symex.runner

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.sbpf.symex.result.PathStatus

// Response of the sbpf-lift run runner (sbpf-ir/docs/runner.md, "Result"). Numbers are u64, hence ULong.
// The machine omits compute units and return data.
@Serializable
class Outcome(
    val status: PathStatus,
    val error: String? = null,
    // r0–r10 and pc; null if the VM executed no instructions.
    val registers: List<ULong>? = null,
    // r0–r10 and pc before each instruction of the top-level program.
    val trace: List<List<ULong>>? = null,
    // Accounts after the run: no duplicates, in the order of their first entry; the initial ones on failure.
    val accounts: List<OutcomeAccount> = emptyList(),
    // SyscallDiffTest compares only entries starting with "Program log: ".
    val logs: List<String> = emptyList(),
)

// An account of the response: key and owner in base58, data in hex.
@Serializable
class OutcomeAccount(
    val key: String,
    val owner: String,
    val lamports: ULong,
    val data: String,
    val executable: Boolean,
)

val OutcomeJson = Json { ignoreUnknownKeys = true }
