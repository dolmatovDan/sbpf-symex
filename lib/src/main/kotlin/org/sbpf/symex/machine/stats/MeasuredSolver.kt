package org.sbpf.symex.machine.stats

import io.ksmt.solver.KSolver
import org.usvm.UContext
import org.usvm.constraints.UPathConstraints
import org.usvm.model.UModelBase
import org.usvm.model.UModelDecoder
import org.usvm.solver.UExprTranslator
import org.usvm.solver.USolverBase
import org.usvm.solver.USolverResult
import org.usvm.solver.UTypeSolver
import org.usvm.solver.observeSolverQueries
import kotlin.time.Duration

// USolverBase that reports every query to stats: the whole query here, each SMT check inside it through usvm's
// observeSolverQueries (as TsComponents does). Every solver call of the machine goes through the context's single
// solver, so forks and the initial state are both counted. checkWithSoftConstraints is final in USolverBase and
// bypasses this check: its SMT checks are counted, the query is not. The machine does not call it.
class MeasuredSolver<Type>(
    ctx: UContext<*>,
    smtSolver: KSolver<*>,
    typeSolver: UTypeSolver<Type>,
    translator: UExprTranslator<Type, *>,
    decoder: UModelDecoder<UModelBase<Type>>,
    timeout: Duration,
    private val stats: SbpfStats,
) : USolverBase<Type>(
    ctx,
    observeSolverQueries(smtSolver, stats::onSmtCheck),
    typeSolver,
    translator,
    decoder,
    timeout,
) {
    override fun check(query: UPathConstraints<Type>): USolverResult<UModelBase<Type>> {
        stats.onQuery(query)
        return stats.query(trivial = query.isFalse) { super.check(query) }
    }
}
