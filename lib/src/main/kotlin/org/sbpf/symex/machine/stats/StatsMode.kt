package org.sbpf.symex.machine.stats

// What a machine run measures (memory-notes.md, 7.6).
enum class StatsMode {
    // Nothing: every hook of SbpfStats is a no-op.
    Off,

    // Counters and times: machine, solver queries, SMT checks, memory accesses.
    Time,

    // Time plus a walk over the formulas (depth, size, symbolic reads); costly, so separate.
    Full,
}
