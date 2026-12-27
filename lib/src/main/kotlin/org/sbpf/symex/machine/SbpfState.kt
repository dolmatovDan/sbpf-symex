package org.sbpf.symex.machine

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.ir.IrFunction
import org.sbpf.symex.ir.Step
import org.sbpf.symex.machine.memory.SbpfMemoryModel
import org.sbpf.symex.machine.syscalls.ProgramLog
import org.usvm.PathNode
import org.usvm.UBvSort
import org.usvm.UCallStack
import org.usvm.UExpr
import org.usvm.UState
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.constraints.UPathConstraints
import org.usvm.memory.UMemory
import org.usvm.model.UModelBase
import org.usvm.targets.UTarget
import org.usvm.targets.UTargetsSet

// Base of the machine's targets for usvm generics; no target kinds exist yet.
@Suppress("AbstractClassCanBeConcreteClass")
abstract class SbpfTarget(location: Step) : UTarget<Step, SbpfTarget>(location)

// Registers r0–r10 live in memory.stack frames (sbpf-ir/docs/ir.md, "call and return").
class SbpfState(
    ctx: SbpfContext,
    ownership: MutabilityOwnership,
    override val entrypoint: IrFunction,
    callStack: UCallStack<IrFunction, Step> = UCallStack(),
    pathConstraints: UPathConstraints<SbpfType> = UPathConstraints(ctx, ownership),
    memory: UMemory<SbpfType, IrFunction> = UMemory(ctx, ownership, pathConstraints.typeConstraints),
    models: List<UModelBase<SbpfType>> = listOf(),
    pathNode: PathNode<Step> = PathNode.root(),
    forkPoints: PathNode<PathNode<Step>> = PathNode.root(),
    targets: UTargetsSet<SbpfTarget, Step> = UTargetsSet.empty(),
    // How the path ended; null means the path is still running.
    var result: SbpfResult? = null,
    // Written by TraceObserver if tracing is enabled. Immutable list: the copy shares it with the original.
    var trace: PersistentList<TraceEntry> = persistentListOf(),
    var programLogs: PersistentList<ProgramLog> = persistentListOf(),
    // Set once by initializeMemory on the initial state; the layout and the array references are the same on every
    // path, the contents live in memory.
    var memoryModelOrNull: SbpfMemoryModel? = null,
) : UState<SbpfType, IrFunction, Step, SbpfContext, SbpfTarget, SbpfState>(
    ctx,
    ownership,
    callStack,
    pathConstraints,
    memory,
    models,
    pathNode,
    forkPoints,
    targets,
) {
    // Both sides get a new ownership token: with the old one the original would mutate in place nodes shared with the
    // copy.
    // The original's token is also updated in the state itself, as in JcState (SampleState lacks this): on rollback
    // of a failed fork StateForker restores state.ownership to the path constraints.
    override fun clone(newConstraints: UPathConstraints<SbpfType>?): SbpfState {
        val newThisOwnership = MutabilityOwnership()
        val cloneOwnership = MutabilityOwnership()
        val clonedConstraints = newConstraints?.also {
            this.pathConstraints.changeOwnership(newThisOwnership)
            it.changeOwnership(cloneOwnership)
        } ?: pathConstraints.clone(newThisOwnership, cloneOwnership)
        this.ownership = newThisOwnership
        return SbpfState(
            ctx,
            cloneOwnership,
            entrypoint,
            callStack.clone(),
            clonedConstraints,
            memory.clone(clonedConstraints.typeConstraints, newThisOwnership, cloneOwnership),
            models,
            pathNode,
            forkPoints,
            targets.clone(),
            result,
            trace,
            programLogs,
            memoryModelOrNull,
        )
    }

    override val isExceptional: Boolean get() = result != null && result != SbpfResult.Exited
}

// One field for the path outcome: "finished" and "failed" are mutually exclusive, like JcMethodResult in JcState.
// Names of the errors in runner terms are given by PathResult (result/PathResult.kt).
sealed interface SbpfResult {
    // The entry point's exit was executed with r0 = 0 and the runtime accepted the accounts.
    data object Exited : SbpfResult

    // The entry point's exit was executed with r0 != 0: the program's error code, which the runtime turns into an
    // instruction error.
    data object ErrorCode : SbpfResult

    // The path ended with a VM error: a failed check, a trap, or a syscall without a continuation.
    data class Failed(val fault: Fault) : SbpfResult

    class SyscallError(
        val reason: String,
        val detail: SbpfState.() -> String = { reason },
    ) : SbpfResult

    // A load or store of `width` bytes at addr outside the regions, or a store into a read-only one. Not an IR
    // Fault: the IR has no memory checks, the memory model decides (sbpf-ir/docs/ir.md, "load/store"). The address is
    // kept because the runtime names the error after where it points (an account's data or not).
    class AccessViolation(val addr: UExpr<UBvSort>, val width: ULong, val store: Boolean) : SbpfResult {
        constructor(addr: UExpr<UBvSort>, width: Int, store: Boolean) : this(addr, width.toULong(), store)
    }

    // The runtime rejected the program's changes after exit (instruction_accounts.rs): the error as the runner names
    // it.
    data class InstructionError(val name: String) : SbpfResult

    // The path reached behavior the machine does not model yet: it is reported, not silently dropped.
    data class Unsupported(val reason: String) : SbpfResult
}

val SbpfState.lastStep: Step get() = pathNode.statement

fun SbpfState.newStep(step: Step) {
    pathNode += step
}
