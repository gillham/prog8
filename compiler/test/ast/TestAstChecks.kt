package prog8tests.ast

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import prog8.ast.expressions.NumericLiteral
import prog8.ast.printSymbols
import prog8.ast.statements.Assignment
import prog8.ast.statements.Subroutine
import prog8.ast.statements.VarDecl
import prog8.code.StExtSub
import prog8.code.SymbolTableMaker
import prog8.code.ast.PtAsmSub
import prog8.code.ast.PtFunctionCall
import prog8.code.ast.printAst
import prog8.code.core.BaseDataType
import prog8.code.core.DataType
import prog8.code.core.RegisterOrStatusflag
import prog8.code.target.Amiga500Target
import prog8.code.target.C64Target
import prog8.code.target.Cx16Target
import prog8.code.target.LlvmTarget
import prog8.code.target.Qemu68kTarget
import prog8.code.target.VMTarget
import prog8.compiler.astprocessing.SimplifiedAstMaker
import prog8.code.target.*
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText
import java.io.ByteArrayOutputStream
import java.io.PrintStream


class TestAstChecks: FunSpec({

    val outputDir = tempdir().toPath()

    test("conditional expression w/float works") {
        val text = """
            %import floats
            main {
                sub start() {
                    uword xx
                    if xx+99.99 == xx+1.234 {
                        xx++
                    }
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), true, text, outputDir, writeAssembly = true, errors=errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.size shouldBe 2
        errors.infos[0] shouldContain "converted to float"
        errors.infos[1] shouldContain "converted to float"
    }

    test("can't assign label or subroutine without using address-of") {
        val text = """
            main {
                sub start() {
            
            label:
                    uword @shared addr
                    addr = label
                    addr = thing
                    addr = &label
                    addr = &thing
                }
            
                sub thing() {
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(C64Target(), true, text, outputDir, writeAssembly = true, errors=errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain ":7:28: invalid assignment value"
        errors.errors[1] shouldContain ":8:28: invalid assignment value"
    }

    test("can't do str or array expression without using address-of") {
        val text = """
            main {
                sub start() {
                    ubyte[] array = [1,2,3,4]
                    str s1 = "test"
                    ubyte ff = 1
                    print(s1+ff)
                    print(array+ff)
                    print_uwhex(s1+ff, true)
                    print_uwhex(array+ff, true)
                }
                
                sub print(str s) { cx16.r0++ }
                sub print_uwhex(uword w, bool prefix) { cx16.r0++ }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.filter { it.contains("missing &") }.size shouldBe 4
    }

    test("str or array expression with address-of") {
        val text = """
            main {
                sub start() {
                    ubyte[] array = [1,2,3,4]
                    str s1 = "test"
                    bool bb1, bb2
                    ubyte ff = 1
                    print(&s1+ff)
                    print(&array+ff)
                    print_uwhex(&s1+ff, true)
                    print_uwhex(&array+ff, true)
                    ; also good:
                    bb1 = (s1 == "derp")
                    bb2 = (s1 != "derp")
                }

                sub print(str s) { cx16.r0++ }
                sub print_uwhex(uword w, bool prefix) { cx16.r0++ }
            }
            """
        compileText(C64Target(), false, text, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("const is not allowed on arrays") {
        val text = """
            main {
                sub start() {
                    const ubyte[5] a = [1,2,3,4,5]
                    a[2]=42
                }
            }
        """
        compileText(C64Target(), true, text, outputDir, writeAssembly = false) shouldBe null
    }

    test("array indexing is not allowed on a memory mapped variable") {
        val text = """
            main {
                sub start() {
                    &ubyte a = 10000
                    cx16.r0L = a[4]
                    a[4] = cx16.r1L
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), true, text, outputDir, writeAssembly = true, errors=errors)
        errors.errors.size shouldBe 2
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain "indexing requires"
        errors.errors[1] shouldContain "indexing requires"
    }

    test("unicode in identifier names is working") {
        val text = """
%import floats

main {
    ubyte приблизительно = 99
    ubyte นี่คือตัวอักษรภาษาไท = 42
    
    sub start() {
        str knäckebröd = "crunchy"  ; with composed form
        prt(knäckebröd)             ; with decomposed form
        printf(2*floats.π)
    }

    sub prt(str message) {
        приблизительно++
    }

    sub printf(float fl) {
        นี่คือตัวอักษรภาษาไท++
    }
}"""
        compileText(C64Target(), false, text, outputDir, writeAssembly = true)  shouldNotBe null
        compileText(Cx16Target(), false, text, outputDir, writeAssembly = true)  shouldNotBe null
        compileText(VMTarget(), false, text, outputDir, writeAssembly = true)  shouldNotBe null
    }

    test("memory-mapped single pointer is allowed") {
        val text = """
            main {
                &^^ubyte p1 = 4000
                sub start() {
                    p1^^ = 10
                }
            }
        """
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), true, text, outputDir, writeAssembly = false, errors=errors) shouldNotBe null
    }

    test("memory-mapped pointer arrays are disallowed") {
        val text = """
            main {
                &^^ubyte[2] arr = $1000
                sub start() {
                    arr[0]^^ = 10
                }
            }
        """
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), true, text, outputDir, writeAssembly = false, errors=errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "pointer arrays cannot be memory-mapped"
    }

    test("return with a statement instead of a value is a syntax error") {
        val src="""
main {

    sub invalid() {
        return cx16.r0++
    }

    sub start() {
        invalid()
    }
}"""
        val errors=ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "statement"
    }

    test("redefined variable name in single declaration is reported") {
        val src="""
main {
    sub start() {
        const ubyte count=11
        cx16.r0++
        ubyte count = 88        ; redefinition
        cx16.r0 = count
    }
}"""
        val errors=ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "name conflict"

        errors.clear()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "name conflict"
    }

    test("redefined variable name in multi declaration is reported") {
        val src="""
main {
    sub start() {
        ubyte i
        i++
        ubyte i, j              ; redefinition
        i++
        j++
    }
}
"""
        val errors=ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "name conflict"

        errors.clear()
        compileText(C64Target(), true, src, outputDir, writeAssembly = false, errors=errors)  shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "name conflict"
    }

    test("various range datatype checks allow differences in type") {
        val src="""
main {
    sub func() -> ubyte {
        cx16.r0++
        return cx16.r0L
    }

    sub start() {
        bool[256] @shared cells
        word starw
        byte bb
        uword uw
        ubyte ub

        starw = (240-64 as word) + func()

        for starw in 50 downto 10  {
            cx16.r0++
        }
        for starw in cx16.r0L downto 10  {
            cx16.r0++
        }

        for ub in 0 to len(cells)-1 {
            cx16.r0++
        }
        for ub in cx16.r0L to len(cells)-1 {
            cx16.r0++
        }
        for bb in 50 downto 10  {
            cx16.r0++
        }
        for bb in cx16.r0sL downto 10  {
            cx16.r0++
        }

        for starw in 500 downto 10  {
            cx16.r0++
        }
        for uw in 50 downto 10 {
            cx16.r0++
        }
        for uw in 500 downto 10 {
            cx16.r0++
        }
    }
}"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
        compileText(C64Target(), true, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("typed for loop with untyped existing variable is ok") {
        val src = """
main {
    sub start() {
        ubyte w
        for w in "derp" {
        }
    }
}
"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("typed for loop allows widening iterable elements") {
        val src = """
main {
    sub start() {
        ubyte[] values = [1, 2, 3]
        for word w in values {
        }
        for long l in values {
        }
    }
}
"""
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldNotBe null
    }

    test("reg params cannot be statusflag") {
        val src="""
main {
    sub start() {
        faulty(false)
    }

    sub faulty(bool flag @Pc) {
        cx16.r0++
    }
}"""

        // the syntax error is actually thrown by the parser, so we cannot catch it, but we know that there may not be a compilation result
        compileText(C64Target(), false, src, outputDir, writeAssembly = false) shouldBe null
    }

    test("reg params cannot be cpu register") {
        val src="""
main {
    sub start() {
        faulty(42)
    }

    sub faulty(byte arg @Y) {
        arg++
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "can only use R0-R15"
    }

    test("reg params must be all different") {
        val src="""
main {
    sub start() {
        faulty3(9999,55)
    }

    sub faulty3(uword arg @R1, ubyte arg2 @R1) {
        arg += arg2
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "register is used multiple times"
    }

    test("reg params R0-R15 are ok") {
        val src="""
main {
    sub start() {
        foo(42)
        bar(9999,55)
        bar2(9999999)
    }

    sub foo(ubyte arg @R2) {
        arg++
    }

    sub bar(uword arg @R0, ubyte arg2 @R1) {
        arg += arg2
    }
    
    sub bar2(long arg @R14R15) {
        arg++
    }
}"""

        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, writeAssembly = true, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 3
        errors.warnings[0] shouldContain "footgun"
        errors.warnings[1] shouldContain "footgun"
        errors.warnings[2] shouldContain "footgun"

        errors.clear()
        compileText(VMTarget(), false, src, outputDir, writeAssembly = true, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 3
        errors.warnings[0] shouldContain "footgun"
        errors.warnings[1] shouldContain "footgun"
        errors.warnings[2] shouldContain "footgun"
    }

    test("m68k misaligned struct fields get a footgun warning") {
        val src = """
main {
    struct S {
        ubyte a
        uword b
        ubyte c
        long d
        ubyte[2] e
        uword[2] f
        ubyte g
        word h
    }
    sub start() { }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Amiga500Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 2
        errors.warnings[0] shouldContain "footgun"
        errors.warnings[0] shouldContain "'b'"
        errors.warnings[0] shouldContain "odd offset 1"
        errors.warnings[1] shouldContain "'h'"
        errors.warnings[1] shouldContain "odd offset 15"

        errors.clear()
        compileText(Qemu68kTarget(), false, src, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.warnings.size shouldBe 2

        errors.clear()
        compileText(C64Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.warnings.size shouldBe 0

        errors.clear()
        compileText(Amiga500Target(), false, src, outputDir, errors = errors, writeAssembly = false, ignoreFootguns = true) shouldNotBe null
        errors.warnings.size shouldBe 0
    }

    test("m68k odd-sized struct arrays get a footgun warning") {
        val src = """
main {
    struct Item { uword a  ubyte b }
    struct Bytes { ubyte[3] b }
    Item[4] items
    Item[1] single
    Bytes[4] bytes
    sub start() { }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Amiga500Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.size shouldBe 1
        errors.warnings[0] shouldContain "footgun"
        errors.warnings[0] shouldContain "'items'"
        errors.warnings[0] shouldContain "'Item'"
    }

    test("slow direct memory stores are warned, fast forms are not") {
        val src = $$"""
            %zeropage basicsafe
            main {
                sub start() {
                    uword @shared word_offset = 7
                    ubyte @shared byte_offset = 7
                    uword @requirezp zp_cursor = $2000
                    uword @shared @nozp non_zp_cursor = $2100

                    @(1024 + word_offset) = 42
                    @(1024 + byte_offset) = 43
                    @(zp_cursor) = 48
                    @(zp_cursor + 4) = 44
                    @(zp_cursor + byte_offset) = 45
                    @(non_zp_cursor + byte_offset) = 46
                    @(zp_cursor + word_offset) = 47
                    @(byte_offset + word_offset) = 48
                    @(byte_offset + non_zp_cursor) = 49
                    @(non_zp_cursor + word_offset) = 50
                }
            }
        """.trimIndent()

        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.count { "slow store" in it } shouldBe 2
    }

    test("slow store with a constant on the right is warned") {
        val src = $$"""
            %zeropage basicsafe
            main {
                sub start() {
                    uword @shared @nozp word_offset = 7
                    ubyte @shared byte_offset = 3
                    uword @requirezp zp_cursor = $2000
                    @(word_offset + 4) = 1
                    @(byte_offset + 1024) = 2
                    @(1024 + 5) = 3
                    @(zp_cursor + 4) = 4
                }
            }
        """.trimIndent()

        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.count { "slow store" in it } shouldBe 1
    }

    test("reg params R0-R15 cannot be used for invalid types") {
        val src="""
main {
    sub func(str value @R1) {
        return
    }

    sub start() {
        func(true)
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain "requires integer or boolean type"
    }

    test("missing address of in expression operand") {
        val src="""
main {
    sub start() {
        str name = "foo"
        cx16.r0 =  name+2
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain "missing &"
    }

    test("can't use uword[] as a parameter type give clear error") {
        val src="""
main {
    sub start() {
        uword[] @nosplit array = [1111,2222]
        funcw1(array)
        funcw1([1111,2222])
        funcw2(array)
        funcw2([1111,2222])
        funcb([11,22])
    }

    sub funcw1(uword[] ptr) {
        ; error
    }

    sub funcw2(uword ptr) {
        ; ok
    }

    sub funcb(ubyte[] ptr) {
        ; ok
    }
}
"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 3
        errors.warnings.size shouldBe 0
        errors.errors[0] shouldContain  ":5:16: argument 1 type mismatch"
        errors.errors[1] shouldContain  ":6:16: argument 1 type mismatch"
        errors.errors[2] shouldContain  ":12:16: this pass-by-reference type can't be used as a parameter type"
    }

    test("proper type checking for multi-value assigns") {
        val src="""
main {
    sub start() {
        bool bb
        ubyte ub
        uword uw
        uw, void = thing2()
        uw, bb = thing2()
        uw, ub = thing2()
    }

    asmsub thing2() -> ubyte @A, bool @Pc {
        %asm {{
            rts
        }}
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, src, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain  "bool doesn't match target type ubyte"
    }

    test("multi assigns with too few result values from the function") {
        val src="""
main {
    sub start() {
        ubyte @shared x,y,z
        x,y,z = sys.progend()
        ubyte @shared k,l,m = sys.progend()
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), optimize=true, src, outputDir, writeAssembly=false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors[0] shouldContain "too few values: expected 3 got 1"
        errors.errors[1] shouldContain "too few values: expected 3 got 1"
    }

    test("correct errors for wrong string initialization value") {
        val src="""
main {

    sub start() {
        str minString1 = 1234
        str minString2 = func()
    }

    sub func() -> str {
        return "zz"
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), optimize=false, src, outputDir, writeAssembly=false, errors = errors) shouldBe null
        errors.errors.size shouldBe 3
        errors.errors[0] shouldContain "value type uword doesn't match target type str"
        errors.errors[1] shouldContain "string var must be initialized with a string literal"
        errors.errors[2] shouldContain "string var must be initialized with a string literal"
    }

    test("cannot assign strings by-value") {
        val src="""
main {

    sub start() {
        str n1 = "irmen"
        str n2 = "de jong 12345"

        n1 = n2
        n1 = "zsdfzsdf"
        n1 = 0
        n2 = 9999

        void foo(n1)
    }

    sub foo(str arg) -> str {
        arg = "bar"
        arg = 0
        arg = 9999
        return arg
    }
}"""

        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), optimize=false, src, outputDir, writeAssembly=false, errors = errors) shouldBe null
        errors.errors.size shouldBe 4
        errors.errors[0] shouldContain ":8:9: cannot assign to string"
        errors.errors[1] shouldContain ":9:9: cannot assign to string"
        errors.errors[2] shouldContain ":10:9: cannot assign to string"
        errors.errors[3] shouldContain ":11:9: cannot assign to string"
    }

    test("if expression with and without then keyword") {
        val src="""
main {
    sub start() {
        cx16.r0L = if cx16.r1L==42 then 1 else 0
        cx16.r1L = if cx16.r2L==42  1 else 0
        cx16.r0L = if_cs then 1 else 0
        cx16.r1L = if_cs   1 else 0
    }
}"""
        compileText(Cx16Target(), optimize=false, src, outputDir, writeAssembly=false).shouldNotBeNull()
    }

    test("float consts without float option enable is ok") {
        val src="""
main {
    const float zz = 3.33
    sub start() {
        uword @shared tmp = (zz+zz) as uword
        cx16.r0++
    }
}"""
        compileText(C64Target(), optimize=false, src, outputDir) shouldNotBe null
    }

    test("empty enum declaration should give error") {
        val src="""
            main {
                enum Color {
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "enumeration must contain at least one member"
    }

    test("empty struct declaration should give error") {
        val src="""
            main {
                struct Node {
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "struct must contain at least one field"
    }

    test("empty union declaration should give error") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    union U {
    }
    sub start() { }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, errors, false)
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "union must have at least one field"
    }

    test("union initializer with values is rejected") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    union U { ubyte b }
    sub start() {
        ^^U u = [1]
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, errors, false)
        errors.errors.any { it.contains("union cannot be statically initialized with values") } shouldBe true
    }

    test("union named-field initialization is rejected") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    union U { ubyte b }
    sub start() {
        ^^U u = ^^U:[b=1]
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, errors, false)
        errors.errors.any { it.contains("named-field initialization is not supported for unions") } shouldBe true
    }

    test("unknown field on union gives normal error") {
        val src = """
%zeropage basicsafe
%option no_sysinit
main {
    union U { ubyte b }
    sub start() {
        ^^U u = []
        u.x = 1
    }
}"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, src, outputDir, errors, false)
        errors.errors.any { it.contains("unknown field 'x'") } shouldBe true
    }

    test("comma in array index should give friendly error") {
        val src = """
            main {
                sub start() {
                    ubyte[5,20] matrix
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.printedErrors.any { it.contains("[rows][cols]") } shouldBe true
    }

    test("struct initializer with array literals") {
        val src = """
            main {
                struct Node {
                    ubyte a
                    bool flag
                    str name
                }
                
                sub start() {
                    Node n = ^^Node:[1, [1], [42,43,44]]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors.size shouldNotBe 0
        errors.errors.any { it.contains("Array literal passed to scalar field 'flag'") } shouldBe true
        errors.errors.any { it.contains("invalid number of arguments; make sure str fields are initialized with a string literal and nothing else") } shouldBe true
    }

    test("struct initializer with array literals for str field") {
        val src = """
            main {
                struct Node {
                    str name
                }
                
                sub start() {
                    Node n = ^^Node:[ [1,2,3] ]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        
        val expectedMessage = "invalid number of arguments; make sure str fields are initialized with a string literal"
        val found = errors.errors.any { it.contains(expectedMessage) }
        
        found shouldBe true
    }

    test("struct field with empty array size should give error") {
        val src = """
            main {
                struct Node {
                    ubyte[] data
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.printedErrors.any { it.contains("array field must have a specified size") } shouldBe true
    }

    test("struct field with 2D array should give error") {
        val src = """
            main {
                struct Node {
                    ubyte[4][2] data
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.printedErrors.any { it.contains("2D arrays are not allowed as struct fields") } shouldBe true
    }

    test("struct field array assignment with nested struct reports error instead of crashing") {
        val src = """
            main {
                struct Inner {
                    ubyte[4] arr
                }
                struct Outer {
                    Inner s
                }
                Outer @shared outer
                sub start() {
                    outer.s.arr = [[1, 2, 3, 4]]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.any { it.contains("no support for nested structs at 's'") } shouldBe true
    }

    test("struct field array assignment reports normal array assignment error") {
        val src = """
            main {
                struct S {
                    ubyte[4] arr
                }
                S @shared s
                sub start() {
                    s.arr = [[1, 2, 3, 4]]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, src, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.any { it.contains("cannot assign arrays directly") } shouldBe true
    }

    test("struct field array size can be const expression") {
        val src = """
            main {
                const ubyte SIZE = 5
                struct Node {
                    ubyte[SIZE] data
                    uword top
                }
                sub start() {
                    ^^Node n = [ [1,2,3,4,5], 9999 ]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors shouldBe emptyList()
    }

    test("struct field array size can be folded constant expression") {
        val src = """
            main {
                const ubyte BASE = 3
                struct Node {
                    ubyte[BASE*2] data
                }
                sub start() {
                    ^^Node n = [ [1,2,3,4,5,6] ]
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false)
        errors.errors shouldBe emptyList()
    }

    test("struct field array size rejects non-constant expression") {
        val src = """
            main {
                uword dyn
                struct Node {
                    uword[dyn] data
                }
                sub start() {
                    dyn = 5
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.errors.any { it.contains("array length must be known at compile-time") } shouldBe true
    }

    test("struct field array size rejects zero size") {
        val src = """
            main {
                const ubyte SIZE = 0
                struct Node {
                    ubyte[SIZE] data
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.errors.any { it.contains("array length must be positive") } shouldBe true
    }

    test("variable declaration followed by statement on same line should give error") {
        val src = """
            main {
                sub start() {
                    ubyte length foo(42)
                }
                sub foo(ubyte x) {
                    x++
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "must be on its own line"
    }

    test("variable declaration followed by statement on next line is fine") {
        val src = """
            main {
                sub start() {
                    ubyte length
                    length = 42
                    foo(length)
                }
                sub foo(ubyte x) {
                    x++
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("two statements on same line is fine if first one is not a variable declaration") {
        val src = """
            main {
                sub start() {
                    foo(1) foo(2)
                }
                sub foo(ubyte x) {
                    cx16.r0 = x
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests()
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("quad and uquad are only supported on the virtual and llvm64 targets") {
        // a variable, an array, a pointer, a struct field, two casts, two parameters and a return type
        val src = $$"""
            main {
                quad @shared big = 5000000000
                uquad[2] @shared masks = [$ffff_ffff_0000_0000, 1]
                ^^quad @shared bigpointer

                struct Stamp {
                    uquad seconds
                }

                sub start() {
                    ubyte @shared small = 5
                    big = combine(small as quad, masks[0])
                }

                sub combine(quad value, uquad mask) -> quad {
                    return value + (mask as quad)
                }
            }
        """.trimIndent()
        for (target in listOf(C64Target(), Cx16Target(), Qemu68kTarget())) {
            withClue(target.name) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src, outputDir, errors, false) shouldBe null
                errors.errors.size shouldBe 9
                errors.errors.forEach { it shouldContain "64-bit integer types (quad/uquad) are not supported on target ${target.name}" }
            }
        }
        for (target in listOf(VMTarget(), LlvmTarget())) {
            for (optimize in listOf(false, true)) {
                withClue("${target.name} optimize=$optimize") {
                    compileText(target, optimize, src, outputDir, writeAssembly = false).shouldNotBeNull()
                }
            }
        }
    }

    test("lsb, lsw, msb and msw only take a quad on the virtual and llvm64 targets") {
        val src = $$"""
            main {
                sub start() {
                    uword @shared w = 1234
                    ubyte @shared b = lsb($1_0000_0012)
                    b = msb($1_0000_0012)
                    w = lsw($1_0000_0012)
                    w = msw($1_0000_0012)
                }
            }
        """.trimIndent()
        for (target in listOf(C64Target(), Cx16Target(), Qemu68kTarget())) {
            withClue(target.name) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src, outputDir, errors, false) shouldBe null
                errors.errors.size shouldBe 4
                errors.errors.forEach { it shouldContain "64-bit integer types (quad/uquad) are not supported on target ${target.name}" }
            }
        }
        for (target in listOf(VMTarget(), LlvmTarget())) {
            for (optimize in listOf(false, true)) {
                withClue("${target.name} optimize=$optimize") {
                    compileText(target, optimize, src, outputDir, writeAssembly = false).shouldNotBeNull()
                }
            }
        }
    }

    test("integer literals wider than 32 bits still work as float values on the targets without quads") {
        val src = $$"""
            %import floats
            %zeropage basicsafe
            %option enable_floats
            main {
                sub start() {
                    float @shared f = 5000000000
                    f = f * 3000000000 + 10000000000
                    long @shared l = $00000001 << 31
                }
            }
        """.trimIndent()
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(C64Target(), optimize, src, outputDir, errors, true).shouldNotBeNull()
                errors.errors shouldBe emptyList()
            }
        }
    }

    test("quad and uquad expressions, statements and constants pass the checks and optimizations") {
        val src = $$"""
            main {
                quad @shared big = 5000000000
                uquad @shared mask = $ffff_ffff_0000_0000
                quad[] @shared values = [1, -2, 5000000000]
                const quad NEGATIVE = -5000000000

                struct Stamp {
                    quad seconds
                    uquad flags
                }

                sub start() {
                    quad q = big * 3 - NEGATIVE
                    q = -big / 7 + big % 7
                    q <<= 3
                    q >>= 1
                    q++
                    uquad u = mask | $ff
                    u = ~u >> 4
                    word @shared w = -5
                    q = w + big
                    long @shared l = q as long
                    ubyte @shared b = u as ubyte
                    if q > big and u != 0 {
                        q = 0
                    }
                    while q < 10 {
                        q++
                    }
                    when q {
                        1 -> q = 2
                        5000000000 -> q = 3
                        else -> q = 4
                    }
                    bool @shared found = 5000000000 in values
                    ubyte @shared size = sizeof(quad)
                    ^^quad p = &big
                    p^^ = 7000000000
                    ^^Stamp s = ^^Stamp: [5000000000, $ffff_ffff_ffff_ffff]
                    s.seconds = twice(s.seconds)
                }

                sub twice(quad value) -> quad {
                    return value * 2
                }
            }
        """.trimIndent()
        for (target in listOf(VMTarget(), LlvmTarget())) {
            for (optimize in listOf(false, true)) {
                withClue("${target.name} optimize=$optimize") {
                    val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                    compileText(target, optimize, src, outputDir, errors, false).shouldNotBeNull()
                    errors.errors shouldBe emptyList()
                }
            }
        }
    }

    test("integer literals wider than 32 bits are quads, or uquads above the signed range, that keep all 64 bits") {
        val src = $$"""
            main {
                const DECIMAL = 4294967296
                const SIGNED_MAX = 9223372036854775807
                const UNSIGNED = 9223372036854775808
                const UNSIGNED_MAX = 18446744073709551615
                const HEX = $1_0000_0000
                const HEX_MASK = $ffff_ffff_ffff_fff0
                const BINARY = %1_00000000_00000000_00000000_00000001
                const LONG_DECIMAL = 4294967295
                const LONG_HEX = $ffff_ffff

                sub start() {
                }
            }
        """.trimIndent()
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
        val constants = result.compilerAst.allBlocks.single { it.name == "main" }.statements.filterIsInstance<VarDecl>().associateBy { it.name }
        fun check(name: String, type: BaseDataType, bits: Long) = withClue(name) {
            val constant = constants.getValue(name)
            constant.datatype shouldBe DataType.forDt(type)
            val value = constant.value as NumericLiteral
            value.type shouldBe type
            value.integerBits shouldBe bits
        }
        check("DECIMAL", BaseDataType.QUAD, 4294967296L)
        check("SIGNED_MAX", BaseDataType.QUAD, Long.MAX_VALUE)
        check("UNSIGNED", BaseDataType.UQUAD, Long.MIN_VALUE)
        check("UNSIGNED_MAX", BaseDataType.UQUAD, -1L)
        check("HEX", BaseDataType.QUAD, 0x1_0000_0000L)
        check("HEX_MASK", BaseDataType.UQUAD, -16L)
        check("BINARY", BaseDataType.QUAD, 0x1_0000_0001L)
        // 32-bit unsigned values still become signed longs, as before, that keep their written value for 64 bits
        check("LONG_DECIMAL", BaseDataType.LONG, 0xffff_ffffL)
        check("LONG_HEX", BaseDataType.LONG, 0xffff_ffffL)
        (constants.getValue("LONG_HEX").value as NumericLiteral).number shouldBe -1.0
    }

    test("a negated 32-bit literal beyond the long range is truncated as a long, but keeps its value as a quad") {
        val src = """
            main {
                const long TRUNCATED = -2147483649
                const quad EXACT = -2147483649

                sub start() {
                }
            }
        """.trimIndent()
        val result = compileText(VMTarget(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
        val constants = result.compilerAst.allBlocks.single { it.name == "main" }.statements.filterIsInstance<VarDecl>().associateBy { it.name }
        (constants.getValue("TRUNCATED").value as NumericLiteral).number shouldBe 2147483647.0
        (constants.getValue("EXACT").value as NumericLiteral).integerBits shouldBe -2147483649L

        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, "main {\n sub start() {\n  uquad @shared q = -2147483649\n }\n}", outputDir, errors, writeAssembly = false) shouldBe null
        errors.errors.first().substringAfter(": ") shouldBe "value '-2147483649' out of range for uquad"
    }

    test("quad and uquad values must be in range, and integer literals can't be wider than 64 bits") {
        val src = """
            main {
                sub start() {
                    quad @shared signed = 9223372036854775808
                    uquad @shared unsigned = -1
                    long @shared narrow = 5000000000
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldBe null
        errors.errors.filter { "out of range" in it }.map { it.substringAfter(": ") } shouldBe listOf(
            "value '9223372036854775808' out of range for quad",
            "value '-1.0' out of range for uquad",
            "value '5000000000' out of range for long")

        for ((literal, error) in listOf("18446744073709551616" to "invalid decimal literal", $$"$1_0000_0000_0000_0000" to "invalid hexadecimal literal")) {
            val tooWide = """
                main {
                    sub start() {
                        uquad @shared value = $literal
                    }
                }
            """.trimIndent()
            val wideErrors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(VMTarget(), false, tooWide, outputDir, wideErrors, false) shouldBe null
            wideErrors.printedErrors.single() shouldContain error
        }
    }

    test("an address only becomes an integer as wide as a pointer without a cast, which is a uquad on llvm64") {
        val narrowing = """
            main {
                ubyte[4] @shared buffer
                sub start() {
                    ^^ubyte p = &&buffer
                    long @shared l = p
                    uword @shared w = p
                    takeslong(p)
                    void aslong()
                }
                sub aslong() -> long {
                    return &&buffer
                }
                sub takeslong(long value) {
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, narrowing, outputDir, errors, false) shouldBe null
        errors.errors.map { it.substringAfter(": ") } shouldBe List(4) { index ->
            val type = if(index==1) "uword" else "long"
            "an address doesn't fit in a $type, pointers have 8 bytes here: use uquad, or an explicit cast to truncate it"
        }
        val vmErrors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, narrowing, outputDir, vmErrors, false) shouldBe null
        vmErrors.errors.single() shouldContain "cannot assign ^^ubyte to uword on a 32-bit-pointer target"

        val wideEnough = """
            main {
                ubyte[4] @shared buffer
                sub start() {
                    ^^ubyte p = &&buffer
                    long @shared l = p as long
                    uword @shared w = p as uword
                    uquad @shared u = p
                    uquad @shared u2 = &buffer
                    ^^ubyte back = u
                    takesuquad(p)
                }
                sub takesuquad(uquad value) {
                }
            }
        """
        compileText(LlvmTarget(), false, wideEnough, outputDir, writeAssembly = false).shouldNotBeNull()
    }

    test("the integer variable that can be indexed like a pointer is as wide as a pointer") {
        fun holder(type: String) = """
            main {
                ubyte[4] @shared buffer
                sub start() {
                    $type @shared holder = 0
                    holder[3] = 1
                }
            }
        """
        compileText(LlvmTarget(), false, holder("uquad"), outputDir, writeAssembly = false).shouldNotBeNull()
        compileText(VMTarget(), false, holder("long"), outputDir, writeAssembly = false).shouldNotBeNull()
        for ((target, type, expected) in listOf(Triple(LlvmTarget(), "long", "uquad"), Triple(VMTarget(), "uquad", "long"))) {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, holder(type), outputDir, errors, false) shouldBe null
            errors.errors.single() shouldContain "indexing requires an iterable, address $expected, or pointer variable"
        }
    }

    test("a long is compared with a string as an address only where a long holds one") {
        val src = """
            main {
                long @shared l = 5
                sub start() {
                    if l == "abc"
                        l++
                }
            }
        """
        compileText(VMTarget(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, src, outputDir, errors, false) shouldBe null
        errors.errors.single() shouldContain "left and right operands aren't the same type: long vs str"
    }

    test("a pointer variable that never changes from its constant value doesn't loop the constant folder") {
        val src = """
            main {
                sub start() {
                    ^^ubyte p = 0
                    bool @shared b = p != 0
                    ^^ubyte @shared q = p
                }
            }
        """
        for (target in listOf(VMTarget(), LlvmTarget(), Cx16Target()))
            withClue(target.name) { compileText(target, false, src, outputDir, writeAssembly = false).shouldNotBeNull() }
    }

    test("constant addresses of typed pointers are limited to 32 bits on llvm64 for now, the untyped pointer is a uquad that keeps all 64 bits") {
        val src = $$"""
            main {
                ^^ubyte @shared global = $1_0000_1234
                sub start() {
                    ^^ubyte @shared p
                    p = $1234_5678_9abc_def0
                    p = $1_0000_0000 as ^^ubyte
                    p = $1234_5678
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, src, outputDir, errors, false) shouldBe null
        errors.errors.map { it.substringAfter(": ") } shouldBe listOf("4294971956", "1311768467463790320", "4294967296").map {
            "constant address $it doesn't fit in 32 bits, which is the limit for constant addresses for now"
        }

        val untyped = $$"""
            main {
                pointer @shared global = $1_0000_1234
                sub start() {
                    pointer @shared p
                    p = $1234_5678_9abc_def0
                    p = $1_0000_0000 as pointer
                    p = $1234_5678
                }
            }
        """
        val result = compileText(LlvmTarget(), false, untyped, outputDir, writeAssembly = false).shouldNotBeNull()
        val main = result.compilerAst.allBlocks.first { it.name == "main" }
        main.statements.filterIsInstance<VarDecl>().single { it.name == "global" }.datatype shouldBe DataType.UQUAD
        val values = (main.statements + result.compilerAst.entrypoint.statements).filterIsInstance<Assignment>().map { it.value as NumericLiteral }
        values.map { it.type } shouldBe List(4) { BaseDataType.UQUAD }
        values.map { it.integerBits } shouldBe listOf(0x1_0000_1234L, 0x1234_5678_9abc_def0L, 0x1_0000_0000L, 0x1234_5678L)
    }

    test("@nosplit is redundant on a uquad array as on a long array, so also on the pointer[] and str[] arrays of llvm64") {
        val src = """
            main {
                str[2] @shared @nosplit names = ["a", "b"]
                pointer[2] @shared @nosplit addresses
                uquad[2] @shared @nosplit numbers
                long[2] @shared @nosplit longs
                quad[2] @shared @nosplit signed
                sub start() {
                }
            }
        """
        for (target in listOf(LlvmTarget(), VMTarget())) {
            withClue(target.name) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src, outputDir, errors, false) shouldBe null
                errors.infos.map { it.substringAfter(".p8:") } shouldBe listOf(3, 4, 5, 6).map { "$it:17: @nosplit is redundant here" }
                errors.errors.map { it.substringAfter(".p8:") } shouldBe listOf("7:17: @nosplit is for word or pointer arrays only")
            }
        }
    }

    test("constant memory addresses are limited to 32 bits on llvm64, also folded ones and those of peek and poke") {
        val src = $$"""
            main {
                sub start() {
                    uquad p = $1_0000_1234
                    ubyte @shared x = @($1_0000_5678)
                    @($1_0000_5678) = 3
                    uword @shared w = peekw($1_0000_0000)
                    pokew($1_0000_0000, 1)
                    x = @(p)
                    w = peekw(p+2)
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, src, outputDir, errors, false) shouldBe null
        errors.errors.map { it.substringAfter(": ") } shouldBe listOf("4294989432", "4294989432", "4294967296", "4294967296", "4294971956", "4294971958").map {
            "constant address $it doesn't fit in 32 bits, which is the limit for constant addresses for now"
        }
    }

    test("a constant address for peek and poke is out of range above 32 bits where pointers have 4 bytes, and when negative on llvm64") {
        val quadAddress = $$"""
            main {
                sub start() {
                    uquad p = $1_0000_1234
                    uword @shared w = peekw(p+2)
                    pokew(p+2, 1)
                }
            }
        """
        val negativeAddress = $$"""
            main {
                sub start() {
                    uword @shared w = peekw(-$0100_0000)
                    pokew(-$0100_0000, 1)
                }
            }
        """
        for ((target, src) in listOf(VMTarget() to quadAddress, LlvmTarget() to negativeAddress)) {
            withClue(target.name) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src, outputDir, errors, false) shouldBe null
                errors.errors.map { it.substringAfter(": ") } shouldBe List(2) { "address out of range" }
            }
        }
    }

    test("constant memory addresses up to the 32-bit or 16-bit limit of the target still compile") {
        val llvm = $$"""
            main {
                sub start() {
                    ubyte @shared x = @($0_ffff_ffff)
                    @($0_ffff_ffff) = x
                    x = @($7fff_ffff)
                    @($7fff_ffff) = x
                    uword @shared w = peekw($0_ffff_fffe)
                    pokew($0_ffff_fffe, w)
                    uquad p = $0_ffff_fff0
                    x = @(p)
                    w = peekw(p+2)
                    x = @($ffff_ffff)
                    @($9000_0000) = x
                    w = peekw($ff00_8000)
                    pokew($ff00_8000, w)
                }
            }
        """
        val fourBytes = $$"""
            main {
                sub start() {
                    ubyte @shared x = @($ffff_ffff)
                    x = @($8000_0000)
                    @($7fff_ffff) = x
                    uword @shared w = peekw($8000_0000)
                    pokew($ff00_8000, w)
                }
            }
        """
        val virtual = $$"""
            main {
                sub start() {
                    uquad p = $0_ffff_fff0
                    uword @shared w = peekw(p+2)
                    pokew(p+4, w)
                }
            }
        """
        val cx16 = $$"""
            main {
                sub start() {
                    ubyte @shared x = @($ffff)
                    @($ffff) = x
                    uword @shared w = peekw($fffe)
                    pokew($fffe, w)
                }
            }
        """
        for ((target, src) in listOf(LlvmTarget() to llvm, VMTarget() to fourBytes, Qemu68kTarget() to fourBytes, VMTarget() to virtual, Cx16Target() to cx16)) {
            withClue(target.name) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                val result = compileText(target, false, src, outputDir, errors, false)
                errors.errors shouldBe emptyList()
                result.shouldNotBeNull()
            }
        }
    }

    test("on llvm64 a uquad address takes signed operands, long values, strings and typed addresses") {
        val src = $$"""
            main {
                ubyte @shared a = 7
                ubyte[4] @shared buffer
                long @shared longvar = -2
                word @shared wordvar = -300
                byte @shared bytevar = -5
                quad @shared quadvar = -7
                str text = "abc"
                uquad[3] @shared typed = [&&a, &&buffer, 0]
                uquad[3] @shared mixed = [&a, &&buffer, 0]

                struct Holder {
                    ubyte tag
                    uquad addr
                }

                sub start() {
                    uquad @shared u = &a
                    bool @shared b = u == longvar or wordvar < u or u != bytevar or u >= quadvar
                    b = u < 70000 or 100000 <= u or u == $ff0000 or u == -1 or -5000000000 > u
                    u = u + $1_0000_0000 - quadvar
                    u = quadvar + u
                    u += $1_0000_0000
                    u -= quadvar
                    uquad @shared fromlong = longvar
                    fromlong = longvar
                    u = widened(longvar) + identity(longvar) + identity(buffer) + identity(text)
                    b = u == "abc" or text != u or u < text
                    ^^Holder holder = ^^Holder : [1, &&a]
                }

                sub identity(uquad value) -> uquad {
                    return value
                }

                sub widened(long value) -> uquad {
                    return value
                }
            }
        """
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(LlvmTarget(), optimize, src, outputDir, errors, false).shouldNotBeNull()
                errors.errors shouldBe emptyList()
            }
        }
    }

    test("a long goes with a uquad on llvm64, but not on the virtual target where pointers have 4 bytes") {
        val src = """
            main {
                long @shared longvar = 5
                sub start() {
                    uquad @shared u = 7
                    u = u + longvar
                    bool @shared same = u == longvar
                    uquad @shared v = longvar
                }
            }
        """
        compileText(LlvmTarget(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldBe null
        errors.errors.map { it.substringAfter(": ") } shouldBe listOf(
            "value type quad doesn't match target type uquad",
            "left and right operands aren't the same type: uquad vs quad",
            "left and right operands aren't the same type: uquad vs quad",
            "value type long doesn't match target type uquad")
    }

    test("on llvm64 words, bytes and negative literals still don't convert to a uquad") {
        val src = """
            main {
                word @shared wordvar = 5
                byte @shared bytevar = 5
                sub start() {
                    uquad @shared u = wordvar
                    uquad @shared v = bytevar
                    uquad @shared w = -1
                    u = wordvar
                    w = -100000
                }
            }
        """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, src, outputDir, errors, false) shouldBe null
        errors.errors.map { it.substringAfter(": ") } shouldBe listOf(
            "value type word doesn't match target type uquad",
            "value type byte doesn't match target type uquad",
            "value '-1.0' out of range for uquad",
            "value type byte doesn't match target type uquad",
            "value type word doesn't match target type uquad",
            "value '-100000.0' out of range for uquad",
            "value type long doesn't match target type uquad")
    }

    test("a quad loop variable only loops over an array of its own type, never over a range") {
        val src = """
            main {
                uquad[3] @shared uarr = [1, 2, 3]
                quad[3] @shared qarr = [1, 2, 3]
                ubyte[3] @shared barr = [1, 2, 3]
                sub start() {
                    uquad u
                    quad q
                    for u in uarr { }
                    for q in qarr { }
                    for u in 0 to 10 { }
                    for q in 1 to 5 step 2 { }
                    for q in barr { }
                    for u in "abc" { }
                }
            }
        """
        for (target in listOf(LlvmTarget(), VMTarget())) {
            withClue(target.name) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src, outputDir, errors, false) shouldBe null
                errors.errors.map { it.substringAfter(": ") } shouldBe listOf(
                    "uquad loop variable can't loop over a range, only over a uquad array",
                    "quad loop variable can't loop over a range, only over a quad array",
                    "quad loop variable can only loop over a quad array",
                    "uquad loop variable can only loop over a uquad array")
            }
        }
    }

    test("quad loop variables are rejected on the targets without quads, like every quad variable") {
        val src = """
            main {
                uquad[3] @shared uarr = [1, 2, 3]
                quad[3] @shared qarr = [1, 2, 3]
                sub start() {
                    uquad u
                    for u in uarr { }
                    for q in qarr { }
                }
            }
        """
        for (target in listOf(LlvmTarget(), VMTarget()))
            withClue(target.name) { compileText(target, false, src, outputDir, writeAssembly = false).shouldNotBeNull() }
        for (target in listOf(Cx16Target(), C64Target(), Qemu68kTarget())) {
            withClue(target.name) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src, outputDir, errors, false) shouldBe null
                // the two arrays, u, and the implicitly declared q
                errors.errors.size shouldBe 4
                errors.errors.forEach { it shouldContain "64-bit integer types (quad/uquad) are not supported on target ${target.name}" }
            }
        }
    }

    test("a typed pointer loop variable takes the addresses in a uquad array only on llvm64, where those are uquads") {
        val src = """
            main {
                uquad[2] @shared addrs

                struct Node {
                    ubyte kind
                }

                sub start() {
                    ^^ubyte p
                    ^^Node n
                    for p in addrs { }
                    for n in addrs { }
                }
            }
        """
        compileText(LlvmTarget(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldBe null
        errors.errors.map { it.substringAfter(": ") } shouldBe List(2) { "pointer loop variable can only loop over pointers or unsigned words" }
    }

    test("a struct field indexes the bytes at its address when it has the address integer type of the target") {
        fun src(fieldType: String) = """
            main {
                struct Node {
                    ubyte kind
                    $fieldType data
                }

                sub start() {
                    ^^Node node = ^^Node : [1, 0]
                    ubyte @shared v = node.data[1]
                    node.data[2] = 9
                    node.data[v] += 1
                }
            }
        """
        for ((target, addressType) in listOf(Cx16Target() to "uword", VMTarget() to "long", LlvmTarget() to "uquad"))
            withClue(target.name) { compileText(target, false, src(addressType), outputDir, writeAssembly = false).shouldNotBeNull() }
        for ((target, otherType) in listOf(Cx16Target() to "long", VMTarget() to "uquad", LlvmTarget() to "long")) {
            withClue("${target.name} $otherType") {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src(otherType), outputDir, errors, false) shouldBe null
                errors.errors.count { it.endsWith("cannot array index on this field type") } shouldBe 3
            }
        }
    }

    test("if-else chain on the same value is reported as better written as when") {
        val src = """
            main {
                ubyte sel
                sub start() {
                    if sel==1 {
                        cx16.r0++
                    } else if sel==2 {
                        cx16.r0++
                    } else if sel==3 {
                        cx16.r0++
                    } else {
                        cx16.r0++
                    }
                }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldNotBe null
        errors.errors.size shouldBe 0
        // a long chain must be reported exactly once, not once per nested else-if
        errors.infos.size shouldBe 1
        errors.infos[0] shouldContain "better written as a when statement"
    }

    test("if-else chain variants that should not be reported as when") {
        val src = """
            main {
                ubyte sel
                uword w
                sub onlytwo() {
                    if sel==1 {
                        cx16.r0++
                    } else if sel==2 {
                        cx16.r0++
                    }
                }
                sub differentvalues() {
                    if sel==1 {
                        cx16.r0++
                    } else if w==2 {
                        cx16.r0++
                    } else if sel==3 {
                        cx16.r0++
                    }
                }
                sub duplicatevalue() {
                    if sel==1 {
                        cx16.r0++
                    } else if sel==2 {
                        cx16.r0++
                    } else if sel==2 {
                        cx16.r0++
                    }
                }
                sub sideeffecting() {
                    if cx16.r0==1 {
                        cx16.r0++
                    } else if cx16.r1==2 {
                        cx16.r0++
                    } else if cx16.r2==3 {
                        cx16.r0++
                    }
                }
                sub start() { }
            }
        """.trimIndent()
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, src, outputDir, errors, false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.none { "when statement" in it } shouldBe true
    }

    test("boolean expressions mixing not with or/and compile") {
        // the 'not' simplification and the De Morgan rewrite of the same subtree used to both queue an
        // ast modification, which corrupted the parent links of the nodes they shared (compiler crash)
        val conditions = listOf(
            "a == b or not (a >= b)",
            "not (a >= b) or not (c >= b)",
            "not (a >= b) or c == b",
            "not (a == 0) and b == 0",
            "a == b and not (a >= b)",
            "(a == b) == 0 or not (c >= d)"
        )
        conditions.forEach { condition ->
            val src = """
                main {
                    sub start() {
                        uword a,b,c,d
                        if $condition {
                            a++
                        }
                    }
                }
            """.trimIndent()
            val errors = ErrorReporterForTests()
            compileText(Cx16Target(), true, src, outputDir, errors, false) shouldNotBe null
            withClue(condition) {
                errors.errors.size shouldBe 0
            }
        }
    }

    context("address-free extsub (external C routine)") {
        val externalDecls = """
            extsub putchar(ubyte char) -> ubyte
            extsub puts(str msg) -> uword
            extsub getchar() -> ubyte
            extsub abort()
        """.trimIndent()

        fun externalSrc(decls: String = externalDecls, body: String = "") = """
            main {
                $decls

                sub start() {
                    $body
                }
            }
        """.trimIndent()

        val externalBody = """
            void putchar('A')
            putchar('B')
            void puts("Hello\n")
            ubyte @shared v = getchar() + 1
            if getchar() == 3
                abort()
            v = putchar(v) + putchar(1)
        """.trimIndent()

        fun llvmErrors(src: String, optimize: Boolean = false): List<String>? {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            val result = compileText(LlvmTarget(), optimize, src, outputDir, errors, writeAssembly = false)
            return if (result == null) errors.errors.toList() else null
        }

        test("llvm64 accepts the declarations, calls in statements and expressions, with and without optimization") {
            for (optimize in listOf(false, true)) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(LlvmTarget(), optimize, externalSrc(body = externalBody), outputDir, errors, writeAssembly = false).shouldNotBeNull()
                withClue("optimize=$optimize") { errors.errors shouldBe emptyList() }
            }
        }

        test("extsub in several blocks, also with the same name and private") {
            val src = """
                cio {
                    private extsub putchar(ubyte char) -> ubyte
                    sub out(ubyte c) {
                        void putchar(c)
                    }
                }
                other {
                    extsub putchar(uword char)
                }
                main {
                    sub start() {
                        cio.out('x')
                        other.putchar(3)
                    }
                }
            """.trimIndent()
            for (optimize in listOf(false, true))
                compileText(LlvmTarget(), optimize, src, outputDir, writeAssembly = false).shouldNotBeNull()
        }

        test("all scalar parameter and return types are accepted on llvm64") {
            val src = externalSrc("""
                struct S { ubyte a }
                extsub f1(bool b, byte c, ubyte d, word w, uword uw, long l, quad q, uquad uq) -> bool
                extsub f2(^^S s, pointer p, ^^ubyte bp) -> ^^S
                extsub f3(str s, ubyte[] a) -> pointer
            """.trimIndent())
            compileText(LlvmTarget(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
            val floatSrc = "%option enable_floats\n" + externalSrc("extsub f(float a, float b) -> float", "float @shared x = f(1.5, 2.5)")
            compileText(LlvmTarget(), false, floatSrc, outputDir, writeAssembly = false).shouldNotBeNull()
        }

        test("other targets give a clear target error and nothing else") {
            for (target in listOf(Cx16Target(), C64Target(), VMTarget(), Qemu68kTarget())) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, externalSrc("extsub putchar(ubyte char) -> ubyte", "void putchar('A')"), outputDir, errors, writeAssembly = false) shouldBe null
                withClue(target.name) {
                    errors.errors.size shouldBe 1
                    errors.errors[0] shouldContain "address-free extsub (external C routine) is not supported on target ${target.name}"
                }
            }
        }

        test("extsub with an address on llvm64 gives a clear error, other targets are unaffected") {
            val src = externalSrc($$"extsub $c000 = foo(ubyte a @A)")
            val errors = llvmErrors(src).shouldNotBeNull()
            errors.size shouldBe 1
            errors[0] shouldContain "extsub with an address is not supported on target llvm64, declare the C routine without an address"
            compileText(Cx16Target(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
            compileText(VMTarget(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
        }

        test("at most one return value") {
            val errors = llvmErrors(externalSrc("extsub f() -> ubyte, ubyte")).shouldNotBeNull()
            errors.size shouldBe 1
            errors[0] shouldContain "extsub (external C routine) can have at most one return value"
        }

        test("only scalar parameter and return types") {
            val array = llvmErrors(externalSrc("extsub f(uword[10] a)")).shouldNotBeNull()
            array.any { it.contains("extsub (external C routine) parameter 'a' must be a scalar type") } shouldBe true
            val struct = llvmErrors(externalSrc("struct S { ubyte a }\nextsub f(S s) -> S")).shouldNotBeNull()
            struct.any { it.contains("extsub (external C routine) parameter 's' must be a scalar type") } shouldBe true
            struct.any { it.contains("extsub (external C routine) return type #1 must be a scalar type") } shouldBe true
        }

        test("register annotation on a parameter is rejected") {
            val errors = llvmErrors(externalSrc("extsub f(ubyte c @A)")).shouldNotBeNull()
            errors.size shouldBe 1
            errors[0] shouldContain "extsub (external C routine) parameters cannot have a register annotation"
        }

        test("wrong argument types and counts are rejected like for normal subroutines") {
            val cases = listOf(
                "uword @shared w\nputchar(w)" to "argument 1 type mismatch, was: uword expected: ubyte",
                "putchar(1000)" to "no implicit cast available from UWORD to UBYTE for value 1000",
                "putchar(\"abc\")" to "argument 1 type mismatch, was: str expected: ubyte",
                "putchar(1, 2)" to "invalid number of arguments: expected 1 but got 2",
                "void puts(42)" to "cannot use byte value for string parameter"
            )
            for ((body, expected) in cases) {
                val errors = llvmErrors(externalSrc(body = body)).shouldNotBeNull()
                withClue(body) {
                    errors.size shouldBe 1
                    errors[0] shouldContain expected
                }
            }
        }

        test("a void extsub has no value, a declared one differs from an undefined function") {
            val voidValue = llvmErrors(externalSrc(body = "ubyte @shared x = abort()")).shouldNotBeNull()
            voidValue.size shouldBe 1
            voidValue[0] shouldContain "call returns too few values"
            val declared = llvmErrors(externalSrc(body = "void putchar(1)\nvoid unknown_c_function(1)")).shouldNotBeNull()
            declared.size shouldBe 1
            declared[0] shouldContain "undefined symbol: unknown_c_function"
        }

        test("duplicate name in the same block is a name conflict") {
            val errors = llvmErrors(externalSrc("extsub f(ubyte a)\nextsub f(ubyte b)")).shouldNotBeNull()
            errors.any { it.contains("name conflict 'f'") } shouldBe true
        }

        test("simplified AST has a body-less external PtAsmSub and plain calls") {
            for (optimize in listOf(false, true)) {
                val result = compileText(LlvmTarget(), optimize, externalSrc(body = externalBody), outputDir, writeAssembly = false).shouldNotBeNull()
                val ptProgram = SimplifiedAstMaker(result.compilerAst, ErrorReporterForTests(), result.compilationOptions).transform()
                val subs = ptProgram.allBlocks().single { it.name == "main" }.children.filterIsInstance<PtAsmSub>().associateBy { it.name }
                subs.keys shouldBe setOf("putchar", "puts", "getchar", "abort")
                subs.values.forEach {
                    it.isExternal shouldBe true
                    it.address shouldBe null
                    it.inline shouldBe false
                    it.clobbers shouldBe emptySet()
                    it.children.size shouldBe 0
                    it.parameters.forEach { p -> p.first shouldBe RegisterOrStatusflag(null, null) }
                    it.returns.forEach { r -> r.first shouldBe RegisterOrStatusflag(null, null) }
                }
                subs.getValue("putchar").parameters.map { it.second.name to it.second.type } shouldBe listOf("char" to DataType.UBYTE)
                subs.getValue("putchar").returns.map { it.second } shouldBe listOf(DataType.UBYTE)
                subs.getValue("puts").parameters.map { it.second.type } shouldBe listOf(DataType.pointer(BaseDataType.UBYTE))
                subs.getValue("puts").returns.map { it.second } shouldBe listOf(DataType.UWORD)
                subs.getValue("getchar").parameters.size shouldBe 0
                subs.getValue("abort").returns.size shouldBe 0

                val symbols = SymbolTableMaker(ptProgram, result.compilationOptions).make()
                val st = symbols.lookup("main.putchar") as StExtSub
                st.isExternal shouldBe true
                st.address shouldBe null

                val calls = ptProgram.entrypoint()!!.children.filterIsInstance<PtFunctionCall>()
                calls.filter { it.name == "main.putchar" }.size shouldBe 2
                calls.single { it.name == "main.puts" }.void shouldBe true
            }
        }

        test("symbol dump and simplified AST print show the external form without registers") {
            val result = compileText(LlvmTarget(), false, externalSrc(body = externalBody), outputDir, writeAssembly = false).shouldNotBeNull()
            val originalOut = System.out
            val captured = ByteArrayOutputStream()
            System.setOut(PrintStream(captured, true))
            try {
                printSymbols(result.compilerAst)
            } finally {
                System.setOut(originalOut)
            }
            val dumped = captured.toString().lines().map { it.trim() }
            dumped.any { it.matches(Regex("putchar +\\(ubyte char\\) -> ubyte")) } shouldBe true
            dumped.any { it.matches(Regex("abort +\\(\\)")) } shouldBe true
            dumped.none { it.contains("@null") || it.contains("?????") } shouldBe true

            val ptProgram = SimplifiedAstMaker(result.compilerAst, ErrorReporterForTests(), result.compilationOptions).transform()
            val printed = mutableListOf<String>()
            printAst(ptProgram, true) { printed += it.trim() }
            printed.any { it.startsWith("extsub putchar(ubyte char) -> ubyte") } shouldBe true
            printed.any { it.startsWith("extsub puts(^^ubyte msg) -> uword") } shouldBe true
            printed.any { it.startsWith("extsub abort()") } shouldBe true
            printed.none { it.contains("@null") } shouldBe true
        }

        test("a normal asmsub with a body is not external") {
            val src = """
                main {
                    asmsub foo(ubyte a @A) {
                        %asm {{
                            rts
                        }}
                    }
                    sub start() {
                    }
                }
            """.trimIndent()
            val result = compileText(Cx16Target(), false, src, outputDir, writeAssembly = false).shouldNotBeNull()
            val sub = result.compilerAst.allBlocks.single { it.name == "main" }.statements.filterIsInstance<Subroutine>().single { it.name == "foo" }
            sub.isExternal shouldBe false
            val ptProgram = SimplifiedAstMaker(result.compilerAst, ErrorReporterForTests(), result.compilationOptions).transform()
            val pt = ptProgram.allBlocks().single { it.name == "main" }.children.filterIsInstance<PtAsmSub>().single { it.name == "foo" }
            pt.isExternal shouldBe false
            pt.children.size shouldBe 1
        }
    }

    test("passing the address of a word array where pointers to pointers are expected warns on targets with wider pointers") {
        val text = """
            %option no_sysinit
            main {
                sub start() {
                    uword[4] @nosplit wparts
                    pointer[4] @nosplit pparts
                    ubyte[8] bparts
                    void fill(&wparts)
                    void fill(&pparts)
                    void fill(&bparts)
                }

                sub fill(^^pointer parts) -> ubyte {
                    return 0
                }
            }
            """
        for(target in listOf(VMTarget(), LlvmTarget(4), LlvmTarget(8), Cx16Target())) {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldNotBe null
            val warnings = errors.warnings.filter { "gets pointers of" in it }
            withClue(target.name) {
                if(target.POINTER_MEM_SIZE > 2u) {
                    warnings.size shouldBe 1
                    warnings[0] shouldContain ":8:31: argument 1 is the address of a uword array, but it gets pointers of ${target.POINTER_MEM_SIZE} bytes each here"
                } else
                    warnings.size shouldBe 0
            }
        }
    }

    test("the address of a word array as the value of a pointer variable warns like a call argument") {
        val text = """
            %option no_sysinit
            main {
                uword[4] @nosplit gwords
                ^^pointer @shared gp = &gwords
                sub start() {
                    uword[4] @nosplit wparts
                    uword[4] wsplit
                    pointer[4] @nosplit pparts
                    ^^pointer @shared p1 = &wparts
                    ^^pointer @shared p2 = &pparts
                    p2 = &wparts
                    p2 = &pparts
                    ^^uword @shared w1 = &wsplit
                    w1 = &wsplit
                    w1 = &wparts
                }
            }
            """
        for(target in listOf(LlvmTarget(8), VMTarget(), Cx16Target())) {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldNotBe null
            val warnings = errors.warnings.filter { "the value is the address of" in it }
            withClue(target.name) {
                if(target.POINTER_MEM_SIZE > 2u) {
                    warnings.size shouldBe 3
                    warnings[0] shouldContain ":5:40: the value is the address of a uword array, but it gets pointers of ${target.POINTER_MEM_SIZE} bytes each here: use a pointer[] array"
                    warnings[1] shouldContain ":10:44:"
                    warnings[2] shouldContain ":12:26:"
                } else {
                    warnings.size shouldBe 2
                    warnings[0] shouldContain ":14:42: the value is the address of a split word array, but the ^^uword variable reads its elements as consecutive words: use a @nosplit array"
                    warnings[1] shouldContain ":15:26:"
                }
            }
        }
    }

    test("passing the address of a split word array where a word pointer is expected warns") {
        val text = """
            %option no_sysinit
            main {
                sub start() {
                    uword[4] wsplit
                    uword[4] @nosplit wlinear
                    pointer[4] psplit
                    void fill(&wsplit)
                    void fill(&wlinear)
                    void fill(&psplit)
                }

                sub fill(^^pointer parts) -> ubyte {
                    return 0
                }
            }
            """
        for(target in listOf(Cx16Target(), C64Target())) {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldNotBe null
            val warnings = errors.warnings.filter { "split word array" in it }
            withClue(target.name) {
                warnings.size shouldBe 2
                warnings[0] shouldContain ":8:31: argument 1 is the address of a split word array, but the ^^uword parameter reads its elements as consecutive words"
                warnings[1] shouldContain ":10:31: argument 1 is the address of a split word array"
            }
        }
    }

    test("status branches after statements that don't set the flags warn on the virtual and llvm targets") {
        val text = """
            %option no_sysinit
            main {
                ubyte @shared b
                uword @shared w
                sub start() {
                    b = 200
                    if_neg
                        b = 1
                    rol(b)
                    if_cs
                        b = 2
                    w <<= 1
                    if_cc
                        b = 3
                    sys.set_carry()
                    if_cs
                        b = 4
                    b++
                    if_z
                        b = 5
                    if_vs
                        b = 6
                    void other()
                    if_cs
                        b = 7
                }

                sub other() -> ubyte {
                    if_cs
                        return 1
                    return 0
                }
            }
            """
        for(target in listOf(VMTarget(), LlvmTarget(8), LlvmTarget(4), Cx16Target())) {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldNotBe null
            val warnings = errors.warnings.filter { "status flags are undefined" in it }
            withClue(target.name) {
                if(target is Cx16Target)
                    warnings.size shouldBe 0
                else {
                    warnings.size shouldBe 3
                    warnings[0] shouldContain ":8:21:"
                    warnings[1] shouldContain ":20:21:"
                    warnings[2] shouldContain ":25:21:"
                }
            }
        }
    }

    test("chained divisions by constants whose product doesn't fit the operand type compile") {
        val text = """
            main {
                sub start() {
                    uword @shared x = 60000
                    x = x / 1000 / 600
                    ubyte @shared b = 250
                    b = b / 5 / 100
                }
            }
            """
        for(target in listOf(Cx16Target(), VMTarget())) {
            for(optimize in listOf(false, true)) {
                withClue("${target.name} optimize=$optimize") {
                    compileText(target, optimize, text, outputDir, writeAssembly = false) shouldNotBe null
                }
            }
        }
    }

    test("an if expression of arrays returned as an address compiles for 6502") {
        val text = """
            main {
                ubyte[3] arr1
                ubyte[3] arr2
                sub start() {
                    uword @shared s = f(1)
                }
                sub f(ubyte c) -> uword {
                    return if c==0 arr1 else arr2
                }
            }
            """
        for(optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                compileText(Cx16Target(), optimize, text, outputDir, writeAssembly = true) shouldNotBe null
            }
        }
    }

    test("an address list with null entries initializes split and nosplit pointer arrays") {
        val text = """
            main {
                ubyte a
                ubyte b
                sub start() {
                    ^^ubyte[3] @shared arr = [&&a, &&b, 0]
                    ^^ubyte[3] @nosplit @shared arr2 = [0, &&b, &&a]
                    ^^ubyte @shared p = arr2[1]
                }
            }
            """
        for(target in listOf(Cx16Target(), VMTarget(), LlvmTarget(8))) {
            withClue(target.name) {
                compileText(target, false, text, outputDir, writeAssembly = false) shouldNotBe null
            }
        }
    }

    test("a nosplit pointer array isn't called a split word array in an error") {
        val text = """
            main {
                sub start() {
                    ^^ubyte[2] @nosplit @shared arr = [1.5, 2.5]
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, text, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "value has incompatible type (float[]) for the variable (^^ubyte[])"
        errors.errors[0] shouldNotContain "split word array"
    }

    test("comparing a str with 0 is a type error, not a crash, with == and !=") {
        val text = """
            main {
                sub start() {
                    str name = "hello"
                    if name != 0
                        cx16.r0L++
                    if name == 0
                        cx16.r0L++
                }
            }"""
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, text, outputDir, writeAssembly = false, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors.forEach { it shouldContain "left and right operands aren't the same type: str vs ubyte" }
    }

    test("m68k asmsub cannot declare clobbers") {
        val text = """
            main {
                asmsub foo() clobbers(D2) {
                    %asm {{ rts }}
                }
                sub start() {
                    foo()
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Qemu68kTarget(), false, text, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 1
        errors.errors[0] shouldContain "cannot declare clobbers"
    }

    test("m68k asmsub without clobbers is accepted") {
        val text = """
            main {
                asmsub foo() {
                    %asm {{ rts }}
                }
                sub start() {
                    foo()
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(Qemu68kTarget(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("qemu68k jsr through A6 is not treated as an AmigaOS library call") {
        val text = """
            main {
                sub start() {
                    foo()
                }
                asmsub foo() {
                    %asm {{
                        jsr -942(a6)
                        rts
                    }}
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Qemu68kTarget(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.none { "changes D6" in it } shouldBe true

        val amigaErrors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(Amiga500Target(), false, text, outputDir, errors = amigaErrors, writeAssembly = false) shouldNotBe null
        amigaErrors.warnings.any { "changes D6" in it } shouldBe true
    }

    test("6502 asmsub may still declare clobbers") {
        val text = """
            main {
                asmsub foo() clobbers(A,X) {
                    %asm {{ rts }}
                }
                sub start() {
                    foo()
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
    }

    test("%align after a directive at block scope is safe") {
        val text = """
            main {
                %option force_output
                %align 4
            blob:
                uword[4] data
                sub start() {
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.none { "dangerous location for %align" in it } shouldBe true
    }

    test("%align after a label at block scope is safe") {
        val text = """
            main {
            first:
                %align 4
            second:
                uword[4] data
                sub start() {
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.none { "dangerous location for %align" in it } shouldBe true
    }

    test("%align after a regular code statement still warns") {
        val text = """
            main {
                sub start() {
                    ubyte xx
                    xx = 1
                    %align 4
                    xx = 2
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.any { "dangerous location for %align" in it } shouldBe true
    }

    test("%align at start of a subroutine or after a return is safe") {
        val text = """
            main {
                sub start() {
                    %align 4
                    return
                    %align 4
                }
            }
            """
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(C64Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.none { "dangerous location for %align" in it } shouldBe true
    }
    test("range with a variable step as array initializer gives an error") {
        val text = """
            main {
                sub start() {
                    ubyte @shared s = 2
                    ubyte[] arr = 0 to 10 step s
                    cx16.r0L = arr[1]
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.single() shouldContain "range used as array initializer must have constant from, to and step values"
    }

    test("long register parameter or return value needs a register pair") {
        val text = """
            main {
                asmsub f(long l @R0) -> long @R2 {
                    %asm {{
                        rts
                    }}
                }
                asmsub g(long l @R0R1) -> long @R2R3 {
                    %asm {{
                        rts
                    }}
                }
                sub h(long l @R4) {
                    cx16.r0++
                }
                sub start() {
                    long @shared v = f(5)
                    v = g(5)
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.count { "long parameter 'l' needs a combined register pair" in it } shouldBe 2
        errors.errors.count { "long return type #1 needs a combined register pair" in it } shouldBe 1
    }

    test("negative constant repeat count gives an error") {
        val text = """
            main {
                sub start() {
                    repeat -1 {
                        cx16.r0L++
                    }
                    repeat 0 {
                        cx16.r0L++
                    }
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.single() shouldContain ":4:29: repeat count cannot be negative"
    }

    test("zpallowed and zpreserved need two addresses") {
        for(directive in listOf("%zpallowed", "%zpreserved")) {
            val text = """
                $directive 34
                main {
                    sub start() {
                    }
                }
                """
            val errors = ErrorReporterForTests()
            compileText(Cx16Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldBe null
            errors.errors.single() shouldContain "requires two addresses (start, end)"
        }
    }

    test("remainder on floats gives an error") {
        val text = """
            %option enable_floats
            main {
                sub start() {
                    float @shared f = 7.5
                    float @shared g = f % 2.0
                    f %= 2.0
                }
            }
            """
        val errors = ErrorReporterForTests()
        compileText(Cx16Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors.all { "remainder (%) requires integer operands" in it } shouldBe true
    }

    test("range with a string or array bound gives an error") {
        for(bound in listOf("\"x\"", "numbers")) {
            val text = """
                main {
                    ubyte[3] @shared numbers
                    sub start() {
                        ubyte i
                        for i in 0 to $bound
                            cx16.r0++
                    }
                }
                """
            for(target in listOf(Cx16Target(), VMTarget())) {
                val errors = ErrorReporterForTests()
                compileText(target, false, text, outputDir, errors = errors, writeAssembly = false) shouldBe null
                errors.errors.single() shouldContain "range expression to value must be integer"
            }
        }
    }

    test("for loop variable that is an array, string or struct gives an error") {
        for(decl in listOf("ubyte[3] a", "str a = \"x\"", "Point a")) {
            val text = """
                main {
                    struct Point { ubyte x }
                    sub start() {
                        $decl
                        for a in 0 to 3
                            cx16.r0++
                    }
                }
                """
            val errors = ErrorReporterForTests()
            compileText(Cx16Target(), false, text, outputDir, errors = errors, writeAssembly = false) shouldBe null
            errors.errors.any { "incompatible range value type" in it } shouldBe true
        }
    }

    test("the name a can't be used with no_symbol_prefixing on 6502 targets") {
        fun program(option: String, decl: String, use: String) = """
            main {
                sub start() {
                    other.run(3)
                }
            }
            other {
                $option
                $decl
                sub run(ubyte value) {
                    cx16.r0L = value
                    $use
                }
            }
            """
        val option = "%option no_symbol_prefixing"
        val names = listOf(
            "ubyte @shared a" to "a++",
            "const ubyte a = 3" to "cx16.r1L = a",
            "sub a() { cx16.r1++ }" to "a()",
            "" to "ubyte @shared a = 5")
        for((decl, use) in names) {
            val errors = ErrorReporterForTests()
            compileText(Cx16Target(), false, program(option, decl, use), outputDir, errors = errors, writeAssembly = false) shouldBe null
            errors.errors.single() shouldContain "the name 'a' clashes with the accumulator"
            compileText(Cx16Target(), false, program("", decl, use), outputDir, writeAssembly = false) shouldNotBe null
            compileText(VMTarget(), false, program(option, decl, use), outputDir, writeAssembly = false) shouldNotBe null
        }
    }

    test("zp tags on m68k target are only redundant infos") {
        val text = """
            main {
                sub start() {
                    ubyte @zp a = 1
                    ubyte @requirezp b = 2
                    ubyte @nozp c = 3
                    a++; b++; c++
                }
            }"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val result = compileText(Amiga500Target(), false, text, outputDir, writeAssembly = false, errors = errors)
        result shouldNotBe null
        errors.errors.size shouldBe 0
        errors.infos.count { "redundant on the m68k target" in it } shouldBe 3
    }

    test("requirezp on m68k target only warns, compilation succeeds") {
        val text = """
            main {
                sub start() {
                    ubyte @requirezp b = 2
                    b++
                }
            }"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        val result = compileText(Amiga500Target(), false, text, outputDir, writeAssembly = false, errors = errors)
        result shouldNotBe null
        errors.errors.size shouldBe 0
        errors.warnings.single() shouldContain "requirezp is redundant on the amiga500 target, it has no zeropage"
    }

    test("romable option is rejected on m68k targets") {
        val text = """
            %option romable
            %varsaddress $10000
            main {
                sub start() {
                    ubyte @shared v
                    v++
                }
            }"""
        for (target in listOf(Amiga500Target(), Amiga1200Target(), Qemu68kTarget())) {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.single() shouldContain "romable option is not supported on the m68k targets"
        }
    }

    test("requirezp with disabled zeropage on a 6502 target is still an error") {
        val text = """
            %zeropage dontuse
            main {
                sub start() {
                    ubyte @requirezp b = 2
                    b++
                }
            }"""
        val errors = ErrorReporterForTests()
        val result = compileText(Cx16Target(), false, text, outputDir, writeAssembly = false, errors = errors)
        result shouldBe null
        errors.errors.single() shouldContain "zeropage usage has been disabled by options"
    }

    test("repeat constant count validation is long safe and rejects negative counts") {
        val negativeSrc = """
            main {
                sub start() {
                    ubyte @shared x
                    repeat -1 { x++ }
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target(), VMTarget(), Amiga500Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, negativeSrc, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.single() shouldContain "repeat count cannot be negative"
        }

        val wrappedLongSrc = """
            main {
                sub start() {
                    ubyte @shared x
                    repeat 3000000000 { x++ }
                }
            }"""
        for (target in listOf(C64Target(), VMTarget(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, wrappedLongSrc, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.single() shouldContain "repeat count cannot be negative"
        }

        val largeSrc = """
            main {
                sub start() {
                    ubyte @shared x
                    repeat 70000 { x++ }
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target(), VMTarget())) {
            compileText(target, false, largeSrc, outputDir, writeAssembly = true) shouldNotBe null
        }
        for (target in listOf(Amiga500Target(), Amiga1200Target())) {
            compileText(target, false, largeSrc, outputDir, writeAssembly = true, assemble = false) shouldNotBe null
        }
    }

    test("swap operands must have equal non-string types") {
        val text = """
            main {
                sub start() {
                    str s1 = "a"
                    str s2 = "b"
                    ubyte a
                    uword w
                    swap(s1, s2)
                    swap(a, w)
                    swap(a, s1)
                }
            }"""
        for (target in listOf(C64Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.size shouldBe 3
            errors.errors[0] shouldContain "cannot swap string values"
            errors.errors[1] shouldContain "swap operands must have the same type"
            errors.errors[2] shouldContain "cannot swap string values"
        }
    }
    test("for loop variable cannot be a struct field") {
        val text = """
            main {
                struct S { ubyte x }
                S @shared s
                sub start() {
                    for s.x in 0 to 3 {
                    }
                }
            }"""
        for (target in listOf(C64Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, text, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.single() shouldContain "for loop variable must be a variable, not a struct field"
        }
    }

    test("multi-value return register budgets are validated per target") {
        val nineLongs = """
            main {
                sub many() -> long, long, long, long, long, long, long, long, long {
                    return 0, 0, 0, 0, 0, 0, 0, 0, 0
                }
                sub start() {
                    long @shared l1, l2, l3, l4, l5, l6, l7, l8, l9
                    l1, l2, l3, l4, l5, l6, l7, l8, l9 = many()
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, nineLongs, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.any { it.contains("too many return values for the 6502 target") } shouldBe true
        }
        for (target in listOf(VMTarget(), Amiga500Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, nineLongs, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.any { it.contains("cannot have more than 8 non-float return values") } shouldBe true
        }

        val mixedTooMany = """
            main {
                sub many() -> long, long, long, long, long, long, long, long, ubyte, ubyte {
                    return 0, 0, 0, 0, 0, 0, 0, 0, 0, 0
                }
                sub start() {
                    long @shared l1, l2, l3, l4, l5, l6, l7, l8
                    ubyte @shared b1, b2
                    l1, l2, l3, l4, l5, l6, l7, l8, b1, b2 = many()
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, mixedTooMany, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.any { it.contains("too many return values for the 6502 target") } shouldBe true
        }

        val nineBytes = """
            main {
                sub many() -> ubyte, ubyte, ubyte, ubyte, ubyte, ubyte, ubyte, ubyte, ubyte {
                    return 1, 2, 3, 4, 5, 6, 7, 8, 9
                }
                sub start() {
                    ubyte @shared b1, b2, b3, b4, b5, b6, b7, b8, b9
                    b1, b2, b3, b4, b5, b6, b7, b8, b9 = many()
                }
            }"""
        for (target in listOf(C64Target(), Cx16Target())) {
            compileText(target, false, nineBytes, outputDir, writeAssembly = false) shouldNotBe null
        }
        for (target in listOf(VMTarget(), Amiga500Target(), Amiga1200Target())) {
            val errors = ErrorReporterForTests()
            compileText(target, false, nineBytes, outputDir, writeAssembly = false, errors = errors) shouldBe null
            errors.errors.any { it.contains("cannot have more than 8 non-float return values") } shouldBe true
        }
    }

    test("deref of a struct pointer field inside a not-condition when a local shadows the field name") {
        // The (a).(b^^) -> (a.b)^^ merge in CodeDesugarer must run before the raw-address memread
        // rewrite, otherwise an invalid '.' expression survives into AstChecker.
        val text = """
            main {
              struct S { bool flag  ^^ubyte p }
              S @shared s
              sub start() {
                bool @shared b
                ubyte @shared arr
                ^^ubyte @shared p
                if not s.p^^ { b = true } else { b = false }
              }
            }
        """
        for (target in listOf(VMTarget(), C64Target(), Amiga500Target())) {
            compileText(target, false, text, outputDir, writeAssembly = false) shouldNotBe null
        }
    }
})
