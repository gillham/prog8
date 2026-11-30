package prog8tests.ast

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import prog8.ast.StatementList
import prog8.ast.statements.AnonymousScope
import prog8.ast.statements.Label
import prog8.ast.statements.Statement
import prog8.code.core.Position

class TestStatementList: FunSpec({

    fun label(name: String) = Label(name, Position.DUMMY)

    /** searchSymbol through the index must give what the linear search over an ordinary list gives */
    fun shouldSearchLikeLinear(indexed: AnonymousScope, names: List<String>) {
        val linear = AnonymousScope(indexed.statements.toMutableList(), Position.DUMMY)
        for (name in names) {
            val found = indexed.searchSymbol(name)
            val expected = linear.searchSymbol(name)
            if (expected == null) found shouldBe null
            else found!! shouldBeSameInstanceAs expected
        }
    }

    test("finds the first definition in order, also in a nested scope that comes before a direct one") {
        val nested = AnonymousScope(StatementList(listOf(label("x"), label("y"))), Position.DUMMY)
        val first = label("a")
        val directX = label("x")
        val scope = AnonymousScope(StatementList(listOf(first, nested, directX, label("a"), label("z"))), Position.DUMMY)
        scope.searchSymbol("a")!! shouldBeSameInstanceAs first
        scope.searchSymbol("x")!! shouldBeSameInstanceAs nested.statements[0]
        scope.searchSymbol("nothing") shouldBe null
        shouldSearchLikeLinear(scope, listOf("a", "x", "y", "z", "nothing"))
    }

    test("the index follows additions, removals and replacements, and nested scopes are searched live") {
        val nested = AnonymousScope(StatementList(listOf(label("n1"))), Position.DUMMY)
        val list = StatementList(listOf(label("a"), label("b"), nested))
        val scope = AnonymousScope(list, Position.DUMMY)
        val names = listOf("a", "b", "c", "n1", "n2", "r")
        shouldSearchLikeLinear(scope, names)

        list.add(label("c"))
        shouldSearchLikeLinear(scope, names)
        scope.searchSymbol("c") shouldBe list.last()

        list.removeAt(0)
        scope.searchSymbol("a") shouldBe null
        shouldSearchLikeLinear(scope, names)

        val replacement: Statement = label("r")
        list[0] = replacement
        scope.searchSymbol("b") shouldBe null
        scope.searchSymbol("r")!! shouldBeSameInstanceAs replacement
        shouldSearchLikeLinear(scope, names)

        nested.statements.add(label("n2"))
        scope.searchSymbol("n2")!! shouldBeSameInstanceAs nested.statements.last()

        list.add(0, label("n2"))
        scope.searchSymbol("n2")!! shouldBeSameInstanceAs list[0]
        shouldSearchLikeLinear(scope, names)

        list.removeAll { it is Label && it.name == "n2" }
        list.clear()
        shouldSearchLikeLinear(scope, names)
    }
})
