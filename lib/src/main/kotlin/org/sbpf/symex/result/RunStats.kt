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
    // Only with StatsMode.Full.
    val formulas: FormulaStats? = null,
)

@Serializable
class MachineStats(
    // The initial state and the machine loop.
    val runNanos: Long,
    val steps: ULong,
    // Finished paths by outcome: Exited, Failed.<fault>, AccessViolation, Unreachable, Unfinished (terminated without
    // a result). Paths cut by the loop limiter are not here.
    val paths: Map<String, Int>,
    val forks: ForkStats,
)

@Serializable
class ForkStats(
    // Solver queries made by steps. Each scope.fork makes exactly one, including on a constant condition, while
    // useSolverForForks is on and a state has a single model, as in this machine: so this is the number of forks.
    val total: Int,
    // States split off by forks.
    val forkedStates: Int,
    // Steps whose forks ran at least one SMT check.
    val stepsWithSmtCheck: Int,
)

// Queries to the usvm solver (USolverBase.check): translation, SMT checks, model decoding, type solving.
@Serializable
class QueryStats(
    val count: Int,
    // Constraints already false: unsat without the SMT solver.
    val trivial: Int,
    // sat, unsat, unknown (USolverResult), failed (an exception).
    val results: Map<String, Int>,
    val nanos: Long,
)

// SMT checks (KSolver.check) inside the queries: the solver's own time.
@Serializable
class SmtStats(
    val count: Int,
    // sat, unsat, unknown (KSolverStatus), failed (an exception).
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
    // Formula walks nested in the accesses (StatsMode.Full, the walk of a bounds query). nanos includes them.
    val walkNanos: Long,
)

// Shape of the formulas (StatsMode.Full). Size is the number of distinct nodes (terms are a DAG); depth counts every
// node, ite and boolean ones included. A symbolic read is a collection read that reaches the solver; its log is the
// update log it carries there.
@Serializable
class FormulaStats(
    // Time of the walks themselves. Query times do not include it; the part spent inside memory accesses is in their
    // time (MemoryStats.walkNanos).
    val walkNanos: Long,
    // Distinct terms walked in the run.
    val uniqueTerms: Long,
    // Per non-trivial solver query (path constraints before translation): assertions, depth, size, reads, and the
    // log of each read. A query repeats the constraints of the path, so these count them again on every fork.
    val queryAssertions: Histogram,
    val queryDepth: Histogram,
    val querySize: Histogram,
    val queryReadings: Histogram,
    val readingLog: Histogram,
    // The log of each distinct read, once per run.
    val uniqueReadingLog: Histogram,
    // r0–r10 of every reachable finished path, and every value stored to memory (stores that end in an
    // AccessViolation store nothing and are not counted).
    val registerDepth: Histogram,
    val storedValueDepth: Histogram,
)

// Distribution of integer values: how many times each value occurred.
@Serializable
class Histogram(
    val count: Int,
    val sum: Long,
    val max: Int,
    val values: Map<Int, Int>,
)
