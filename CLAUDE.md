# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

Symbolic execution engine for Solana sBPF contracts, built on [usvm](https://github.com/UnitTestBot/usvm) (Kotlin, JDK 21, single Gradle subproject `lib`). It does **not** parse bytecode/ELF/CFG: it consumes the JSON IR produced by the sibling repo `../sbpf-ir` (`sbpf-lift lift`). The IR contract is `../sbpf-ir/docs/ir.md`; the concrete runner format is `../sbpf-ir/docs/runner.md`. Both repos are one project — the IR format may be changed in `sbpf-ir` when it simplifies code here (no `format_version` bump needed).

README.md (in Russian) is the main design doc and roadmap ("План" checklist). Keep it current in the same task as the code change.

## Commands

Use JDK 21. Follow README “Сборка с локальным ядром” first. In the same shell, `symex_gradle` passes the mandatory `-PlocalUsvm`, `-PlocalUsvmVersion` and isolated `-Dmaven.repo.local` arguments to the wrapper.

```sh
symex_gradle build                                   # compile + all tests
symex_gradle :lib:test                               # tests only
symex_gradle :lib:test --tests 'org.sbpf.symex.machine.SbpfMachineTest'   # one class
symex_gradle :lib:test --tests 'org.sbpf.symex.DiffTest'                  # differential tests vs. runner
symex_gradle :lib:dependencyInsight --configuration compileClasspath --dependency ksmt-core                # check KSMT version wasn't bumped
symex_gradle bench                                   # metrics benchmarks -> lib/build/metrics/*.json
symex_gradle ktlintFormat                            # fix formatting
symex_gradle ktlintCheck detektMain detektTest       # linters (also part of check/build)
```

- `test` depends on `buildSbpfLift`, which runs `cargo build --release -p sbpf-lift-cli` in `../sbpf-ir` (override path with `-PsbpfIr=<path>`, relative to repo root). So tests need Rust and the sibling `sbpf-ir` checkout; its version is not pinned.
- The sbpf-lift binary, `sbpf-ir/tests/examples` and `sbpf-ir/tests/programs/bin` are declared test inputs, so changing the lifter re-runs tests.
- `bench` runs only tests tagged `bench` (`test` excludes them, so `build` and CI skip them) and, unlike `test`, does not depend on `buildSbpfLift`: its workloads are built in Kotlin.
- CI (`.github/workflows/ci.yml`) checks out `sbpf-ir` main next to this repo, runs the linters (fast, before the sbpf-lift build), then `./gradlew build`. This workflow cannot build this branch until it also publishes the matching local USVM first and supplies the properties on every invocation, or a published core is pinned.
- Linters fail the build: Kotlin `allWarningsAsErrors`, ktlint (`.editorconfig`: `intellij_idea` style, 120 columns, annotation/class-signature rules off), detekt 2.x (`detekt.yml` on top of the default, modeled on usvm's; `check` depends on the type-resolving `detektMain`/`detektTest`). detekt 1.23.x does not run with this Kotlin version. Suppress a finding with `@Suppress("<Rule>")` and a comment saying why.

## Architecture

Pipeline: IR JSON → Kotlin model (`ir/`) → usvm `ApplicationGraph` → `UMachine` with KSMT/Yices → `PathResult` per finished path → compared against the concrete runner.

- `ir/` — `sealed` hierarchies for statements, block exits and expressions, discriminated by the `kind` field; hex numbers `"0x…"` as `ULong`. Validates `format_version`, `sbpf_version` (0 or 3), register ranges, constant widths. Plain `class`, not `data class`: distinct program points must be distinct keys.
- `machine/` — usvm plug-in following `usvm-sample-language` and TSA:
  - `SbpfApplicationGraph`: a step is one statement or a block exit; `blockEntry(start)` is the first step of a block, where exits lead.
  - `SbpfState`: registers r0–r10 in `URegistersStack` frames (`memory.stack`), path `result` (`Exited`/`ErrorCode`/`Failed`/`AccessViolation(addr, width, store)`/`SyscallError`/`InstructionError(name)`/`Unsupported`), trace, persistent `programLogs`, `memoryModelOrNull` (memory model, see below). `clone` follows `JcState.clone` and must copy every field.
  - `Entry.kt`: initial registers as agave 4.3 VM sets them (r1 input region, r2 instruction data after the accounts, r10 stack top, others 0).
  - `SbpfInterpreter`: `when` over step kind; `branch` forks into then/else (no fork when then == else), `check` forks a failing path, `trap` ends the path with its error, `load`/`store` go through `memory/` (constant address: checked in Kotlin; symbolic: a fork on the bounds condition, `AccessViolation` on the other side, split with accounts by the runtime's violation name (`accountSpaceConditions`, `forkMulti`, at most three classes); a store that would grow an account's data ends as `Unsupported`, with a symbolic address by a separate earlier fork). `return` forks on `r0 == 0` (`ErrorCode` otherwise), then `RuntimeChecks.kt` runs the runtime's post-exit rules as a chain of forks (`fork(ok, …) ?: return false`; lamports, data_len, owner per full entry, balance, Mollusk rent), each breaking side an `InstructionError` with the runner's name. Internal calls remain unsupported. `Exit.Syscall` delegates to `syscalls/`. Successful calls set r0 to zero and continue at next. `ExprTranslator` maps IR ops 1:1 to KSMT bitvector terms via `SbpfContext` helpers (`zext`/`sext`/`trunc`/`bswap`).
  - `syscalls/` models UTF-8 logs, five numbers, pubkeys, abort, panic, range copies and fills, and bytewise comparison. Lengths must be constant. Strings and memcmp are limited to 4096 bytes. Symbolic addresses and values are supported. Symbolic lengths and account growth produce `Unsupported`. The two copies use USVM array snapshots and memset calls `fillRange` directly. Full stats follow shared logs and adapter keys by identity.
  - `memory/`: `MemoryLayout` (regions with a `RegionKind`/`VmRegion` for the sBPF version: rodata from `ro_region`, stack, heap, the input cut as the runner maps it — shared buffer, account data writable only if `canChangeData`, no region for the realloc spare; `findRegion`/`accessCondition` with an optional region filter, `accountDataRange`, `accessViolationName`, `isGrowth`, `fieldAt` for shape analysis; 32-bit `key = (slot << 28) | offset` and its symbolic twin), `Input.kt` (`InputSpec(programId, ix, entries)` with `InputEntry.Account(AccountSpec)`/`Duplicate`, `BytesMode`/`Field` concrete or symbolic; `InputLayout`: ABI v1 offsets, `layoutBytes`, `isKnown`; base58, hex; the input shape — entries, data lengths — is fixed, so every address is constant), `SbpfMemory.kt` (one usvm byte array `mem` for all writable regions; instruction data and account data copied from the input array `input0` by `memcpy`; `is_signer`/`key`/`lamports` are input fields (`UFieldLValue`) of a static object per account, written into `mem` byte by byte; non-zero layout bytes as constants; concrete values as path constraints, `is_signer ≤ 1`, distinct keys; rodata lives in its own array `ro`, a symbolic load reads `ite(in rodata, ro[offset], mem[key])`; byte folding `mergedExtract` because KSMT folds `concat(extract…)` only in its full rewriter). Details and the VM analysis: `../memory-notes.md`.
  - `Loops.kt` + `SbpfLoopTracker`: natural loops on the module-wide block graph (dominators from a virtual root over all function entries; a jump into another function is an ordinary edge), fork points via post-dominators of the iteration graph (as `JcLoopTracker`); feeds usvm `LoopLimiterPs`. `loopIterationLimit = L` keeps paths with 0..L symbolic iterations (passed as is, TSA passes L - 1); cut paths are dropped silently; irreducible loops are not found.
  - `SbpfMachine(module, options, recordTrace, input: InputSpec, heapSize, statsMode)`: `input` is the program id, instruction data and accounts (`InputSpec`), `heapSize` defaults to `DEFAULT_HEAP_SIZE` (32 KiB). DFS wrapped in `LoopLimiterPs`, step limit, `throwExceptionOnStepFailure = true`; `results()` must be read before `close()` (it owns the solver and context). `TraceObserver` records r0–r10 + pc before each instruction in the runner's format (none for `next` without pc and for `trap ExecutionOverrun`, which the VM raises before tracing).
  - `SbpfTypeSystem.topTypeStream` is a single-type stream (as TSA): with an empty one the type solver rejects every state once a static ref (`input0`) exists.
  - `stats/`: run metrics (`StatsMode.Off`/`Time`/`Full`, report `SbpfMachine.stats(): RunStats?`, also after `analyze` threw). `SbpfStats` is the collector (all hooks no-ops when off); `MeasuredSolver` (in `SbpfComponents.mkSolver`) times usvm queries and, via usvm `observeSolverQueries`, SMT checks; `SbpfInterpreter.memoryAccess` times loads/stores, with the nested queries and walks recorded separately (included in the total); `StatsObserver` counts paths and forks; `FormulaWalker` (Full) walks formulas as a DAG with an explicit stack, descending into the index of collection reads and measuring their update logs. Every query is walked whole; depths are memoized in a weak map (the usvm context is GC-managed).
- `result/PathResult` — the boundary machine tests see: status, error named as the runner names it (`ProgramFailedToComplete`, account-data violations by address in the model, `From<u64>` for `r0`, post-exit rule names), `detail` (the machine's own reason), final registers, trace, rendered `programLogs`, the original `input` (`ConcreteInput` from the same model, with repeated entries and effective flags, usable after close), accounts after the run (`owner`/`lamports`/`data` from `mem` on success, the key never taken back; the initial ones on failure). `result/RunStats` — the metrics report (serializable), what the stats tests and the bench see.

### Testing model

The oracle is the real runner (`sbpf-lift run`, Mollusk = agave 4.3), never a hand-written IR interpreter. `test/.../runner/SbpfRunner` invokes `sbpf-lift lift` (parsed with strict Json, `ignoreUnknownKeys = false`, to notice new lifter fields) and `run --registers --trace` live. No expected output is recorded. An example on `.v0.so` runs on v0 and v3 (for v3 a copy of the example pointing at `.v3.so` is written); one on `.v3.so` runs only on v3 (`versionsOf`).

`DiffTest` generates one dynamic test per example in `sbpf-ir/tests/examples/{asm,asm-accounts,asm-errors}/*.json` × its versions ({v0, v3}, or {v3} for `.v3.so`); adding an example in sbpf-ir adds a test. The machine gets the example's `program_id`, `instruction_data` and accounts (`SbpfRunner.inputOf`, concrete mode; a repeated key is a duplicate, flags ORed), so there is still exactly one path. `compareWithRunner` (`Compare.kt`) checks: exactly one path → status/error → accounts (any status) → registers (success only) → trace, reporting the first diverging entry. `ReplayTest` makes instruction or account fields symbolic and checks each path separately with `compareWithRunner(listOf(path), runner.run(program, path.input))` after close. The test adapter supplies the program path and serializes the original input to a fresh runner JSON file. `SyscallDiffTest` also compares program logs and verifies the executed syscall. Its test resources include ELF inputs for v0 and v3, reproducible from `syscalls.S` with `lib/src/test/resources/syscalls/build.sh`. `ExitCodeTest` checks the `r0` decoding against the runner. The runner does not return memory (agave frees stack and heap before Mollusk's hook), so asm programs read selected bytes back into registers before `exit`. The syscall fixture checks the edges and neighbors of large writes. `machine/IrBuilders.kt` builds IR by hand for unit tests and the bench workloads (`module(sbpfVersion, rodata)` places rodata at the start of the version's slot, as the loader does; `program`, `at`; `countTo`, `branchingProgram`, `branchOnZero`, `storesThenSymbolicLoad`), `machine/MachineTestUtils.kt` runs it (`pathOf`, `input`, `PROGRAM_ID`).

## Environment pitfalls

- USVM must provide `org.usvm.api.fillRange`. Build commit `d4ddde5e625c989c2456773d812737824e6d3161` with its own Gradle 8.11 and publish `org.usvm:usvm-util` and `org.usvm:usvm-core` under one revision-specific version to the same Maven Local directory. This project uses Gradle 9.8.2 and resolves both modules exclusively there.
- All `io.ksmt:*` must match usvm's version exactly (0.5.26, also `kotlinx-collections-immutable` 0.3.8); Gradle silently upgrades on conflict and usvm then fails at runtime with `NoSuchMethodError`.
- Native Yices exists only for linux-x64, mac-arm, windows-x64.

## Conventions

- Code comments in English; README, docs and commit messages in Russian.
