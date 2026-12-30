package prog8tests.codegen.new6502

import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import prog8.code.core.CompilationOptions
import prog8.code.core.OutputType
import prog8.code.core.Position
import prog8.code.core.ZeropageType
import prog8.code.target.Cx16Target
import prog8.codegen.new6502.AsmGen
import prog8.intermediate.*
import prog8tests.helpers.ErrorReporterForTests
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * Regression tests for counted-loop code generation in the new 6502 backend.
 */
class TestLoopCodegen : FunSpec({

    val tempRoot = tempdir().toPath()

    fun generateAsmForLoop(loop: IRLoopChunk): List<String> {
        val target = Cx16Target()
        val options = CompilationOptions.builder(target)
            .output(OutputType.RAW)
            .zeropage(ZeropageType.FLOATSAFE)
            .floats(false)
            .compilerVersion("test")
            .memtopAddress(0xffffu)
            .optimize(true)
            .build()
        val program = IRProgram("test", IRSymbolTable(), options, DummyStringEncoder)
        val outputDir = tempRoot.resolve("test-new6502-loop-${System.nanoTime()}")
        program.options.outputDir = outputDir
        val sub = IRSubroutine("test.start", emptyList(), emptyList(), Position.DUMMY)
        sub.chunks.add(loop)
        val block = IRBlock("test", false, IRBlock.Options(), Position.DUMMY)
        block.children.add(sub)
        program.blocks.add(block)

        outputDir.toFile().deleteRecursively()
        outputDir.toFile().mkdirs()
        AsmGen(program, target, ErrorReporterForTests()).generate()
        val asmFile = outputDir.resolve("test.asm")
        check(asmFile.exists()) { "Assembly file not written: $asmFile" }
        return asmFile.readText().lines().map { it.trimStart() }
    }

    test("IRLoopChunk counts in a byte variable of its own, not in Y on the stack") {
        val body = IRCodeChunk(null, null).also {
            it += IRInstructions.memoryOp(Opcode.INCM, IRDataType.BYTE, IRMemory.direct("p8b_main.p8v_sum"))
        }
        val loop = IRLoopChunk("p8_label_gen_1", 5, mutableListOf(body))
        val lines = generateAsmForLoop(loop)
        lines.any { it.startsWith("p8_label_gen_1_counter  .byte") } shouldBe true
        lines.any { it.startsWith("lda  #5") } shouldBe true
        lines.any { it.startsWith("dec  p8_label_gen_1_counter") } shouldBe true
        lines.any { it.startsWith("bne  p8_label_gen_1") } shouldBe true
        val loopLines = lines.dropWhile { !it.startsWith("p8_label_gen_1") || it.contains("counter") }.takeWhile { !it.startsWith("bne  p8_label_gen_1") }
        loopLines.isEmpty() shouldBe false
        loopLines.count { it.startsWith("pha") || it.startsWith("tya") } shouldBe 0
    }

    test("IRLoopChunk with more than 256 trips counts in a word variable") {
        val body = IRCodeChunk(null, null).also {
            it += IRInstructions.memoryOp(Opcode.INCM, IRDataType.BYTE, IRMemory.direct("p8b_main.p8v_sum"))
        }
        val loop = IRLoopChunk("p8_label_gen_1", 300, mutableListOf(body))
        val lines = generateAsmForLoop(loop)
        lines.any { it.startsWith("p8_label_gen_1_counter  .word") } shouldBe true
        lines.any { it.startsWith("dec  p8_label_gen_1_counter+1") } shouldBe true
    }

    test("IRLoopChunk uses a word counter variable for trip counts above 256") {
        val body = IRCodeChunk(null, null).also {
            it += IRInstructions.memoryOp(Opcode.INCM, IRDataType.BYTE, IRMemory.direct("p8b_main.p8v_sum"))
        }
        val loop = IRLoopChunk("p8_label_gen_1", 1000, mutableListOf(body))
        val lines = generateAsmForLoop(loop)
        // the low byte counts down first, so the high byte starts one higher: 1000+256
        lines.any { it.startsWith("lda  #<1256") } shouldBe true
        lines.any { it.startsWith("lda  #>1256") } shouldBe true
        lines.any { it.startsWith("dec  p8_label_gen_1_counter+1") } shouldBe true
        lines.any { it.contains("#1000") } shouldBe false
        lines.any { it.contains("truncated to byte") } shouldBe false
    }

    test("IRLoopChunk supports trip 65536 with a 16-bit counter") {
        val body = IRCodeChunk(null, null).also {
            it += IRInstructions.memoryOp(Opcode.INCM, IRDataType.BYTE, IRMemory.direct("p8b_main.p8v_sum"))
        }
        val loop = IRLoopChunk("p8_label_gen_1", 65536, mutableListOf(body))
        val lines = generateAsmForLoop(loop)
        lines.any { it.startsWith("lda  #<0") } shouldBe true
        lines.any { it.startsWith("lda  #>0") } shouldBe true
        lines.any { it.contains("#65536") } shouldBe false
        lines.any { it.contains("truncated to byte") } shouldBe false
    }
})
