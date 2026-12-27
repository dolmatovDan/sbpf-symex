package org.sbpf.symex.machine

import io.ksmt.expr.KBitVec64Value
import org.sbpf.symex.ir.Exit
import org.sbpf.symex.ir.Expr
import org.sbpf.symex.ir.IrModule
import org.sbpf.symex.ir.Step
import org.sbpf.symex.ir.Stmt
import org.sbpf.symex.ir.Width
import org.sbpf.symex.machine.memory.DEFAULT_HEAP_SIZE
import org.sbpf.symex.machine.memory.InputSpec
import org.sbpf.symex.machine.memory.accessCondition
import org.sbpf.symex.machine.memory.initializeMemory
import org.sbpf.symex.machine.memory.loadConst
import org.sbpf.symex.machine.memory.loadSymbolic
import org.sbpf.symex.machine.memory.memoryModel
import org.sbpf.symex.machine.memory.storeConst
import org.sbpf.symex.machine.memory.storeSymbolic
import org.sbpf.symex.machine.stats.SbpfStats
import org.usvm.StepResult
import org.usvm.StepScope
import org.usvm.UBvSort
import org.usvm.UExpr
import org.usvm.UInterpreter
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.forkblacklists.UForkBlackList
import org.usvm.solver.USatResult

typealias SbpfStepScope = StepScope<SbpfState, SbpfType, Step, SbpfContext>

// r0–r10.
const val REGISTER_COUNT = 11

// A symbolic callx may take several machine steps at the same block exit.
class SbpfInterpreter(
    private val ctx: SbpfContext,
    private val graph: SbpfApplicationGraph,
    private val forkBlackList: UForkBlackList<SbpfState, Step> = UForkBlackList.createDefault(),
    // Receives the memory accesses of the run.
    private val stats: SbpfStats = SbpfStats.OFF,
) : UInterpreter<SbpfState>() {
    fun getInitialState(
        module: IrModule,
        input: InputSpec = InputSpec.EMPTY,
        heapSize: ULong = DEFAULT_HEAP_SIZE,
    ): SbpfState {
        val entry = module.functions.single { it.entry == module.entrypoint }
        return SbpfState(ctx, MutabilityOwnership(), entry).apply {
            memory.stack.push(REGISTER_COUNT)
            // Entry registers are known, so they are constants rather than input symbols.
            entryRegisters(input).forEachIndexed { index, value ->
                memory.stack.writeRegister(index, ctx.mkBv(value.toLong(), ctx.bv64Sort))
            }
            initializeMemory(module, input, heapSize)
            callStack.push(entry, returnSite = null)
            newStep(graph.entryPoints(entry).single())
            // The instruction data constraints (if any) must be in the model: the trace is evaluated in it.
            val result = ctx.solver<SbpfType>().check(pathConstraints)
            check(result is USatResult) { "initial state is unsatisfiable: $result" }
            models = listOf(result.model)
        }
    }

    override fun step(state: SbpfState): StepResult<SbpfState> {
        val scope = SbpfStepScope(state, forkBlackList)
        when (val step = state.lastStep) {
            is Stmt.Assign -> visitAssign(scope, step)
            is Stmt.Check -> visitCheck(scope, step)
            is Stmt.Load -> visitLoad(scope, step)
            is Stmt.Store -> visitStore(scope, step)
            is Exit.Next -> scope.doWithState { newStep(graph.blockEntry(step.target)) }
            is Exit.Branch -> visitBranch(scope, step)
            is Exit.Return -> visitReturn(scope)
            // Like return, the path is alive: it ended with an error, and the error is a result.
            is Exit.Trap -> scope.doWithState { result = SbpfResult.Failed(step.error) }
            is Exit.Call -> if (scope.checkCallDepth()) {
                scope.doWithState { enterFunction(graph, graph.blockEntry(step.target)) }
            }
            is Exit.Callx -> scope.callx(graph, step)
            is Exit.Syscall -> throw NotImplementedError("pc ${step.pc}: Syscall is not supported yet")
        }
        return scope.stepResult()
    }

    private fun visitLoad(scope: SbpfStepScope, stmt: Stmt.Load) {
        val addr = scope.calcOnState { address(stmt.addr, stmt.pc) }
        val next = graph.successors(stmt).single()
        memoryAccess(
            scope,
            stmt.pc,
            addr,
            stmt.width,
            store = false,
            onConst = { constAddr ->
                val value = loadConst(constAddr, stmt.width) ?: return@memoryAccess false
                memory.stack.writeRegister(stmt.dst, value)
                newStep(next)
                true
            },
            onSymbolic = {
                memory.stack.writeRegister(stmt.dst, loadSymbolic(addr, stmt.width))
                newStep(next)
            },
        )
    }

    private fun visitStore(scope: SbpfStepScope, stmt: Stmt.Store) {
        val (addr, value) = scope.calcOnState { address(stmt.addr, stmt.pc) to translator().bv(stmt.value) }
        require(value.bits == stmt.width.bits) { "pc ${stmt.pc}: store of ${value.bits} bits as ${stmt.width}" }
        val next = graph.successors(stmt).single()
        memoryAccess(
            scope,
            stmt.pc,
            addr,
            stmt.width,
            store = true,
            onConst = { constAddr ->
                storeConst(constAddr, value).also {
                    if (it) {
                        stats.onStoredValue(value)
                        newStep(next)
                    }
                }
            },
            onSymbolic = {
                storeSymbolic(addr, value)
                stats.onStoredValue(value)
                newStep(next)
            },
        )
    }

    // A failing access ends the path with AccessViolation, like a trap: the path is alive, the error is its result.
    // A constant address is checked in Kotlin (onConst returns false on a violation) and takes one side; a symbolic
    // one forks on the bounds condition, and the access itself happens inside the fork block, on the valid side.
    // A store that would grow an account's data (the runtime lets it through) is not modeled: the path ends as
    // Unsupported (with a symbolic address, a separate fork first), so that the AccessViolation side never covers runs
    // the runner completes.
    private fun memoryAccess(
        scope: SbpfStepScope,
        pc: Int,
        addr: UExpr<UBvSort>,
        width: Width,
        store: Boolean,
        onConst: SbpfState.(ULong) -> Boolean,
        onSymbolic: SbpfState.() -> Unit,
    ) {
        val n = width.bits / 8
        val layout = scope.calcOnState { memoryModel.layout }
        val constAddr = addr.constValue()
        stats.memoryAccess(store, symbolic = constAddr == null) {
            if (constAddr != null) {
                scope.doWithState {
                    if (onConst(constAddr)) return@doWithState
                    result = if (store && layout.isGrowth(constAddr, n)) {
                        SbpfResult.Unsupported(growthUnsupported(pc))
                    } else {
                        SbpfResult.AccessViolation(addr, n, store)
                    }
                }
                return@memoryAccess
            }
            if (store) {
                val growth = layout.growthCondition(ctx, addr, n)
                if (growth != ctx.falseExpr) {
                    scope.fork(
                        ctx.mkNot(growth),
                        blockOnFalseState = { result = SbpfResult.Unsupported(growthUnsupported(pc)) },
                    ) ?: return@memoryAccess
                }
            }
            val inBounds = layout.accessCondition(ctx, addr, n, store)
            val spaces = layout.accountSpaceConditions(ctx, addr, n, store).values.toList()
            if (spaces.isEmpty()) {
                scope.fork(
                    inBounds,
                    blockOnTrueState = { onSymbolic() },
                    blockOnFalseState = { result = SbpfResult.AccessViolation(addr, n, store) },
                )
                return@memoryAccess
            }
            // The runtime names a violation after the account whose address space holds the access, otherwise it is
            // ProgramFailedToComplete: the violating side is split by name, so that every path has one.
            val violation = ctx.mkNot(inBounds)
            val classes = spaces + ctx.mkNot(ctx.mkOr(spaces))
            val access: SbpfState.() -> Unit = { onSymbolic() }
            val violate: SbpfState.() -> Unit = { result = SbpfResult.AccessViolation(addr, n, store) }
            scope.forkMulti(listOf(inBounds to access) + classes.map { ctx.mkAnd(violation, it) to violate })
        }
    }

    private fun growthUnsupported(pc: Int) =
        "pc $pc: a store into the realloc spare of an account (growing its data) is not supported yet"

    // Only the root frame exits the program. A nonzero r0 stops the runtime before it looks at the accounts
    // (vm.rs:359-362); with a symbolic r0 both sides are paths. With r0 = 0 the runtime then checks the accounts the
    // program left (RuntimeChecks.kt); the path is Exited only past those checks.
    private fun visitReturn(scope: SbpfStepScope) {
        if (scope.calcOnState { callStack.size > 1 }) {
            scope.doWithState { returnToCaller() }
            return
        }
        val r0 = scope.calcOnState { memory.stack.readRegister(0, ctx.bv64Sort) }
        scope.check(ctx.mkEq(r0, ctx.mkBv(0L, ctx.bv64Sort))) { result = SbpfResult.ErrorCode } ?: return
        if (!scope.runtimeChecks(ctx)) return
        scope.doWithState { result = SbpfResult.Exited }
    }

    private fun SbpfState.address(expr: Expr, pc: Int): UExpr<UBvSort> {
        val addr = translator().bv(expr)
        require(addr.bits == 64) { "pc $pc: address of ${addr.bits} bits" }
        return addr
    }

    private fun UExpr<UBvSort>.constValue(): ULong? = (this as? KBitVec64Value)?.longValue?.toULong()

    private fun visitAssign(scope: SbpfStepScope, stmt: Stmt.Assign) {
        val value = scope.calcOnState { translator().bv(stmt.value) }
        // writeRegister does not check the sort: without this check the error would surface on read, at an unrelated
        // pc.
        require(value.sort == ctx.bv64Sort) { "pc ${stmt.pc}: assign of ${value.bits} bits to r${stmt.dst}" }
        val next = graph.successors(stmt).single()
        scope.doWithState {
            memory.stack.writeRegister(stmt.dst, value)
            newStep(next)
        }
    }

    // fork, not assert: the path where the condition is false is also a result; it ends with an error.
    // With known inputs the condition is a constant, and there is no fork.
    private fun visitCheck(scope: SbpfStepScope, stmt: Stmt.Check) {
        val condition = scope.calcOnState { translator().bool(stmt.cond) }
        val next = graph.successors(stmt).single()
        scope.fork(
            condition,
            blockOnTrueState = { newStep(next) },
            blockOnFalseState = { result = SbpfResult.Failed(stmt.error) },
        )
    }

    // Each side moves to its own block inside its fork block: code after fork does not know which side the original
    // took.
    // With known inputs the condition is a constant, and only one side is taken.
    private fun visitBranch(scope: SbpfStepScope, exit: Exit.Branch) {
        val thenStep = graph.blockEntry(exit.thenTarget)
        // Both sides lead to the same block: no fork, otherwise a symbolic condition would split one path into two
        // identical ones.
        if (exit.thenTarget == exit.elseTarget) {
            scope.doWithState { newStep(thenStep) }
            return
        }
        val condition = scope.calcOnState { translator().bool(exit.cond) }
        val elseStep = graph.blockEntry(exit.elseTarget)
        scope.fork(
            condition,
            blockOnTrueState = { newStep(thenStep) },
            blockOnFalseState = { newStep(elseStep) },
        )
    }

    // Expression registers are read from the state's current frame.
    private fun SbpfState.translator(): ExprTranslator {
        val bv64: UBvSort = ctx.bv64Sort
        return ExprTranslator(ctx) { memory.stack.readRegister(it, bv64) }
    }
}
