package org.sbpf.symex

import org.sbpf.symex.machine.REGISTER_COUNT
import org.sbpf.symex.machine.memory.decodeBase58
import org.sbpf.symex.machine.memory.decodeHex
import org.sbpf.symex.result.AccountResult
import org.sbpf.symex.result.PathResult
import org.sbpf.symex.result.PathStatus
import org.sbpf.symex.runner.Outcome
import org.sbpf.symex.runner.OutcomeAccount
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.fail

// Compares machine paths with the runner's response, modeled on compareSymbolicAndConcreteResults from TSA
// (tsa-test/.../TestUtils.kt): status and error, then the accounts, then registers (only for a successful path: for a
// failed one they are meaningless), then the trace. The accounts are compared on every status: on failure both sides
// give the initial ones. The trace is always compared: an intermediate value overwritten by a later write to the same
// register is visible only there.
// DiffTest expects one path for a concrete input. ReplayTest passes one symbolic path per concrete replay.
fun compareWithRunner(paths: List<PathResult>, outcome: Outcome) {
    assertEquals(1, paths.size, "number of paths")
    val path = paths.single()
    assertEquals(outcome.status, path.status, "status")
    assertEquals(outcome.error, path.error, "error")
    firstAccountDifference(outcome.accounts, path.accounts)?.let { fail(it) }
    val traceDifference = firstTraceDifference(requireNotNull(outcome.trace) { "runner returned no trace" }, path.trace)
    if (path.status == PathStatus.Success) {
        val registers = requireNotNull(outcome.registers) { "runner returned no registers" }
        // The trace shows where the error happened, so its mismatch goes into the same message.
        val message = "registers r0–r10; ${traceDifference ?: "trace matches"}"
        assertEquals(registers.take(REGISTER_COUNT).hex(), path.registers.hex(), message)
    }
    traceDifference?.let { fail(it) }
}

// The first field of the first account that differs, with the offset of the first differing data byte.
private fun firstAccountDifference(expected: List<OutcomeAccount>, actual: List<AccountResult>): String? {
    if (expected.size != actual.size) return "${actual.size} accounts, runner has ${expected.size}"
    expected.zip(actual).forEachIndexed { index, (runner, machine) ->
        val differences = listOfNotNull(
            "key".takeUnless { decodeBase58(runner.key).contentEquals(machine.key) },
            "owner".takeUnless { decodeBase58(runner.owner).contentEquals(machine.owner) },
            "lamports ${machine.lamports}, runner ${runner.lamports}".takeIf { runner.lamports != machine.lamports },
            "executable".takeUnless { runner.executable == machine.executable },
            dataDifference(decodeHex(runner.data), machine.data),
        )
        if (differences.isNotEmpty()) {
            return "account $index (${runner.key}) differs: ${differences.joinToString("; ")}"
        }
    }
    return null
}

private fun dataDifference(expected: ByteArray, actual: ByteArray): String? {
    if (expected.size != actual.size) return "data of ${actual.size} bytes, runner has ${expected.size}"
    val offset = expected.indices.firstOrNull { expected[it] != actual[it] } ?: return null
    return "data byte $offset is 0x%02x, runner has 0x%02x".format(Locale.ROOT, actual[offset], expected[offset])
}

// The first mismatching trace entry, where the error starts; null if the traces match.
internal fun firstTraceDifference(expected: List<List<ULong>>, actual: List<List<ULong>>): String? {
    val index = expected.indices.firstOrNull { it >= actual.size || expected[it] != actual[it] }
        ?: if (actual.size > expected.size) expected.size else return null
    val expectedEntry = expected.getOrNull(index)
    val actualEntry = actual.getOrNull(index)
    val difference = when {
        expectedEntry == null -> "extra entry at pc ${actualEntry!!.last()} in machine trace"
        actualEntry == null -> "machine trace ends, runner continues at pc ${expectedEntry.last()}"
        expectedEntry.size != actualEntry.size ->
            "entry of ${actualEntry.size} values, runner has ${expectedEntry.size}"
        else -> expectedEntry.indices.filter { expectedEntry[it] != actualEntry[it] }.joinToString("; ") {
            val name = if (it == REGISTER_COUNT) "pc" else "r$it"
            "$name expected ${expectedEntry[it].hex()}, actual ${actualEntry[it].hex()}"
        }
    }
    val pc = (expectedEntry ?: actualEntry!!).last()
    return "trace entry $index (pc $pc) differs: $difference"
}

private fun ULong.hex() = "0x" + toString(16)

private fun List<ULong>.hex() = map { it.hex() }
