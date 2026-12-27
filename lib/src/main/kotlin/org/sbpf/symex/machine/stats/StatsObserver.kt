package org.sbpf.symex.machine.stats

import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.SbpfState
import org.sbpf.symex.machine.registerExprs
import org.usvm.statistics.UMachineObserver

// Paths by outcome, forks per step, the final registers of each reachable path (for StatsMode.Full). Steps and the
// total time are taken elsewhere (StepsStatistics, SbpfMachine).
// Paths cut by LoopLimiterPs are dropped without onStateTerminated, so they are not counted.
class StatsObserver(private val stats: SbpfStats) : UMachineObserver<SbpfState> {
    override fun onStatePeeked(state: SbpfState) = stats.onStepStarted()

    override fun onState(parent: SbpfState, forks: Sequence<SbpfState>) = stats.onStepFinished(forks.count())

    override fun onStateTerminated(state: SbpfState, stateReachable: Boolean) {
        val result = state.result
        val outcome = when {
            !stateReachable -> "Unreachable"
            result == SbpfResult.Exited -> "Exited"
            result == SbpfResult.ErrorCode -> "ErrorCode"
            result is SbpfResult.AccessViolation -> "AccessViolation"
            result is SbpfResult.SyscallError -> "SyscallError.${result.reason}"
            result is SbpfResult.Failed -> "Failed.${result.fault}"
            result is SbpfResult.InstructionError -> "InstructionError.${result.name}"
            result is SbpfResult.Unsupported -> "Unsupported"
            else -> "Unfinished"
        }
        stats.onPathFinished(outcome)
        if (stateReachable) {
            stats.onFinalRegisters { state.registerExprs() }
        }
    }
}
