package org.sbpf.symex.machine

import io.ksmt.expr.KBitVec64Value
import org.sbpf.symex.ir.CallFault
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Step
import org.sbpf.symex.ir.Stmt
import org.sbpf.symex.machine.memory.STACK_SIZE
import org.usvm.NoSolverStateForker

// push_frame in solana-sbpf 0.23.0 checks the incremented depth before moving r10. Our stack includes the root.
internal fun SbpfStepScope.checkCallDepth(): Boolean {
    if (calcOnState { callStack.size } < (STACK_SIZE / STACK_FRAME_SIZE).toInt()) return true
    doWithState { result = SbpfResult.Failed(CallFault.CallDepthExceeded) }
    return false
}

internal fun SbpfState.enterFunction(graph: SbpfApplicationGraph, target: Step) {
    callStack.push(graph.methodOf(target), graph.returnSite(lastStep))
    val framePointer = nextFramePointer()
    val registers = registerExprs()
    memory.stack.push(REGISTER_COUNT)
    for (i in 0..9) memory.stack.writeRegister(i, registers[i])
    memory.stack.writeRegister(10, framePointer)
    newStep(target)
}

internal fun SbpfState.returnToCaller() {
    restoreCallerForkPoints()
    // The caller's r6–r10 are still in its frame. Only r0–r5 survive from the callee.
    val registers = memory.stack.pop()
    for (i in 0..5) memory.stack.writeRegister(i, checkNotNull(registers[i]))
    newStep(checkNotNull(callStack.pop()))
}

// StateLoopStatistic keeps counters per frame, but scans forkPoints by statement identity. In recursion the
// same branch can be a fork in the callee only. Drop its forks up to the matching call, keeping the callx
// dispatch itself in the caller. The full instruction history in pathNode stays intact.
private fun SbpfState.restoreCallerForkPoints() {
    var node = pathNode
    var returns = 0
    while (forkPoints.depth > 0) {
        when (node.statement) {
            is Exit.Return -> returns++
            is Exit.Call, is Exit.Callx -> if (--returns == 0) return
            is Stmt, is Exit.Next, is Exit.Branch, is Exit.Syscall, is Exit.Trap -> Unit
        }
        while (forkPoints.depth > 0 && forkPoints.statement.depth == node.depth) {
            forkPoints = checkNotNull(forkPoints.parent)
        }
        node = checkNotNull(node.parent)
    }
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
    val pending = calcOnState { pendingSlots }
    if (pending == null) {
        val inside = context.mkBvUnsignedLessExpr(slot, context.mkBv(graph.textSlots.toLong()))
        fork(inside, blockOnFalseState = { callOutsideText() }) ?: return
    }

    // address_taken is incomplete. Split off the entire slot of the current model, keeping the low address bits
    // free. Only states with a model inside the current range reach this point.
    val pc = calcOnState { valueOf(slot) }
    val remaining = context.mkNot(context.mkEq(slot, context.mkBv(pc.toLong())))
    fork(remaining, blockOnFalseState = { callSlot(graph, call, pc.toInt()) }) ?: return

    // Let the path selector and step limit run between models. Halving the range bounds the chain of
    // exclusions on each path even if the address can reach every slot in the program.
    val range = pending ?: (0 until graph.textSlots)
    val middle = range.first + (range.last - range.first) / 2
    fork(
        context.mkBvUnsignedLessExpr(slot, context.mkBv(middle + 1L)),
        blockOnTrueState = { pendingSlots = range.first..middle },
        blockOnFalseState = { pendingSlots = middle + 1..range.last },
    )
}

private fun SbpfState.callOutsideText() {
    // The VM has already advanced r10 when it checks the target. There is no callee to execute or return from.
    memory.stack.writeRegister(10, nextFramePointer())
    result = SbpfResult.Failed(CallFault.CallOutsideTextSegment)
}

private fun SbpfState.callSlot(graph: SbpfApplicationGraph, call: Exit.Callx, pc: Int) {
    pendingSlots = null
    val target = graph.instructionAt(pc)
    if (target == null) {
        result = SbpfResult.Unsupported("pc ${call.pc}: missing instruction at callx target $pc")
        return
    }
    enterFunction(graph, target)
}
