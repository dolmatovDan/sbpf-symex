package org.sbpf.symex.machine.stats

import org.sbpf.symex.machine.SbpfResult
import org.sbpf.symex.machine.SbpfState
import org.usvm.statistics.UMachineObserver

// Paths by outcome and forks per step. Steps and the total time are taken elsewhere (StepsStatistics, SbpfMachine).
// Paths cut by LoopLimiterPs are dropped without onStateTerminated, so they are not counted.
class StatsObserver(private val stats: SbpfStats) : UMachineObserver<SbpfState> {
    override fun onStatePeeked(state: SbpfState) = stats.onStepStarted()

    override fun onState(parent: SbpfState, forks: Sequence<SbpfState>) = stats.onStepFinished(forks.count())

    override fun onStateTerminated(state: SbpfState, stateReachable: Boolean) {
        val result = state.result
        val outcome = when {
            !stateReachable -> "Unreachable"
            result == SbpfResult.Exited -> "Exited"
            result == SbpfResult.AccessViolation -> "AccessViolation"
            result is SbpfResult.Failed -> "Failed.${result.fault}"
            else -> "Unfinished"
        }
        stats.onPathFinished(outcome)
    }
}
