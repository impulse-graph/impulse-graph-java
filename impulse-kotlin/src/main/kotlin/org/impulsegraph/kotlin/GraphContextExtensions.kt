package org.impulsegraph.kotlin

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.impulsegraph.api.Decimal64
import org.impulsegraph.api.bitset.ImpulseBitSet
import org.impulsegraph.api.context.FrontierHandle
import org.impulsegraph.api.context.GraphContext
import org.impulsegraph.api.context.GraphContextConfig
import org.impulsegraph.api.context.GraphSession
import org.impulsegraph.api.context.QueryLanguage
import org.impulsegraph.api.context.QueryParams
import org.impulsegraph.api.context.QueryResult
import org.impulsegraph.api.context.QueryWorkspace
import java.nio.file.Path

object ImpulseContexts {
    fun open(
        path: Path,
        config: GraphContextConfig = GraphContextConfig.defaults(),
    ): GraphContext = GraphContext.open(path, config)

    inline fun <T> withContext(
        path: Path,
        config: GraphContextConfig = GraphContextConfig.defaults(),
        block: (GraphContext) -> T,
    ): T = GraphContext.open(path, config).use(block)
}

class QueryParamsDsl {
    private val builder = QueryParams.builder()

    // --- Frontier / Node seeds ---

    fun bindNode(
        name: String,
        nodeId: Long,
    ) {
        builder.bindNode(name, nodeId)
    }

    fun bindNode(
        name: String,
        nodeId: NodeId,
    ) {
        builder.bindNode(name, nodeId.value)
    }

    fun bindNodes(
        name: String,
        nodeIds: LongArray,
    ) {
        builder.bindNodes(name, nodeIds)
    }

    fun bindNodes(
        name: String,
        nodeIds: IntArray,
    ) {
        builder.bindNodes(name, nodeIds)
    }

    fun bindNodes(
        name: String,
        nodeIds: Collection<Number>,
    ) {
        builder.bindNodes(name, nodeIds)
    }

    fun bindFrontier(
        name: String,
        frontier: FrontierHandle,
    ) {
        builder.bindFrontier(name, frontier)
    }

    fun bindBitset(
        name: String,
        bitset: ImpulseBitSet,
    ) {
        builder.bindBitset(name, bitset)
    }

    // --- Scalars ---

    fun bindBool(
        name: String,
        value: Boolean,
    ) {
        builder.bindBool(name, value)
    }

    fun bindInt(
        name: String,
        value: Int,
    ) {
        builder.bindInt(name, value)
    }

    fun bindLong(
        name: String,
        value: Long,
    ) {
        builder.bindLong(name, value)
    }

    fun bindFloat(
        name: String,
        value: Float,
    ) {
        builder.bindFloat(name, value)
    }

    fun bindDouble(
        name: String,
        value: Double,
    ) {
        builder.bindDouble(name, value)
    }

    fun bindDecimal64(
        name: String,
        value: Decimal64,
    ) {
        builder.bindDecimal64(name, value)
    }

    fun bindString(
        name: String,
        value: String,
    ) {
        builder.bindString(name, value)
    }

    // --- Comprehensive Typed Vectors ---

    fun bindBoolVector(
        name: String,
        values: BooleanArray,
    ) {
        builder.bindBoolVector(name, values)
    }

    fun bindIntVector(
        name: String,
        values: IntArray,
    ) {
        builder.bindIntVector(name, values)
    }

    fun bindLongVector(
        name: String,
        values: LongArray,
    ) {
        builder.bindLongVector(name, values)
    }

    fun bindFloatVector(
        name: String,
        values: FloatArray,
    ) {
        builder.bindFloatVector(name, values)
    }

    fun bindDoubleVector(
        name: String,
        values: DoubleArray,
    ) {
        builder.bindDoubleVector(name, values)
    }

    fun bindDecimal64Vector(
        name: String,
        values: Array<Decimal64>,
    ) {
        builder.bindDecimal64Vector(name, values)
    }

    fun bindDecimal64Vector(
        name: String,
        values: Collection<Decimal64>,
    ) {
        builder.bindDecimal64Vector(name, values)
    }

    fun bindStringVector(
        name: String,
        values: Array<String>,
    ) {
        builder.bindStringVector(name, values)
    }

    fun bindStringVector(
        name: String,
        values: Collection<String>,
    ) {
        builder.bindStringVector(name, values)
    }

    fun build(): QueryParams = builder.build()
}

inline fun queryParams(block: QueryParamsDsl.() -> Unit): QueryParams = QueryParamsDsl().apply(block).build()

// --- GraphContext Scoped Helpers ---

inline fun <T> GraphContext.withSession(block: (GraphSession) -> T): T = openSession().use(block)

inline fun <T> GraphContext.withWorkspace(block: (QueryWorkspace) -> T): T = allocateWorkspace().use(block)

// --- GraphContext Explicit Language Execution ---

inline fun GraphContext.impCypher(
    query: String,
    workspace: QueryWorkspace? = null,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return if (workspace != null) impCypher(query, built, workspace) else impCypher(query, built)
}

inline fun GraphContext.impK(
    script: String,
    workspace: QueryWorkspace? = null,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return if (workspace != null) impK(script, built, workspace) else impK(script, built)
}

inline fun GraphContext.impLog(
    program: String,
    workspace: QueryWorkspace? = null,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return if (workspace != null) impLog(program, built, workspace) else impLog(program, built)
}

inline fun GraphContext.impScheme(
    sexpr: String,
    workspace: QueryWorkspace? = null,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return if (workspace != null) impScheme(sexpr, built, workspace) else impScheme(sexpr, built)
}

// --- GraphSession Explicit Language Execution (Epoch-Pinned) ---

inline fun GraphSession.impCypher(
    query: String,
    workspace: QueryWorkspace? = null,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return if (workspace != null) impCypher(query, built, workspace) else impCypher(query, built)
}

inline fun GraphSession.impK(
    script: String,
    workspace: QueryWorkspace? = null,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return if (workspace != null) impK(script, built, workspace) else impK(script, built)
}

inline fun GraphSession.impLog(
    program: String,
    workspace: QueryWorkspace? = null,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return if (workspace != null) impLog(program, built, workspace) else impLog(program, built)
}

inline fun GraphSession.impScheme(
    sexpr: String,
    workspace: QueryWorkspace? = null,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return if (workspace != null) impScheme(sexpr, built, workspace) else impScheme(sexpr, built)
}

// --- Coroutines Async Execution (Pass a dedicated platform dispatcher for cold >RAM mmap files) ---

suspend fun GraphContext.impCypherAsync(
    query: String,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return withContext(dispatcher) { impCypher(query, built) }
}

suspend fun GraphContext.impKAsync(
    script: String,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return withContext(dispatcher) { impK(script, built) }
}

suspend fun GraphContext.impLogAsync(
    program: String,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return withContext(dispatcher) { impLog(program, built) }
}

suspend fun GraphContext.impSchemeAsync(
    sexpr: String,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    params: QueryParamsDsl.() -> Unit = {},
): QueryResult {
    val built = queryParams(params)
    return withContext(dispatcher) { impScheme(sexpr, built) }
}

fun GraphContext.pinImpCypher(
    query: String,
    paramTypes: Map<String, String> = emptyMap(),
) = pin(QueryLanguage.IMP_CYPHER, query, paramTypes)

fun GraphContext.pinImpK(
    script: String,
    paramTypes: Map<String, String> = emptyMap(),
) = pin(QueryLanguage.IMPK, script, paramTypes)

fun GraphContext.pinImpLog(
    program: String,
    paramTypes: Map<String, String> = emptyMap(),
) = pin(QueryLanguage.IMPLOG, program, paramTypes)

fun GraphContext.pinImpScheme(
    sexpr: String,
    paramTypes: Map<String, String> = emptyMap(),
) = pin(QueryLanguage.IMPSCHEME, sexpr, paramTypes)
