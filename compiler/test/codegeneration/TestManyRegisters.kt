package prog8tests.codegeneration

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import prog8.code.target.Qemu68kTarget
import prog8.code.target.VMTarget
import prog8.intermediate.IRFileReader
import prog8.intermediate.RegisterNum
import prog8.vm.ProgramExitException
import prog8.vm.VirtualMachine
import prog8tests.helpers.compileText
import java.nio.file.Path
import kotlin.io.path.readText

/**
 * A self-checking program (exit status 0) whose IR needs more virtual registers than the 99000 before the
 * reserved syscall registers: 1600 small subroutines, called from a constant repeat loop in main.
 */
internal val manyRegistersProgram: String by lazy {
    val subs = 1600
    val statements = 4
    val sum = (1..16).joinToString(" + ") { "(a ^ $it)" }
    var expected = 0
    repeat(2) {
        for (i in 0 until subs)
            for (j in 0 until statements)
                expected = (expected + (1..16).sumOf { i xor it } + j) and 0xffff
    }
    buildString {
        appendLine("%zeropage basicsafe")
        appendLine("main {")
        appendLine("    uword @shared total")
        appendLine("    sub start() {")
        appendLine("        repeat 2 {")
        for (i in 0 until subs) appendLine("            f$i()")
        appendLine("        }")
        appendLine("        if total != $expected")
        appendLine("            sys.exit(1)")
        appendLine("    }")
        for (i in 0 until subs) {
            appendLine("    sub f$i() {")
            appendLine("        uword @shared a = $i")
            for (j in 0 until statements) appendLine("        total += $sum + $j")
            appendLine("    }")
        }
        appendLine("}")
    }
}

internal fun highestOrdinaryRegister(irFile: Path): Int =
    Regex("""\bf?r(\d+)\b""").findAll(irFile.readText()).map { it.groupValues[1].toInt() }.filterNot { RegisterNum.isReserved(it) }.max()

class TestManyRegisters: FunSpec({
    val outputDir = tempdir().toPath()

    test("a program with more virtual registers than come before the reserved ones runs on the virtual machine") {
        val result = compileText(VMTarget(), true, manyRegistersProgram, outputDir).shouldNotBeNull()
        val irFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        highestOrdinaryRegister(irFile) shouldBeGreaterThan RegisterNum.RESERVED.last
        val vm = VirtualMachine(IRFileReader().read(irFile))
        // about 650000 instructions; a loop counter that a called subroutine overwrites never ends
        val exit = shouldThrow<ProgramExitException> {
            repeat(100) { vm.step(100000) }
        }
        exit.status shouldBe 0
    }

    test("a program with more virtual registers than come before the reserved ones compiles for qemu68k") {
        // too large for the 1 MB that qemu68k programs get, so it is not run
        compileText(Qemu68kTarget(), true, manyRegistersProgram, outputDir, writeAssembly = true, assemble = false).shouldNotBeNull()
    }
})
