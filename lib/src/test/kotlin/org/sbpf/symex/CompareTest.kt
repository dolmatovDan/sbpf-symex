package org.sbpf.symex

import org.sbpf.symex.machine.REGISTER_COUNT
import org.sbpf.symex.machine.memory.decodeBase58
import org.sbpf.symex.result.AccountResult
import org.sbpf.symex.result.ConcreteInput
import org.sbpf.symex.result.PathResult
import org.sbpf.symex.result.PathStatus
import org.sbpf.symex.runner.Outcome
import org.sbpf.symex.runner.OutcomeAccount
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

// The comparison function itself: on real examples the machine and runner agree, so the mismatch branches never run.
class CompareTest {
    private val input = ConcreteInput(ByteArray(32), ByteArray(0), emptyList())
    private val registers = List(REGISTER_COUNT) { it.toULong() }
    private val trace = listOf(registers + 0uL, registers + 1uL)
    private val outcome = Outcome(PathStatus.Success, registers = registers + 1uL, trace = trace)

    private fun path(
        status: PathStatus = PathStatus.Success,
        error: String? = null,
        trace: List<List<ULong>> = this.trace,
        accounts: List<AccountResult> = emptyList(),
    ) = PathResult(status, error, detail = null, registers, trace, input, accounts)

    @Test
    fun same() = compareWithRunner(listOf(path()), outcome)

    @Test
    fun twoPaths() {
        assertFailsWith<AssertionError> { compareWithRunner(listOf(path(), path()), outcome) }
    }

    @Test
    fun differentStatus() {
        assertFailsWith<AssertionError> { compareWithRunner(listOf(path(PathStatus.Failure)), outcome) }
    }

    // Final registers match, an intermediate entry differs: the message names its pc and register.
    @Test
    fun traceDiffers() {
        val wrong = listOf(trace[0].toMutableList().apply { this[3] = 7uL }, trace[1])
        val error = assertFailsWith<AssertionError> { compareWithRunner(listOf(path(trace = wrong)), outcome) }
        assertContains(error.message.orEmpty(), "entry 0 (pc 0)")
        assertContains(error.message.orEmpty(), "r3 expected 0x3, actual 0x7")
    }

    @Test
    fun traceShorter() {
        val error = assertFailsWith<AssertionError> {
            compareWithRunner(listOf(path(trace = trace.take(1))), outcome)
        }
        assertContains(error.message.orEmpty(), "entry 1 (pc 1)")
    }

    // An extra machine entry, e.g. a second entry for an instruction after a check.
    @Test
    fun traceLonger() {
        val error = assertFailsWith<AssertionError> {
            compareWithRunner(listOf(path(trace = trace + listOf(registers + 2uL))), outcome)
        }
        assertContains(error.message.orEmpty(), "entry 2 (pc 2)")
        assertContains(error.message.orEmpty(), "extra entry at pc 2")
    }

    @Test
    fun differentAccounts() {
        val key = "A1ice11111111111111111111111111111111111111"
        val owner = "11111111111111111111111111111111"
        val runner = Outcome(
            PathStatus.Success,
            registers = registers + 1uL,
            trace = trace,
            accounts = listOf(OutcomeAccount(key, owner, 10uL, "0102", executable = false)),
        )
        fun machine(lamports: ULong, data: ByteArray) =
            path(accounts = listOf(AccountResult(decodeBase58(key), ByteArray(32), lamports, data, executable = false)))
        compareWithRunner(listOf(machine(10uL, byteArrayOf(1, 2))), runner)
        fun mismatch(path: PathResult) = assertFailsWith<AssertionError> { compareWithRunner(listOf(path), runner) }
        val lamports = mismatch(machine(11uL, byteArrayOf(1, 2)))
        assertContains(lamports.message.orEmpty(), "account 0 ($key) differs: lamports 11, runner 10")
        val data = mismatch(machine(10uL, byteArrayOf(1, 3)))
        assertContains(data.message.orEmpty(), "data byte 1 is 0x03, runner has 0x02")
        val none = mismatch(path())
        assertContains(none.message.orEmpty(), "0 accounts, runner has 1")
    }

    @Test
    fun differentError() {
        val failure = Outcome(PathStatus.Failure, error = "ProgramFailedToComplete", trace = trace)
        assertFailsWith<AssertionError> {
            compareWithRunner(listOf(path(PathStatus.Failure, error = "DivideByZero")), failure)
        }
    }

    // A machine entry without pc: a clear message instead of an exception while parsing the entry.
    @Test
    fun traceEntryWidth() {
        val error = assertFailsWith<AssertionError> {
            compareWithRunner(listOf(path(trace = listOf(registers, registers + 1uL))), outcome)
        }
        assertContains(error.message.orEmpty(), "entry 0")
        assertContains(error.message.orEmpty(), "entry of 11 values, runner has 12")
    }
}
