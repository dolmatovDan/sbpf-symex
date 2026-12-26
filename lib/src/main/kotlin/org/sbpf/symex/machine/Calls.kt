package org.sbpf.symex.machine

import io.ksmt.expr.KBitVec64Value
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Fault
import org.sbpf.symex.ir.Step
import org.sbpf.symex.machine.memory.STACK_SIZE
import org.usvm.NoSolverStateForker

// push_frame in solana-sbpf 0.23.0 checks the incremented depth before moving r10. Our stack includes the root.
internal fun SbpfStepScope.checkCallDepth(): Boolean {
    if (calcOnState { callStack.size } < (STACK_SIZE / STACK_FRAME_SIZE).toInt()) return true
    doWithState { result = SbpfResult.Failed(Fault.CallDepthExceeded) }
    return false
}

internal fun SbpfState.enterFunction(graph: SbpfApplicationGraph, target: Step, pc: Int, next: Int?) {
    // A call at the end of .text can still fail in the callee. Overrun happens only if it returns.
    val returnSite = next?.let(graph::blockEntry) ?: Exit.Trap(pc + 1, Fault.ExecutionOverrun)
    callStack.push(graph.methodOf(target), returnSite)
    val framePointer = nextFramePointer()
    val registers = registerExprs()
    memory.stack.push(REGISTER_COUNT)
    for (i in 0..9) memory.stack.writeRegister(i, registers[i])
    memory.stack.writeRegister(10, framePointer)
    newStep(target)
}

internal fun SbpfState.returnToCaller() {
    // The caller's r6–r10 are still in its frame. Only r0–r5 survive from the callee.
    val registers = memory.stack.pop()
    for (i in 0..5) memory.stack.writeRegister(i, checkNotNull(registers[i]))
    newStep(checkNotNull(callStack.pop()))
}

private fun SbpfState.nextFramePointer() =
    ctx.mkBvAddExpr(memory.stack.readRegister(10, ctx.bv64Sort), ctx.mkBv(STACK_FRAME_SIZE.toLong()))

internal fun SbpfStepScope.callx(graph: SbpfApplicationGraph, call: Exit.Callx) {
    if (!checkCallDepth()) return
    val slot = calcOnState {
        val address = memory.stack.readRegister(call.reg, ctx.bv64Sort)
        val offset = ctx.mkBvSubExpr(address, ctx.mkBv(graph.textVaddr.toLong()))
        ctx.mkBvLogicalShiftRightExpr(offset, ctx.mkBv(3L))
    }
    if (slot is KBitVec64Value) {
        val pc = slot.longValue.toULong()
        doWithState {
            if (pc >= graph.textSlots.toULong()) callOutsideText() else callSlot(graph, call, pc.toInt())
        }
        return
    }

    val context = calcOnState { ctx }
    if (context.statesForkProvider === NoSolverStateForker) {
        doWithState { result = SbpfResult.Unsupported("pc ${call.pc}: symbolic callx requires useSolverForForks=true") }
        return
    }
    val inside = context.mkBvUnsignedLessExpr(slot, context.mkBv(graph.textSlots.toLong()))
    fork(inside, blockOnFalseState = { callOutsideText() }) ?: return

    // address_taken is incomplete. Split off the entire slot of the current model, keeping the low address bits
    // free. A successful fork leaves a model for the remaining slots, even if none are known function entries.
    while (true) {
        val pc = calcOnState { valueOf(slot) }
        val remaining = context.mkNot(context.mkEq(slot, context.mkBv(pc.toLong())))
        fork(remaining, blockOnFalseState = { callSlot(graph, call, pc.toInt()) }) ?: return
    }
}

private fun SbpfState.callOutsideText() {
    // The VM has already advanced r10 when it checks the target. There is no callee to execute or return from.
    memory.stack.writeRegister(10, nextFramePointer())
    result = SbpfResult.Failed(Fault.CallOutsideTextSegment)
}

private fun SbpfState.callSlot(graph: SbpfApplicationGraph, call: Exit.Callx, pc: Int) {
    val target = graph.instructionAt(pc)
    if (target == null) {
        result = SbpfResult.Unsupported("pc ${call.pc}: missing instruction at callx target $pc")
        return
    }
    enterFunction(graph, target, call.pc, call.next)
}
