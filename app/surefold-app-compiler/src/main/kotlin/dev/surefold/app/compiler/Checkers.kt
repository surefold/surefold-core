package dev.surefold.app.compiler

import org.jetbrains.kotlin.fir.FirSession
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.DeclarationCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirClassChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirFileChecker
import org.jetbrains.kotlin.fir.analysis.checkers.declaration.FirFunctionChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.ExpressionCheckers
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirFunctionCallChecker
import org.jetbrains.kotlin.fir.analysis.checkers.expression.FirVariableAssignmentChecker
import org.jetbrains.kotlin.fir.analysis.extensions.FirAdditionalCheckersExtension
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar

/** Registers the checkers against a session, which is what both the compiler and the IDE build. */
class SurefoldFirExtensionRegistrar
internal constructor(
    private val verbose: Boolean,
    private val test: Boolean = false,
    private val graphStore: GraphStoreConfig? = null,
) : FirExtensionRegistrar() {

    constructor(verbose: Boolean, test: Boolean = false) : this(verbose, test, null)

    override fun ExtensionRegistrarContext.configurePlugin() {
        +{ session: FirSession -> SurefoldCheckers(session, verbose, test, graphStore) }
    }
}

internal class SurefoldCheckers(
    session: FirSession,
    verbose: Boolean,
    test: Boolean,
    graphStore: GraphStoreConfig? = null,
) : FirAdditionalCheckersExtension(session) {

    override val declarationCheckers: DeclarationCheckers =
        object : DeclarationCheckers() {
            override val classCheckers: Set<FirClassChecker> =
                setOf(ApplicationChecker(verbose, graphStore), ShutdownChecker())

            override val functionCheckers: Set<FirFunctionChecker> = setOf(SynchronizedChecker())

            override val fileCheckers: Set<FirFileChecker> = graphStore?.let { setOf(GraphFactsRecorder(it)) }.orEmpty()
        }

    override val expressionCheckers: ExpressionCheckers =
        object : ExpressionCheckers() {
            override val functionCallCheckers: Set<FirFunctionCallChecker> =
                setOf(HandRolledChecker(test), TransactChecker())

            override val variableAssignmentCheckers: Set<FirVariableAssignmentChecker> =
                setOf(TransactAssignmentChecker())
        }
}
