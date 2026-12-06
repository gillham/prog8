package prog8.ast

import prog8.ast.expressions.Expression
import prog8.ast.expressions.IdentifierReference
import prog8.ast.expressions.InferredTypes
import prog8.ast.expressions.NumericLiteral
import prog8.ast.statements.*
import prog8.ast.walk.AstWalker
import prog8.ast.walk.IAstVisitor
import prog8.code.core.BaseDataType
import prog8.code.core.Encoding
import prog8.code.core.ICompilationTarget
import prog8.code.core.Position
import prog8.code.source.SourceCode


object ParentSentinel : Node {
    override val position = Position("~sentinel~", 0, 0, 0)
    override var parent: Node = this
    override fun linkParents(parent: Node) {}
    override fun replaceChildNode(node: Node, replacement: Node) {
        replacement.parent = this
    }

    override fun copy(): Node = throw FatalAstException("should never duplicate a ParentSentinel")
    override fun referencesIdentifier(nameInSource: List<String>): Boolean = false
}


interface IFunctionCall {
    var target: IdentifierReference
    val args: MutableList<Expression>
    val position: Position
    var parent: Node             // will be linked correctly later (late init)
}

val IFunctionCall.isMemoryCall: Boolean
    get() = target.nameInSource == listOf("memory")

val IFunctionCall.isMemoryRefCall: Boolean
    get() = target.nameInSource == listOf("memory__ref")

interface IStatementContainer {
    val statements: MutableList<Statement>

    fun remove(stmt: Statement) {
        if(!statements.remove(stmt))
            throw FatalAstException("stmt to remove wasn't found in scope")
    }

    fun getAllLabels(label: String): List<Label> {
        val result = mutableListOf<Label>()

        fun find(scope: IStatementContainer) {
            scope.statements.forEach {
                when(it) {
                    is Label -> result.add(it)
                    is IStatementContainer -> find(it)
                    is IfElse -> {
                        find(it.truepart)
                        find(it.elsepart)
                    }
                    is UntilLoop -> find(it.body)
                    is RepeatLoop -> find(it.body)
                    is WhileLoop -> find(it.body)
                    is When -> it.choices.forEach { choice->find(choice.statements) }
                    else -> { /* do nothing */ }
                }
            }
        }

        find(this)
        return result
    }

    fun indexOfChild(stmt: Statement): Int {
        val idx = statements.indexOfFirst { it===stmt }
        if(idx>=0)
            return idx
        else
            throw FatalAstException("attempt to find a non-child")
    }

    fun isEmpty(): Boolean = statements.isEmpty()
    fun isNotEmpty(): Boolean = statements.isNotEmpty()

    fun searchSymbol(name: String): Statement? {
        val list = statements
        if (list is StatementList)
            return list.searchSymbol(name)
        for (stmt in list) {
            if (definesSymbol(stmt, name))
                return stmt
            val found = searchNestedSymbol(stmt, name)
            if (found != null)
                return found
        }
        return null
    }

    fun hasReturnStatement(): Boolean {
        fun hasReturnStatement(stmt: Statement): Boolean = when(stmt) {
            is AnonymousScope -> stmt.statements.any { hasReturnStatement(it) }
            is ForLoop -> stmt.body.hasReturnStatement()
            is IfElse -> stmt.truepart.hasReturnStatement() || stmt.elsepart.hasReturnStatement()
            is WhileLoop -> stmt.body.hasReturnStatement()
            is RepeatLoop -> stmt.body.hasReturnStatement()
            is UntilLoop -> stmt.body.hasReturnStatement()
            is When -> stmt.choices.any { it.statements.hasReturnStatement() }
            is ConditionalBranch -> stmt.truepart.hasReturnStatement() || stmt.elsepart.hasReturnStatement()
            is UnrollLoop -> stmt.body.hasReturnStatement()
            is Defer -> stmt.scope.hasReturnStatement()
            is Return -> true
            else -> false
        }

        return statements.any { hasReturnStatement(it) }
    }

    fun hasDeferStatement(): Boolean {
        fun hasDeferStatement(stmt: Statement): Boolean = when(stmt) {
            is AnonymousScope -> stmt.statements.any { hasDeferStatement(it) }
            is ForLoop -> stmt.body.hasDeferStatement()
            is IfElse -> stmt.truepart.hasDeferStatement() || stmt.elsepart.hasDeferStatement()
            is WhileLoop -> stmt.body.hasDeferStatement()
            is RepeatLoop -> stmt.body.hasDeferStatement()
            is UntilLoop -> stmt.body.hasDeferStatement()
            is When -> stmt.choices.any { it.statements.hasDeferStatement() }
            is ConditionalBranch -> stmt.truepart.hasDeferStatement() || stmt.elsepart.hasDeferStatement()
            is UnrollLoop -> stmt.body.hasDeferStatement()
            is Defer -> true
            else -> false
        }

        return statements.any { hasDeferStatement(it) }
    }

    val allDefinedSymbols: Sequence<Pair<String, Statement>>
        get() {
            return statements.asSequence().filterIsInstance<INamedStatement>().map { Pair(it.name, it as Statement) }
        }
}

private fun definesSymbol(stmt: Statement, name: String): Boolean = when (stmt) {
    is VarDecl -> stmt.name == name || stmt.names.contains(name)
    is INamedStatement -> stmt.name == name
    is Alias -> stmt.alias == name
    else -> false
}

private fun hasNestedSymbols(stmt: Statement): Boolean = when (stmt) {
    is When, is AnonymousScope, is Defer, is IfElse, is ForLoop, is RepeatLoop, is WhileLoop, is UntilLoop, is ConditionalBranch -> true
    else -> false
}

private fun searchNestedSymbol(stmt: Statement, name: String): Statement? = when (stmt) {
    is When -> stmt.choices.firstNotNullOfOrNull { it.statements.searchSymbol(name) }
    is AnonymousScope -> stmt.searchSymbol(name)
    is Defer -> stmt.scope.searchSymbol(name)
    is IfElse -> stmt.truepart.searchSymbol(name) ?: stmt.elsepart.searchSymbol(name)
    is ForLoop -> stmt.body.searchSymbol(name)
    is RepeatLoop -> stmt.body.searchSymbol(name)
    is WhileLoop -> stmt.body.searchSymbol(name)
    is UntilLoop -> stmt.body.searchSymbol(name)
    is ConditionalBranch -> stmt.truepart.searchSymbol(name) ?: stmt.elsepart.searchSymbol(name)
    // NOTE: when other nodes containing AnonymousScope are introduced, these should be added here as well to look into!
    else -> null
}

/**
 * A statement list that indexes the names its own statements define, so that [IStatementContainer.searchSymbol]
 * doesn't scan it for every lookup. The index is rebuilt after any change to the list; nested scopes are searched live.
 */
class StatementList(statements: Collection<Statement> = emptyList()) : ArrayList<Statement>(statements) {
    private var replacements = 0
    private var indexedVersion = -1
    private val firstByName = HashMap<String, Int>()
    private var nestedPositions = IntArray(0)

    // ArrayList.set doesn't count as a modification
    override fun set(index: Int, element: Statement): Statement {
        replacements++
        return super.set(index, element)
    }

    private fun rebuildIndex() {
        firstByName.clear()
        val nested = mutableListOf<Int>()
        for ((index, stmt) in this.withIndex()) {
            when (stmt) {
                is VarDecl -> {
                    firstByName.putIfAbsent(stmt.name, index)
                    for (name in stmt.names) firstByName.putIfAbsent(name, index)
                }
                is INamedStatement -> firstByName.putIfAbsent(stmt.name, index)
                is Alias -> firstByName.putIfAbsent(stmt.alias, index)
                else -> if (hasNestedSymbols(stmt)) nested += index
            }
        }
        nestedPositions = nested.toIntArray()
        indexedVersion = modCount + replacements
    }

    /** the same result as the linear search: the first statement in order that defines [name], here or nested */
    fun searchSymbol(name: String): Statement? {
        if (indexedVersion != modCount + replacements)
            rebuildIndex()
        val direct = firstByName[name] ?: Int.MAX_VALUE
        for (position in nestedPositions) {
            if (position > direct)
                break
            val found = searchNestedSymbol(this[position], name)
            if (found != null)
                return found
        }
        return if (direct == Int.MAX_VALUE) null else this[direct]
    }
}

interface INameScope: IStatementContainer, INamedStatement {
    fun subScope(name: String): INameScope?  = statements.firstOrNull { it is INameScope && it.name==name } as? INameScope

    fun lookup(name: String): Statement? = lookupUnqualified(name)

    fun lookup(scopedName: List<String>) : Statement? {
        return if(scopedName.size>1)
            lookupQualified(scopedName)
        else {
            lookupUnqualified(scopedName[0])
        }
    }

    private fun lookupQualified(scopedName: List<String>): Statement? {
        return lookupQualified(scopedName, mutableSetOf())
    }

    private fun lookupQualified(scopedName: List<String>, visitedAliases: MutableSet<String>): Statement? {
        val localSymbol = this.searchSymbol(scopedName[0]) ?: this.lookupUnqualified(scopedName[0])

        // Resolve alias by combining its target with remaining path parts
        if(localSymbol is Alias) {
            // Detect alias loops
            val aliasKey = localSymbol.alias + "->" + localSymbol.target.nameInSource.joinToString(".")
            if(aliasKey in visitedAliases) {
                return null  // alias loop detected
            }
            visitedAliases.add(aliasKey)

            val combinedName = localSymbol.target.nameInSource + scopedName.drop(1)
            return lookupQualified(combinedName, visitedAliases)
        }

        val fieldRef = searchStructFieldRef(localSymbol, scopedName.drop(1))
        if(fieldRef!=null)
            return fieldRef

        // a scoped name refers to a name in another namespace, and always starts from the root.
        for(module in (this as Node).definingModule.program.modules) {
            val block = module.searchSymbol(scopedName[0])
            if(block!=null) {
                var statement = block
                for((idx, name) in scopedName.drop(1).withIndex()) {
                    val symbol = (statement as? IStatementContainer)?.searchSymbol(name)
                    if(symbol==null) {
                        val fieldRef = searchStructFieldRef(statement, scopedName.drop(idx+1))
                        if(fieldRef!=null)
                            return fieldRef
                    }
                    statement = symbol
                }
                return statement
            }
        }
        return null
    }

    fun searchStructFieldRef(localSymbol: Statement?, scopedName: List<String>): StructFieldRef? {
        if(localSymbol is VarDecl && (localSymbol.datatype.isPointer || localSymbol.datatype.isStructInstance)) {
            var struct = localSymbol.datatype.subType
            if(struct==null && localSymbol.datatype.subTypeFromAntlr!=null) {
                // the antlr-injected type ref wasn't yet translated, do the lookup here
                struct = localSymbol.definingScope.lookup(localSymbol.datatype.subTypeFromAntlr!!) as? StructDecl
            }
            if(struct!=null) {
                for ((idx, field) in scopedName.withIndex()) {
                    val fieldDef = (struct as? StructDecl)?.getField(field) ?:
                        return null
                    if (idx == scopedName.size - 1) {
                        // was last path element
                        val pointer = IdentifierReference(localSymbol.scopedName + scopedName, localSymbol.position)
                        val ref = StructFieldRef(pointer, struct, fieldDef, localSymbol.position)
                        ref.linkParents(this as Node)
                        return ref
                    }
                    val fieldDt = fieldDef.type
                    struct = fieldDt.subType
                    if(struct==null && fieldDt.subTypeFromAntlr!=null) {
                        // the antlr-injected type ref wasn't yet translated, do the lookup here
                        struct = localSymbol.definingScope.lookup(fieldDt.subTypeFromAntlr!!) as? StructDecl
                    }
                    if(struct==null)
                        return null
                }
            }
        }
        return null
    }

    private fun lookupUnqualified(name: String): Statement? {
        val builtinFunctionsNames = (this as Node).definingModule.program.builtinFunctions.names
        if(name in builtinFunctionsNames) {
            // builtin functions always exist, return a dummy placeholder for them
            val builtinPlaceholder = Label("builtin::$name", this.position)
            builtinPlaceholder.parent = ParentSentinel
            return builtinPlaceholder
        }

        // search for the unqualified name in the current scope (and possibly in any anonymousscopes it may contain)
        var statementScope = this
        while(statementScope !is GlobalNamespace) {
            val symbol = statementScope.searchSymbol(name)
            if(symbol!=null)
                return symbol
            else
                statementScope = (statementScope as Node).definingScope
        }

        // still not found, maybe it is a symbol in another module
        for(module in (this as Node).definingModule.program.modules) {
            val stmt = module.searchSymbol(name)
            if(stmt!=null)
                return stmt
        }

        return null
    }

//    private fun getNamedSymbol(name: String): Statement? =
//        statements.singleOrNull { it is INamedStatement && it.name==name }

    val containsCodeOrVars get() = statements.any { it !is Directive || it.directive == "%asminclude" || it.directive == "%asm" }
    val containsNoCodeNorVars get() = !containsCodeOrVars
}


interface Node {
    val position: Position
    var parent: Node             // will be linked correctly later (late init)
    fun linkParents(parent: Node)

    val definingModule: Module
        get() {
            if (this is Module)
                return this
            return findParentNode<Module>(this)!!
        }

    val definingSubroutine: Subroutine? get() = findParentNode<Subroutine>(this)

    val definingScope: INameScope
        get() {
            val scope = findParentNode<INameScope>(this)
            if (scope != null) {
                return scope
            }
            if (this is Label && this.name.startsWith("builtin::")) {
                return BuiltinFunctionScopePlaceholder
            }
            if (this is GlobalNamespace)
                return this
            throw FatalAstException("scope missing from $this")
        }

    val definingBlock: Block
        get() {
            if (this is Block)
                return this
            return findParentNode<Block>(this)!!
        }

    val containingStatement: Statement
        get() {
            if (this is Statement)
                return this
            return findParentNode<Statement>(this)!!
        }

    fun replaceChildNode(node: Node, replacement: Node)
    fun copy(): Node
    fun referencesIdentifier(nameInSource: List<String>): Boolean
}


// find the parent node of a specific type or interface
// (useful to figure out in what namespace/block something is defined, etc.)
inline fun <reified T> findParentNode(node: Node): T? {
    var candidate = node.parent
    while(candidate !is T && candidate !is ParentSentinel)
        candidate = candidate.parent
    return if(candidate is ParentSentinel)
        null
    else
        candidate as T
}


open class Module(final override val statements: MutableList<Statement>,
                  final override val position: Position,
                  val source: SourceCode
) : Node, INameScope {

    override lateinit var parent: Node
    lateinit var program: Program

    override val name = source.origin
        .substringBeforeLast(".")
        .substringAfterLast("/")
        .substringAfterLast("\\")

    val loadAddress: Pair<UInt, Position>? by lazy {
        val address = (statements.singleOrNull { it is Directive && it.directive == "%address" } as? Directive)
        if(address==null || address.args.single().int==null)
            null
        else
            Pair(address.args.single().int!!, address.position)
    }

    val memtopAddress: Pair<UInt, Position>? by lazy {
        val address = (statements.singleOrNull { it is Directive && it.directive == "%memtop" } as? Directive)
        if(address==null || address.args.single().int==null)
            null
        else
            Pair(address.args.single().int!!, address.position)
    }

    val varsAddress: Pair<UInt, Position>? by lazy {
        val address = (statements.singleOrNull { it is Directive && it.directive == "%varsaddress" } as? Directive)
        if(address==null || address.args.single().int==null)
            null
        else
            Pair(address.args.single().int!!, address.position)
    }

    override fun linkParents(parent: Node) {
        require(parent is GlobalNamespace)
        this.parent = parent
        statements.forEach {it.linkParents(this)}
    }

    override val definingScope: INameScope
        get() = program.namespace
    override fun replaceChildNode(node: Node, replacement: Node) {
        require(node is Statement && replacement is Statement)
        val idx = statements.indexOfFirst { it===node }
        statements[idx] = replacement
        replacement.parent = this
    }

    override fun copy(): Node = throw NotImplementedError("no support for duplicating a Module")

    override fun toString() = "Module(name=$name, pos=$position, lib=${isLibrary})"
    override fun referencesIdentifier(nameInSource: List<String>): Boolean = statements.any { it.referencesIdentifier(nameInSource) }
    fun options() = statements.filter { it is Directive && it.directive == "%option" }.flatMap { (it as Directive).args }.mapTo(mutableSetOf()) { it.string!! }

    fun accept(visitor: IAstVisitor) = visitor.visit(this)
    fun accept(visitor: AstWalker, parent: Node) = visitor.visit(this, parent)

    val textEncoding: Encoding by lazy {
        val encoding = statements.singleOrNull { it is Directive && it.directive == "%encoding" } as? Directive
        if(encoding!=null)
            Encoding.entries.firstOrNull { it.prefix==encoding.args[0].string } ?: program.target.defaultEncoding       // invalid encoding will be noticed by ast checker error message
        else
            program.target.defaultEncoding
    }

    val isLibrary get() = source.isFromLibrary
}


class GlobalNamespace(val modules: MutableList<Module>): Node, INameScope {
    override val name = "<<<global>>>"
    override val position = Position("~global~", 0, 0, 0)
    override val statements = mutableListOf<Statement>()        // not used
    override var parent: Node = ParentSentinel

    override fun copy(): Node = throw NotImplementedError("no support for duplicating a GlobalNamespace")

    override fun lookup(scopedName: List<String>): Statement? {
        throw NotImplementedError("use lookup on actual ast node instead")
    }

    override fun linkParents(parent: Node) {
        modules.forEach { it.linkParents(this) }
    }

    override fun replaceChildNode(node: Node, replacement: Node) {
        throw FatalAstException("cannot replace anything in the namespace")
    }

    override fun referencesIdentifier(nameInSource: List<String>): Boolean = modules.any { it.referencesIdentifier(nameInSource) }
}

internal object BuiltinFunctionScopePlaceholder : INameScope {
    override val name = "<<builtin-functions-scope-placeholder>>"
    override val statements = mutableListOf<Statement>()
}


fun defaultZero(dt: BaseDataType, position: Position, target: ICompilationTarget) = when(dt) {
    BaseDataType.BOOL -> NumericLiteral(BaseDataType.BOOL, 0.0,  position)
    BaseDataType.UBYTE -> NumericLiteral(BaseDataType.UBYTE, 0.0,  position)
    BaseDataType.BYTE -> NumericLiteral(BaseDataType.BYTE, 0.0,  position)
    BaseDataType.UWORD, BaseDataType.STR -> NumericLiteral(BaseDataType.UWORD, 0.0, position)
    BaseDataType.WORD -> NumericLiteral(BaseDataType.WORD, 0.0, position)
    BaseDataType.LONG -> NumericLiteral(BaseDataType.LONG, 0.0, position)
    BaseDataType.QUAD -> NumericLiteral(BaseDataType.QUAD, 0.0, position)
    BaseDataType.UQUAD -> NumericLiteral(BaseDataType.UQUAD, 0.0, position)
    BaseDataType.FLOAT -> NumericLiteral(BaseDataType.FLOAT, 0.0, position)
    BaseDataType.POINTER -> NumericLiteral(target.pointerBaseType, 0.0, position)
    else -> throw FatalAstException("can only determine default zero value for a numeric type, not for $dt at $position")
}

fun defaultZero(idt: InferredTypes.InferredType, position: Position, target: ICompilationTarget) = defaultZero(idt.getOrUndef().base, position, target)
