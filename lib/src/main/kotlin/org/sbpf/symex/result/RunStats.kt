package org.sbpf.symex.result

import kotlinx.serialization.Serializable

// Metrics of one machine run (machine/stats, memory-notes.md 7.6). Times are wall-clock nanoseconds.
@Serializable
class RunStats(
    // StatsMode the run was measured with.
    val mode: String,
    val machine: MachineStats,
    val queries: QueryStats,
    val smt: SmtStats,
    val memory: MemoryStats,
)

@Serializable
class MachineStats(
    // The initial state and the machine loop.
    val runNanos: Long,
    val steps: ULong,
    // Finished paths by outcome: Exited, Failed.<fault>, AccessViolation, Unreachable. Paths cut by the loop limiter
    // are not here.
    val paths: Map<String, Int>,
    val forks: ForkStats,
)

@Serializable
class ForkStats(
    // scope.fork calls, including those on a constant condition.
    val total: Int,
    // States split off by forks.
    val forkedStates: Int,
    // Steps whose forks ran at least one SMT check.
    val withSmtCheck: Int,
)

// Queries to the usvm solver (USolverBase.check): translation, SMT checks, model decoding, type solving.
@Serializable
class QueryStats(
    val count: Int,
    // Constraints already false: unsat without the SMT solver.
    val trivial: Int,
    // sat, unsat, unknown, failed (an exception).
    val results: Map<String, Int>,
    val nanos: Long,
)

// SMT checks (KSolver.check) inside the queries: the solver's own time.
@Serializable
class SmtStats(
    val count: Int,
    // KSolverStatus names; failed for an exception.
    val results: Map<String, Int>,
    val nanos: Long,
)

// Loads and stores (attempts: an access whose path ends with an AccessViolation counts too; those paths are in
// MachineStats.paths).
@Serializable
class MemoryStats(
    val constLoads: Int,
    val symbolicLoads: Int,
    val constStores: Int,
    val symbolicStores: Int,
    val nanos: Long,
    // Solver queries nested in the accesses: the bounds fork of a symbolic address. nanos includes them.
    val solverNanos: Long,
)
