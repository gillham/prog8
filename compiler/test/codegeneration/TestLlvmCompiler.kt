package prog8tests.codegeneration

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.core.test.Enabled
import io.kotest.core.test.TestCase
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import prog8.ast.expressions.NumericLiteral
import prog8.ast.statements.Assignment
import prog8.ast.statements.StructDecl
import prog8.ast.statements.Subroutine
import prog8.ast.statements.VarDecl
import prog8.code.core.BaseDataType
import prog8.code.core.DataType
import prog8.code.core.ICompilationTarget
import prog8.code.core.OutputFiles
import prog8.code.target.Amiga1200Target
import prog8.code.target.Amiga500Target
import prog8.code.target.C128Target
import prog8.code.target.C64Target
import prog8.code.target.Cx16Target
import prog8.code.target.LlvmTarget
import prog8.code.target.LlvmToolLocator
import prog8.code.target.LlvmTripleProfile
import prog8.code.target.PETTarget
import prog8.code.target.Qemu68kTarget
import prog8.code.target.VMTarget
import prog8.codegen.llvm.LlvmProgramRunner
import prog8.code.target.getCompilationTargetByName
import prog8.compiler.CompilationResult
import prog8.intermediate.IRFileReader
import prog8.intermediate.RegisterNum
import prog8.vm.ProgramExitException
import prog8.vm.VirtualMachine
import prog8tests.helpers.ErrorReporterForTests
import prog8tests.helpers.compileText
import prog8tests.helpers.fixturesDir
import prog8tests.helpers.hostLlvmProfile
import prog8tests.helpers.hostLlvmTarget
import prog8tests.helpers.noHostLlvmProfileReason
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText


class TestLlvmCompiler: FunSpec({

    val outputDir = tempdir().toPath()

    for ((name, source) in programs) {
        test("$name: compiles to a .ll file with a C entry point, with and without optimization, which llvm-as accepts when installed") {
            for (optimize in listOf(false, true)) {
                withClue("optimize=$optimize") {
                    val llFile = compiledLlFile(compileText(LlvmTarget(), optimize, source, outputDir))
                    val lines = llFile.readLines()
                    lines shouldContain "define i32 @main(i32 %argc, ptr %argv) {"
                    lines shouldContain "define internal void @main.start() {"
                }
            }
        }
    }

    test("the programs compute the right results as native executables for the host").config(enabledOrReasonIf = requiresNativeLlvm) {
        for ((name, source) in programs) {
            for (optimize in listOf(false, true)) {
                val llFile = compiledLlFile(compileText(hostLlvmTarget, optimize, source, outputDir))
                val (exitCode, output) = buildAndRun(llFile)
                withClue("$name optimize=$optimize: exit code = the number of the failed check; $output") { exitCode shouldBe 0 }
            }
        }
    }

    for ((name, program) in outputPrograms) {
        test("$name: compiles with the llvm64 library, whose console output goes through putchar") {
            for (optimize in listOf(false, true)) {
                withClue("optimize=$optimize") {
                    compiledLlFile(compileText(LlvmTarget(), optimize, program.source, outputDir)).readLines() shouldContain "declare i32 @putchar(i32)"
                }
            }
        }

        test("$name: gives the expected exit code and console output as a native executable for the host, which leaves no files behind").config(enabledOrReasonIf = requiresNativeLlvm) {
            for (optimize in listOf(false, true)) {
                withClue("optimize=$optimize") {
                    val workingDirectory = outputDir.resolve("run")
                    workingDirectory.toFile().deleteRecursively()
                    workingDirectory.createDirectories()
                    val llFile = compiledLlFile(compileText(hostLlvmTarget, optimize, program.source, outputDir))
                    val (exitCode, output) = buildAndRun(llFile, program.input, program.args, workingDirectory)
                    withClue(output) { exitCode shouldBe program.exitCode }
                    output shouldBe program.output
                    withClue("the files left in the working directory") { workingDirectory.listDirectoryEntries() shouldBe emptyList() }
                }
            }
        }
    }

    val getkeyProgram = """
%import textio
%zeropage basicsafe
%option no_sysinit

main {
    sub start() {
        repeat {
            ubyte key = txt.getkey()
            if key == 0
                break
            txt.print_ub(key)
            txt.spc()
            if key == 'l' {
                txt.nl()
                txt.print(txt.readln())
                txt.nl()
            }
        }
    }
}"""

    test("txt.getkey calls the getkey source of the profile, and txt.chrin its getchar; without one, both call getchar") {
        val lines = compiledLlFile(compileText(hostLlvmTarget, false, getkeyProgram, outputDir)).readLines()
        lines.any { it.startsWith("declare i32 @prog8_getkey()") } shouldBe true
        lines.any { it.startsWith("declare i32 @prog8_getchar()") } shouldBe true
        lines.any { it.startsWith("declare i32 @getchar()") } shouldBe false
        val wasmLines = compiledLlFile(compileText(LlvmTarget(4), false, getkeyProgram, outputDir)).readLines()
        wasmLines.any { "@prog8_get" in it } shouldBe false
        wasmLines.any { it.startsWith("declare i32 @getchar()") } shouldBe true
        val chrinOnly = """
%import textio
%zeropage basicsafe

main {
    sub start() {
        txt.print_ub(txt.chrin())
    }
}"""
        withClue("the unused key routines of the library, which stay without optimization") {
            compiledLlFile(compileText(hostLlvmTarget, false, chrinOnly, outputDir)).readLines().any { "@prog8_" in it && "key(" in it } shouldBe false
        }
    }

    val terminalSizeProgram = """
%import textio
%zeropage basicsafe
%option no_sysinit

main {
    sub start() {
        ubyte w, h
        w, h = txt.size()
        txt.print_ub(txt.width())
        txt.spc()
        txt.print_ub(txt.height())
        txt.spc()
        txt.print_ub(w)
        txt.spc()
        txt.print_ub(h)
        txt.spc()
        txt.print_bool(txt.size_changed())
        txt.nl()
        if sys.argc() > 1 {
            repeat 500 {
                if txt.size_changed() {
                    txt.print("changed ")
                    txt.print_ub(txt.width())
                    txt.spc()
                    txt.print_ub(txt.height())
                    txt.nl()
                    return
                }
                sys.wait(1)
            }
            txt.print("no change\n")
        }
    }
}"""

    test("txt.width, height and size call the terminal size of the getkey source, and wasm has none") {
        val nativeLines = compiledLlFile(compileText(hostLlvmTarget, false, terminalSizeProgram, outputDir)).readLines()
        nativeLines.any { it.startsWith("declare i32 @prog8_termsize()") } shouldBe true
        compiledLlFile(compileText(LlvmTarget(4), false, terminalSizeProgram, outputDir)).readLines().any { "@prog8_termsize" in it } shouldBe false
    }

    test("a program with more virtual registers than come before the reserved ones, and a quad syscall, runs in a native executable").config(enabledOrReasonIf = requiresNativeLlvm) {
        val dir = outputDir.resolve("many-registers").createDirectories()
        // fileio.tell gives its quad in r99300, a syscall register that the pool must not hand out as well
        val source = manyRegistersProgram.replace("%zeropage basicsafe", "%import fileio\n%zeropage basicsafe")
            .replace("        if total != ", "        if fileio.tell(0) != -1\n            sys.exit(2)\n        if total != ")
        val llFile = compiledLlFile(compileText(hostLlvmTarget, true, source, dir))
        highestOrdinaryRegister(llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + ".p8ir")) shouldBeGreaterThan RegisterNum.RESERVED.last
        buildAndRun(llFile).first shouldBe 0
    }

    test("txt.width, height and size are the default size when stdout isn't a terminal, in a native executable").config(enabledOrReasonIf = requiresNativeLlvm) {
        for (optimize in listOf(false, true)) {
            val (exitCode, output) = buildAndRun(compiledLlFile(compileText(hostLlvmTarget, optimize, terminalSizeProgram, outputDir)))
            withClue("optimize=$optimize") {
                exitCode shouldBe 0
                output shouldBe "80 25 80 25 false\n"
            }
        }
    }

    test("txt.width, height and size are the terminal's size, and txt.size_changed sees it change, in a pty").config(enabledOrReasonIf = requiresPty) {
        val dir = outputDir.resolve("terminal-size").createDirectories()
        val llFile = compiledLlFile(compileText(hostLlvmTarget, true, terminalSizeProgram, dir))
        val executable = hostExecutable(llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll")))
        LlvmProgramRunner().build(llFile, executable, hostLlvmProfile) shouldBe true
        val script = dir.resolve("run_in_pty.py").also { it.writeText(ptyScript) }
        val (exitCode, output) = execute(checkNotNull(python3), "-I", script.toString(), executable.toString())
        withClue(output) { exitCode shouldBe 0 }
        output.replace("\r", "") shouldBe "132 43 132 43 false\n100 30 100 30 false\nchanged 120 40\n"
    }

    test("txt.waitkey waits for each key, gives 0 at the end of the input, and the txt.KEY_ constants are its codes, in a native executable").config(enabledOrReasonIf = requiresNativeLlvm) {
        val source = """
%import textio
%zeropage basicsafe
%option no_sysinit

main {
    sub start() {
        repeat {
            ubyte key = txt.waitkey()
            when key {
                0 -> break
                txt.KEY_UP -> txt.print("up ")
                txt.KEY_DOWN -> txt.print("down ")
                txt.KEY_LEFT -> txt.print("left ")
                txt.KEY_RIGHT -> txt.print("right ")
                txt.KEY_ENTER -> txt.print("enter ")
                txt.KEY_ESC -> txt.print("esc ")
                txt.KEY_BACKSPACE -> txt.print("backspace ")
                txt.KEY_BREAK -> txt.print("break ")
                else -> txt.chrout(key)
            }
        }
    }
}"""
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val llFile = compiledLlFile(compileText(hostLlvmTarget, optimize, source, outputDir))
                val (exitCode, output) = buildAndRun(llFile, "a\u001b[A\u001b[B\u001b[D\u001b[C\r\u001b\u007f\b\u0003z")
                withClue(output) { exitCode shouldBe 0 }
                output shouldBe "aup down left right enter esc backspace backspace break z"
            }
        }
    }

    test("txt.getkey gives the cursor keys' escape sequences as PETSCII codes, and other sequences as they came, in a native executable").config(enabledOrReasonIf = requiresNativeLlvm) {
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val llFile = compiledLlFile(compileText(hostLlvmTarget, optimize, getkeyProgram, outputDir))
                val (exitCode, output) = buildAndRun(llFile, "a\u001b[A\u001b[B\u001bOC\u001b[1;5D\u001b[3~\u001bx\rl rest\nz")
                withClue(output) { exitCode shouldBe 0 }
                output shouldBe "97 145 17 29 157 27 91 51 126 27 120 13 108 \n rest\n122 "
            }
        }
    }

    test("llvm is another name for the llvm64 target, whose program file is the LLVM IR text") {
        getCompilationTargetByName("llvm").name shouldBe LlvmTarget.NAME64
        getCompilationTargetByName("LLVM64").name shouldBe LlvmTarget.NAME64
        compiledLlFile(compileText(LlvmTarget(), false, programs.getValue("arithmetic expressions"), outputDir)).toString() shouldEndWith ".ll"
    }

    test("diskio.directory calls the directory routines that the triple profile names, and fails without its dirent layout") {
        val source = """
%import diskio
%zeropage basicsafe

main {
    sub start() {
        void diskio.directory()
    }
}"""
        val mac = compiledLlFile(compileText(getCompilationTargetByName("llvm64", "x86_64-apple-macosx"), false, source,
            outputDir.resolve("dir-mac").createDirectories(), assemble = false)).readLines()
        mac shouldContain $$"declare ptr @opendir$INODE64(ptr)"
        mac shouldContain $$"declare ptr @readdir$INODE64(ptr)"
        mac.any { it.contains("getelementptr inbounds i8, ptr %dirent, i32 21") } shouldBe true
        val bare = compiledLlFile(compileText(getCompilationTargetByName("llvm32", "riscv32-unknown-elf"), false, source,
            outputDir.resolve("dir-riscv").createDirectories(), assemble = false)).readLines()
        bare.count { it.contains("opendir") || it.contains("readdir") } shouldBe 0
    }

    test("a -triple profile sets the triple and data layout of the LLVM module, and is kept in the .p8ir file") {
        val dir = outputDir.resolve("x86_64").createDirectories()
        val target = getCompilationTargetByName("llvm64", "x86_64-unknown-linux-gnu")
        val result = compileText(target, false, programs.getValue("arithmetic expressions"), dir, assemble = false).shouldNotBeNull()
        val lines = compiledLlFile(result).readLines()
        lines.any { it == "target triple = \"x86_64-unknown-linux-gnu\"" } shouldBe true
        lines.any { it == "target datalayout = \"e-m:e-p270:32:32-p271:32:32-p272:64:64-i64:64-i128:128-f80:128-n8:16:32:64-S128\"" } shouldBe true

        val irFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        val irTarget = IRFileReader().read(irFile).options.compTarget as LlvmTarget
        irTarget.name shouldBe LlvmTarget.NAME64
        irTarget.profile.name shouldBe "x86_64-unknown-linux-gnu"
    }

    test("the -Xcompile and -Xlink arguments are kept in the .p8ir file unchanged and in order") {
        val dir = outputDir.resolve("extra-args").createDirectories()
        val compileArgs = listOf("-g", "-mllvm", "-x=1")
        val linkArgs = listOf("-L/a b", "-lfoo", "back\\slash", "two\nlines", " spaced ")
        val target = getCompilationTargetByName("llvm32", "riscv32-unknown-elf", compileArgs, linkArgs)
        val result = compileText(target, false, programs.getValue("arithmetic expressions"), dir, assemble = false).shouldNotBeNull()
        val irFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        val irTarget = IRFileReader().read(irFile).options.compTarget as LlvmTarget
        irTarget.profile.name shouldBe "riscv32-unknown-elf"
        irTarget.extraCompileArgs shouldBe compileArgs
        irTarget.extraLinkArgs shouldBe linkArgs
        irTarget.clangOption shouldBe null
    }

    test("the -clang option is kept in the .p8ir file") {
        val dir = outputDir.resolve("clang-option").createDirectories()
        val clang = "/opt/some llvm/bin/clang=x"
        val target = getCompilationTargetByName("llvm32", "riscv32-unknown-elf", clang = clang)
        val result = compileText(target, false, programs.getValue("arithmetic expressions"), dir, assemble = false).shouldNotBeNull()
        val irFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        (IRFileReader().read(irFile).options.compTarget as LlvmTarget).clangOption shouldBe clang
    }

    test("the -O level gives the optsize and minsize attributes on every function, and the clang -O option; z by default on llvm16") {
        fun target(pointerSize: Int, level: String?) = getCompilationTargetByName(mapOf(2 to "llvm16", 4 to "llvm32", 8 to "llvm64").getValue(pointerSize),
            if (pointerSize == 2) "mos-sim" else null, optLevel = level) as LlvmTarget
        target(2, null).optLevel shouldBe "z"
        target(4, null).optLevel shouldBe "2"
        target(8, null).optLevel shouldBe "2"
        target(2, null).functionAttributes shouldBe listOf("minsize", "optsize")
        target(8, "s").functionAttributes shouldBe listOf("optsize")
        target(2, "2").functionAttributes shouldBe emptyList()
        LlvmTarget(4, extraCompileArgs = listOf("-g", "-O1"), optLevelOption = "3").compileArgs shouldBe listOf("-O3", "-g", "-O1")
        shouldThrow<IllegalArgumentException> { target(8, "fast") }
        shouldThrow<IllegalArgumentException> { getCompilationTargetByName("c64", optLevel = "z") }

        fun defines(level: String?): List<String> {
            val dir = outputDir.resolve("optlevel-${level ?: "default"}").createDirectories()
            val result = compileText(target(2, level), false, programs.getValue("arithmetic expressions"), dir, assemble = false).shouldNotBeNull()
            val llFile = compiledLlFile(result)
            if (level != null)
                (IRFileReader().read(result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")).options.compTarget as LlvmTarget).optLevelOption shouldBe level
            return llFile.readLines()
        }
        defines(null).let { lines ->
            lines.filter { it.startsWith("define ") }.all { it.endsWith(" #0 {") } shouldBe true
            lines.any { it == "attributes #0 = { minsize optsize }" } shouldBe true
        }
        defines("2").count { it.contains("#0") } shouldBe 0
        defines("s").any { it == "attributes #0 = { optsize }" } shouldBe true
    }

    test("-Xcompile and -Xlink arguments are only accepted for the llvm targets") {
        shouldThrow<IllegalArgumentException> { getCompilationTargetByName("cx16", extraLinkArgs = listOf("-lfoo")) }
        shouldThrow<IllegalArgumentException> { getCompilationTargetByName("virtual", extraCompileArgs = listOf("-g")) }
        (getCompilationTargetByName("llvm", extraLinkArgs = listOf("-lfoo")) as LlvmTarget).extraLinkArgs shouldBe listOf("-lfoo")
    }

    test("-Xlink links an extra static library into a native executable").config(enabledOrReasonIf = requiresNativeLlvmAndAr) {
        val ar = checkNotNull(llvmAr)
        linksExtraLibrary(outputDir, hostLlvmTarget, "native-library", ar) { source, objectFile ->
            listOf(clangOf(hostLlvmProfile), "-c", source.toString(), "-o", objectFile.toString())
        }
    }

    test("-Xlink links an extra static library into an llvm32 wasm32 program").config(enabledOrReasonIf = requiresWasmAndAr) {
        val ar = checkNotNull(llvmAr)
        val sysroot = System.getenv("WASI_SYSROOT") ?: "/opt/homebrew/opt/wasi-libc/share/wasi-sysroot"
        linksExtraLibrary(outputDir, LlvmTarget(4), "wasm-library", ar) { source, objectFile ->
            listOf(clangOf(LlvmTarget(4).profile), "--target=wasm32-wasip1", "--sysroot=$sysroot", "-c", source.toString(), "-o", objectFile.toString())
        }
    }

    test("-Xlink links an extra static library into an llvm32 bare metal ARM program").config(enabledOrReasonIf = requiresArm) {
        val gcc = checkNotNull(armProfile.linkCommand).first()
        linksExtraLibrary(outputDir, armTarget(), "arm-library", archiverBeside(gcc)) { source, objectFile ->
            listOf(gcc, "-mcpu=cortex-a15", "-mfloat-abi=hard", "-mfpu=neon-vfpv4", "-c", source.toString(), "-o", objectFile.toString())
        }
    }

    test("-Xlink links an extra static library into an llvm32 bare metal RISC-V program").config(enabledOrReasonIf = requiresRiscvOnThePath) {
        val gcc = checkNotNull(riscvGcc).toString()
        linksExtraLibrary(outputDir, riscvTarget(), "riscv-library", archiverBeside(gcc)) { source, objectFile ->
            listOf(gcc, "-march=rv32imafdc_zicsr", "-mabi=ilp32d", "-c", source.toString(), "-o", objectFile.toString())
        }
    }

    test("the programs without 64-bit addresses compile for the llvm32 target, with 4-byte pointers, which llvm-as accepts when installed") {
        val dir = outputDir.resolve("llvm32").createDirectories()
        val sources = programs.filterKeys { it !in programsWith64BitAddresses } + outputPrograms.mapValues { it.value.source }
        for ((name, source) in sources) {
            for (optimize in listOf(false, true)) {
                withClue("$name optimize=$optimize") {
                    val lines = compiledLlFile(compileText(LlvmTarget(4), optimize, source, dir)).readLines()
                    lines shouldContain "target triple = \"wasm32-unknown-wasip1\""
                    lines shouldContain "define i32 @__main_argc_argv(i32 %argc, ptr %argv) {"
                    lines.none { it.startsWith("declare void @llvm.mem") && "i64" in it } shouldBe true
                }
            }
        }
    }

    test("the llvm32 programs without 64-bit addresses compute the right results as wasm32 programs under wasmtime").config(enabledOrReasonIf = requiresWasm) {
        val dir = outputDir.resolve("wasm").createDirectories()
        for ((name, source) in programs.filterKeys { it !in programsWith64BitAddresses && it !in notRunUnderWasmtime }) {
            for (optimize in listOf(false, true)) {
                val llFile = compiledLlFile(compileText(LlvmTarget(4), optimize, source, dir))
                val (exitCode, output) = buildAndRunWasm(llFile)
                withClue("$name optimize=$optimize: exit code = the number of the failed check; $output") { exitCode shouldBe 0 }
            }
        }
    }

    for ((name, program) in outputPrograms.filterKeys { it !in notRunUnderWasmtime }) {
        test("$name: gives the expected exit code and console output as an llvm32 wasm32 program under wasmtime, which leaves no files behind").config(enabledOrReasonIf = requiresWasm) {
            for (optimize in listOf(false, true)) {
                withClue("optimize=$optimize") {
                    val workingDirectory = outputDir.resolve("wasm-run")
                    workingDirectory.toFile().deleteRecursively()
                    workingDirectory.createDirectories()
                    val llFile = compiledLlFile(compileText(LlvmTarget(4), optimize, program.source, outputDir.resolve("wasm").createDirectories()))
                    val (exitCode, output) = buildAndRunWasm(llFile, program.input, program.args, workingDirectory)
                    withClue(output) { exitCode shouldBe program.exitCode }
                    output shouldBe program.output
                    withClue("the files left in the working directory") { workingDirectory.listDirectoryEntries() shouldBe emptyList() }
                }
            }
        }
    }

    test("on llvm32, call() and goto reach subroutines through void () entries under wasmtime, also those that return a value").config(enabledOrReasonIf = requiresWasm) {
        val dir = outputDir.resolve("wasm-indirect").createDirectories()
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val llFile = compiledLlFile(compileText(LlvmTarget(4), optimize, indirectCalls32.source, dir))
                val lines = llFile.readLines()
                lines.any { it.startsWith("define internal void @.indirect.main.answer()") } shouldBe true
                lines.none { it.trim().startsWith("%calli") } shouldBe true
                val (exitCode, output) = buildAndRunWasm(llFile)
                withClue(output) { exitCode shouldBe indirectCalls32.exitCode }
                output shouldBe indirectCalls32.output
            }
        }
    }

    test("launchEmulator builds an llvm32 program into a .wasm file next to the .ll file and runs it with wasmtime").config(enabledOrReasonIf = requiresWasm) {
        val dir = outputDir.resolve("wasm-launched").createDirectories()
        val llFile = compiledLlFile(compileText(LlvmTarget(4), false, nativeHello.source, dir))
        val wasm = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + ".wasm")
        withClue("a compile without -o only writes the LLVM IR") { wasm.exists() shouldBe false }
        val printed = printedOnStdout { LlvmTarget(4).launchEmulator(1, llFile, quiet = false) }
        printed shouldContain "Building $wasm from $llFile with ${clangOf(LlvmTarget(4).profile)}..."
        printed shouldContain "Running $wasm..."
        printed shouldContain "Program exited with status 42"
        wasm.exists() shouldBe true
    }

    test("an llvm32 extsub whose signature doesn't match the C function fails to link, the matching one runs").config(enabledOrReasonIf = requiresWasm) {
        fun strlenProgram(returnType: String) = """
            %zeropage basicsafe
            main {
                extsub strlen(str s) -> $returnType
                sub start() {
                    sys.exit(lsb(strlen("hello")))
                }
            }"""
        val dir = outputDir.resolve("wasm-signatures").createDirectories()
        // size_t is 32 bits on wasm32, so a uquad result is the wrong signature
        val mismatched = compiledLlFile(compileText(LlvmTarget(4), false, strlenProgram("uquad"), dir))
        val (status, output) = buildAndRunWasm(mismatched)
        status shouldNotBe 0
        output shouldContain "signature mismatch"
        val wasm = mismatched.resolveSibling(mismatched.fileName.toString().removeSuffix(".ll") + ".wasm")
        shouldNotThrowAny { LlvmTarget(4).launchEmulator(1, mismatched, quiet = true) }
        wasm.exists() shouldBe false
        val matching = compiledLlFile(compileText(LlvmTarget(4), false, strlenProgram("long"), dir))
        buildAndRunWasm(matching).first shouldBe 5
    }

    test("the llvm32 programs without 64-bit addresses compute the right results as Emscripten programs under node").config(enabledOrReasonIf = requiresEmscripten) {
        val dir = outputDir.resolve("emscripten").createDirectories()
        for ((name, source) in programs.filterKeys { it !in programsWith64BitAddresses && it !in notRunUnderEmscripten }) {
            for (optimize in listOf(false, true)) {
                val llFile = compiledLlFile(compileText(emscriptenTarget(), optimize, source, dir))
                val (exitCode, output) = buildAndRunEmscripten(llFile)
                withClue("$name optimize=$optimize: exit code = the number of the failed check; $output") { exitCode shouldBe 0 }
            }
        }
    }

    for ((name, program) in outputPrograms.filterKeys { it !in notRunUnderEmscripten }) {
        test("$name: gives the expected exit code and console output as an llvm32 Emscripten program under node, which leaves no files behind").config(enabledOrReasonIf = requiresEmscripten) {
            for (optimize in listOf(false, true)) {
                withClue("optimize=$optimize") {
                    // a program prints the name of its working directory
                    val workingDirectory = outputDir.resolve("emscripten-run").resolve("run")
                    workingDirectory.toFile().deleteRecursively()
                    workingDirectory.createDirectories()
                    val llFile = compiledLlFile(compileText(emscriptenTarget(), optimize, program.source, outputDir.resolve("emscripten").createDirectories()))
                    val (exitCode, output) = buildAndRunEmscripten(llFile, program.input, program.args, workingDirectory)
                    withClue(output) { exitCode shouldBe program.exitCode }
                    output shouldBe program.output
                    withClue("the files left in the working directory") { workingDirectory.listDirectoryEntries() shouldBe emptyList() }
                }
            }
        }
    }

    test("on llvm32 with Emscripten, call() and goto reach subroutines through void () entries under node, also those that return a value").config(enabledOrReasonIf = requiresEmscripten) {
        val dir = outputDir.resolve("emscripten-indirect").createDirectories()
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val llFile = compiledLlFile(compileText(emscriptenTarget(), optimize, indirectCalls32.source, dir))
                llFile.readLines().any { it.startsWith("define internal void @.indirect.main.answer()") } shouldBe true
                val (exitCode, output) = buildAndRunEmscripten(llFile)
                withClue(output) { exitCode shouldBe indirectCalls32.exitCode }
                output shouldBe indirectCalls32.output
            }
        }
    }

    test("launchEmulator links an llvm32 Emscripten program into a single .js file next to the .ll file and runs it with node").config(enabledOrReasonIf = requiresEmscriptenOnThePath) {
        val dir = outputDir.resolve("emscripten-launched").createDirectories()
        val llFile = compiledLlFile(compileText(emscriptenTarget(), false, nativeHello.source, dir))
        val js = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + ".js")
        val printed = printedOnStdout { emscriptenTarget().launchEmulator(1, llFile, quiet = false) }
        printed shouldContain "Running $js..."
        printed shouldContain "Program exited with status 42"
        js.exists() shouldBe true
        llFile.resolveSibling("${js.fileName}.o").exists() shouldBe false
        llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + ".wasm").exists() shouldBe false
    }

    test("an llvm32 Emscripten extsub whose signature doesn't match the C function fails to link, the matching one runs").config(enabledOrReasonIf = requiresEmscripten) {
        fun strlenProgram(returnType: String) = """
            %zeropage basicsafe
            main {
                extsub strlen(str s) -> $returnType
                sub start() {
                    sys.exit(lsb(strlen("hello")))
                }
            }"""
        val dir = outputDir.resolve("emscripten-signatures").createDirectories()
        val mismatched = compiledLlFile(compileText(emscriptenTarget(), false, strlenProgram("uquad"), dir))
        val (status, output) = buildAndRunEmscripten(mismatched)
        status shouldNotBe 0
        output shouldContain "signature mismatch"
        val matching = compiledLlFile(compileText(emscriptenTarget(), false, strlenProgram("long"), dir))
        buildAndRunEmscripten(matching).first shouldBe 5
    }

    test("the llvm32 programs without 64-bit addresses compute the right results as bare metal ARM programs on qemu").config(enabledOrReasonIf = requiresArm) {
        val dir = outputDir.resolve("arm").createDirectories()
        for ((name, source) in programs.filterKeys { it !in programsWith64BitAddresses && it !in notRunOnArm }) {
            for (optimize in listOf(false, true)) {
                val llFile = compiledLlFile(compileText(armTarget(), optimize, source, dir))
                val (exitCode, output) = buildAndRunArm(llFile)
                withClue("$name optimize=$optimize: exit code = the number of the failed check; $output") { exitCode shouldBe 0 }
            }
        }
    }

    for ((name, program) in outputPrograms.filterKeys { it !in notRunOnArm }) {
        test("$name: gives the expected exit code and console output as an llvm32 bare metal ARM program on qemu, which leaves no files behind").config(enabledOrReasonIf = requiresArm) {
            for (optimize in listOf(false, true)) {
                withClue("optimize=$optimize") {
                    val workingDirectory = outputDir.resolve("arm-run")
                    workingDirectory.toFile().deleteRecursively()
                    workingDirectory.createDirectories()
                    val llFile = compiledLlFile(compileText(armTarget(), optimize, program.source, outputDir.resolve("arm").createDirectories()))
                    val (exitCode, output) = buildAndRunArm(llFile, program.input, program.args, workingDirectory)
                    withClue(output) { exitCode shouldBe program.exitCode }
                    output shouldBe program.output
                    withClue("the files left in the working directory") { workingDirectory.listDirectoryEntries() shouldBe emptyList() }
                }
            }
        }
    }

    test("launchEmulator links an llvm32 program for bare metal ARM into a .elf file next to the .ll file and runs it on qemu").config(enabledOrReasonIf = requiresArm) {
        val dir = outputDir.resolve("arm-launched").createDirectories()
        val llFile = compiledLlFile(compileText(armTarget(), false, nativeHello.source, dir))
        val elf = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + ".elf")
        val printed = printedOnStdout { armTarget().launchEmulator(1, llFile, quiet = false) }
        printed shouldContain "Building $elf from $llFile with ${clangOf(armTarget().profile)}..."
        printed shouldContain "Running $elf..."
        printed shouldContain "Program exited with status 42"
        elf.exists() shouldBe true
        llFile.resolveSibling("${elf.fileName}.o").exists() shouldBe false
        llFile.resolveSibling("${elf.fileName}.qemu-semihosting-console.c").exists() shouldBe false
    }

    test("the llvm32 programs without 64-bit addresses compute the right results as bare metal RISC-V programs on qemu").config(enabledOrReasonIf = requiresRiscv) {
        val dir = outputDir.resolve("riscv").createDirectories()
        for ((name, source) in programs.filterKeys { it !in programsWith64BitAddresses && it !in notRunOnRiscv }) {
            for (optimize in listOf(false, true)) {
                val llFile = compiledLlFile(compileText(riscvTarget(), optimize, source, dir))
                val (exitCode, output) = buildAndRunRiscv(llFile)
                withClue("$name optimize=$optimize: exit code = the number of the failed check; $output") { exitCode shouldBe 0 }
            }
        }
    }

    for ((name, program) in outputPrograms.filterKeys { it !in notRunOnRiscv }) {
        test("$name: gives the expected exit code and console output as an llvm32 bare metal RISC-V program on qemu, which leaves no files behind").config(enabledOrReasonIf = requiresRiscv) {
            for (optimize in listOf(false, true)) {
                withClue("optimize=$optimize") {
                    val workingDirectory = outputDir.resolve("riscv-run")
                    workingDirectory.toFile().deleteRecursively()
                    workingDirectory.createDirectories()
                    val llFile = compiledLlFile(compileText(riscvTarget(), optimize, program.source, outputDir.resolve("riscv").createDirectories()))
                    val (exitCode, output) = buildAndRunRiscv(llFile, program.input, program.args, workingDirectory)
                    withClue(output) { exitCode shouldBe program.exitCode }
                    output shouldBe program.output
                    withClue("the files left in the working directory") { workingDirectory.listDirectoryEntries() shouldBe emptyList() }
                }
            }
        }
    }

    test("launchEmulator links an llvm32 program for bare metal RISC-V with its boot code into a .elf file and runs it on qemu, leaving no build files behind")
        .config(enabledOrReasonIf = requiresRiscvOnThePath) {
        val dir = outputDir.resolve("riscv-launched").createDirectories()
        val llFile = compiledLlFile(compileText(riscvTarget(), false, nativeHello.source, dir))
        val elf = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + ".elf")
        val printed = printedOnStdout { riscvTarget().launchEmulator(1, llFile, quiet = false) }
        printed shouldContain "Running $elf..."
        printed shouldContain "Program exited with status 42"
        elf.exists() shouldBe true
        llFile.resolveSibling("${elf.fileName}.o").exists() shouldBe false
        llFile.resolveSibling("${elf.fileName}.riscv32-qemu-virt-boot.S").exists() shouldBe false
        llFile.resolveSibling("${elf.fileName}.qemu-semihosting-console.c").exists() shouldBe false
    }

    test("launchEmulator builds a native executable next to the .ll file and runs it").config(enabledOrReasonIf = requiresNativeLlvm) {
        val dir = outputDir.resolve("launched").createDirectories()
        val llFile = compiledLlFile(compileText(hostLlvmTarget, false, nativeHello.source, dir))
        val executable = hostExecutable(llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll")))
        withClue("a compile without -o only writes the LLVM IR") { executable.exists() shouldBe false }
        val printed = printedOnStdout { hostLlvmTarget.launchEmulator(1, llFile, quiet = false) }
        printed shouldContain "Building $executable from $llFile with ${clangOf(hostLlvmTarget.profile)}..."
        printed shouldContain "Running $executable..."
        printed shouldContain "Program exited with status 42"
        withClue("$executable should be executable") { Files.isExecutable(executable) shouldBe true }
        execute(executable.toString()) shouldBe (nativeHello.exitCode to nativeHello.output)

        val selfChecking = compiledLlFile(compileText(hostLlvmTarget, true, programs.getValue("64-bit quad and uquad integers"), dir))
        printedOnStdout { hostLlvmTarget.launchEmulator(1, selfChecking, quiet = false) } shouldContain "Program exited with status 0"
    }

    test("launchEmulator gives the program its arguments natively").config(enabledOrReasonIf = requiresNativeLlvm) {
        launchesWithArguments(hostLlvmTarget, outputDir.resolve("arguments-native"))
    }

    test("launchEmulator gives the program its arguments after the file in the run command, under wasmtime").config(enabledOrReasonIf = requiresWasm) {
        launchesWithArguments(LlvmTarget(4), outputDir.resolve("arguments-wasm"))
    }

    test("launchEmulator gives the program its arguments under node").config(enabledOrReasonIf = requiresEmscriptenOnThePath) {
        launchesWithArguments(emscriptenTarget(), outputDir.resolve("arguments-emscripten"))
    }

    test("launchEmulator gives the program its arguments through the semihosting command line on bare metal ARM").config(enabledOrReasonIf = requiresArm) {
        launchesWithArguments(armTarget(), outputDir.resolve("arguments-arm"))
    }

    test("launchEmulator gives the program its arguments through the semihosting command line, which the boot code splits, on bare metal RISC-V")
        .config(enabledOrReasonIf = requiresRiscvOnThePath) {
        launchesWithArguments(riscvTarget(), outputDir.resolve("arguments-riscv"))
    }

    test("%link libraries of all modules reach the link of -o and of launchEmulator, once each, with files relative to their module")
        .config(enabledOrReasonIf = requiresNativeLlvm) {
        val dir = outputDir.resolve("link-directive").createDirectories()
        // the Microsoft C library has no separate math library
        val system = if (checkNotNull(hostLlvmProfile).triple.endsWith("-windows-msvc")) "kernel32" else "m"
        val libraryDir = dir.resolve("lib dir").createDirectories()
        val source = libraryDir.resolve("tripler.c").also { it.writeText("int p8test_triple(int x) { return x * 3; }\n") }
        val objectFile = libraryDir.resolve("tripler.o")
        withClue("compiling the library") {
            execute(clangOf(hostLlvmProfile), "-c", source.toString(), "-o", objectFile.toString(), profile = hostLlvmProfile).first shouldBe 0
        }
        dir.resolve("tripler.p8").writeText("""
            %link "lib dir/tripler.o", "$system"
            tripler {
                extsub p8test_triple(word x) -> word
            }""")
        val program = """
            %import tripler
            %zeropage basicsafe
            %link "$system"
            main {
                sub start() {
                    word @shared x = 14
                    sys.exit(lsb(tripler.p8test_triple(x)))
                }
            }"""
        val result = compileText(hostLlvmTarget, false, program, dir).shouldNotBeNull()
        result.compilationOptions.linkLibraries shouldBe listOf(objectFile.toRealPath().toString(), "-l$system")
        val irFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
        withClue("kept in the .p8ir file") { IRFileReader().read(irFile).options.linkLibraries shouldBe result.compilationOptions.linkLibraries }
        val llFile = compiledLlFile(result)
        withClue("the -emu build gets the libraries from the compilation") {
            printedOnStdout { hostLlvmTarget.launchEmulator(1, llFile, quiet = false, emptyList(), result.compilationOptions.linkLibraries) } shouldContain
                "Program exited with status 42"
        }
        compileText(hostLlvmTarget, false, program, dir, outputFile = dir.resolve("linked")).shouldNotBeNull()
        execute(hostExecutable(dir.resolve("linked")).toString()).first shouldBe 42
    }

    test("%link takes library names and existing files, at module level, on the llvm targets only") {
        val dir = outputDir.resolve("link-errors").createDirectories()
        val src = """
            %link "nosuchfile.a", "-Wl,-x", "a b", ""
            %link
            main {
                %link "m"
                sub start() {
                }
            }"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, src, dir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.map { it.substringAfter(": ") } shouldBe listOf(
            "library file not found: nosuchfile.a",
            "a library name can't start with '-'; pass linker options with -Xlink instead",
            "a library name can't contain whitespace",
            "a library name can't be empty",
            "invalid link directive, expected one or more library names or files: \"name\" [, \"name\"...]",
            "this directive may only occur at module level")

        val vmErrors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(VMTarget(), false, "%link \"m\"\nmain {\n sub start() {\n }\n}", dir, errors = vmErrors, writeAssembly = false) shouldBe null
        vmErrors.errors.single() shouldContain "%link is only available on the llvm targets"
    }

    test("llvm16 compiles to a .ll file for the mos triple, with 16-bit addresses and C int, without LLVM_MOS or llvm-mos") {
        val source = """
%zeropage basicsafe
main {
    sub start() {
        ubyte[10] @shared buffer
        uword @shared index = 3
        pointer @shared p = &buffer
        p += index
        @(p) = 42
        sys.exit(buffer[3])
    }
}"""
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val dir = outputDir.resolve("llvm16-$optimize").createDirectories()
                val lines = compiledLlFile(compileText(LlvmTarget(2), optimize, source, dir, assemble = false)).readLines()
                lines shouldContain "target triple = \"mos\""
                lines shouldContain "target datalayout = \"e-m:e-p:16:8-p1:8:8-i16:8-i32:8-i64:8-f32:8-f64:8-a:8-Fi8-n8\""
                lines shouldContain "define i16 @main() #0 {"
                lines.any { it.startsWith("@main.start.p = ") && it.contains(" i16 ") } shouldBe true
                lines.count { it.contains(" i64") && !it.startsWith("@sys.") } shouldBe 0
            }
        }
        val pointerSum = compiledLlFile(compileText(LlvmTarget(2), false, source, outputDir.resolve("llvm16-add").createDirectories(), assemble = false)).readLines()
        pointerSum.any { it.trim().matches(Regex("""%\S+ = add i16 %\S+, %\S+""")) } shouldBe true
    }

    test("a profile whose tool_path variable isn't set still compiles to a checked .ll file, only a build needs its tools") {
        val dir = outputDir.resolve("unset-tool-path").createDirectories()
        val profileFile = dir.resolve("unsettools.properties").also {
            it.writeText("triple = z80-unknown-none-z88dk\n" +
                "datalayout = e-m:o-p:16:8-i16:8-i32:8-i64:8-i128:8-f16:8-f32:8-f64:8-f128:8-a:8-n8:16\n" +
                "c_int_size = 2\nc_long_size = 4\n" +
                $$"tool_path = ${PROG8_TEST_NEVER_SET}/bin\n" + $$"tool_env = ZZTEST=${PROG8_TEST_NEVER_SET}\n")
        }
        val source = "%zeropage basicsafe\nmain {\n sub start() {\n  ubyte @shared b = 3\n }\n}"
        compiledLlFile(compileText(LlvmTarget(2, LlvmTripleProfile.load(profileFile)), false, source, dir)).exists() shouldBe true
    }

    test("llvm16 indexes arrays of more than 256 bytes with the whole word index") {
        val source = """
%zeropage basicsafe
main {
    bool[512] composite
    sub start() {
        uword @shared i = 300
        composite[i] = true
        sys.exit(composite[i] as ubyte)
    }
}"""
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val dir = outputDir.resolve("llvm16-bigindex-$optimize").createDirectories()
                val lines = compiledLlFile(compileText(LlvmTarget(2), optimize, source, dir, assemble = false)).readLines().map { it.trim() }
                lines.count { it.contains("getelementptr i8, ptr @main.composite, i16 %") } shouldBe 2
                lines.count { it.matches(Regex("""%\S+ = trunc i16 %\S+ to i8""")) } shouldBe 0
            }
        }
    }

    test("floats are a clear error on llvm16: a float variable, a float value, %import floats and %option enable_floats") {
        val sources = listOf(
            "main {\n sub start() {\n float @shared f = 1.5\n }\n}",
            "main {\n sub start() {\n ubyte @shared b = 3\n uword @shared w = (b as float * 1.5) as uword\n }\n}",
            "%import floats\nmain {\n sub start() {\n }\n}",
            "%import floats\n%import textio\nmain {\n sub start() {\n txt.print_f(floats.sin(1.0))\n }\n}",
            "%option enable_floats\nmain {\n sub start() {\n }\n}")
        for (source in sources) {
            withClue(source) {
                val errors = ErrorReporterForTests()
                compileText(LlvmTarget(2), false, source, outputDir, errors = errors, assemble = false) shouldBe null
                errors.errors.shouldNotBeEmpty()
                errors.errors.forEach { it shouldContain "floats are not supported yet on the llvm16 target" }
            }
        }
        compileText(LlvmTarget(4), false, sources[1], outputDir, assemble = false) shouldNotBe null
    }

    test("llvm16 accesses constant addresses and memory-mapped variables at their real address, volatile inside the io_ranges") {
        val source = $$"""
%zeropage basicsafe
main {
    &ubyte border = $d020
    &ubyte[1000] screen = $0400
    &uword zpword = $fb
    struct Node {
        ubyte value
        ^^Node next
    }
    sub start() {
        ubyte @shared i = 5
        border = 1
        border = 2
        screen[i] = 42
        screen[10] = 43
        zpword = 1234
        @(0) = 47
        @(1) = 55
        @(1) = 56
        @($c000) = 9
        ^^Node @shared head = 0
        if head != 0
            i++
        cx16.r0 = 99
        sys.exit(i + lsb(cx16.r0) + @(1))
    }
}"""
        fun llLines(target: LlvmTarget, optimize: Boolean, dirName: String) =
            compiledLlFile(compileText(target, optimize, source, outputDir.resolve(dirName).createDirectories(), assemble = false)).readLines().map { it.trim() }
        val nullAccess = Regex("""^(%\S+ = load|store) .*, ptr null\b.*""")

        for (optimize in listOf(false, true)) {
            withClue("mos-c64 optimize=$optimize") {
                val lines = llLines(LlvmTarget(2, LlvmTripleProfile.resolve("mos-c64")), optimize, "llvm16-c64-$optimize")
                lines.count { it == "store volatile i8 1, ptr inttoptr (i16 -12256 to ptr)" } shouldBe 1
                lines.count { it == "store volatile i8 2, ptr inttoptr (i16 -12256 to ptr)" } shouldBe 1
                lines.count { it == "store volatile i8 47, ptr inttoptr (i16 0 to ptr)" } shouldBe 1
                lines.count { it == "store volatile i8 55, ptr inttoptr (i16 1 to ptr)" } shouldBe 1
                lines.count { it == "store volatile i8 56, ptr inttoptr (i16 1 to ptr)" } shouldBe 1
                lines.any { it.matches(Regex("""%\S+ = load volatile i8, ptr inttoptr \(i16 1 to ptr\)""")) } shouldBe true
                // mos-c64 has io_ranges = *, so every constant address is volatile
                lines.count { it == "store volatile i8 9, ptr inttoptr (i16 -16384 to ptr)" } shouldBe 1
                lines.count { it.startsWith("store volatile i16 1234, ptr inttoptr (i16 251 to ptr)") } shouldBe 1
                lines.count { it.matches(nullAccess) } shouldBe 0
                lines.count { it.startsWith("@.memmapped.") && !it.startsWith("@.memmapped.ff0000 ") } shouldBe 0
                lines.any { it.startsWith("store i16 99, ptr @.memmapped.ff0000") } shouldBe true
            }
        }
        val c64 = llLines(LlvmTarget(2, LlvmTripleProfile.resolve("mos-c64")), false, "llvm16-c64-screen")
        c64.any { it.matches(Regex("""store volatile i8 %\S+, ptr inttoptr \(i16 1034 to ptr\)""")) } shouldBe true
        c64.any { it.matches(Regex("""%\S+ = getelementptr i8, ptr inttoptr \(i16 1024 to ptr\), i16 %\S+""")) } shouldBe true
        c64 shouldContain "@main.start.head = global ptr null"
        c64.any { it.matches(Regex("""%\S+ = icmp (eq|ne) i16 %\S+, 0""")) } shouldBe true

        val sim = llLines(LlvmTarget(2, LlvmTripleProfile.resolve("mos-sim")), false, "llvm16-sim")
        sim shouldContain "store i8 1, ptr inttoptr (i16 -12256 to ptr)"
        sim shouldContain "store i8 55, ptr inttoptr (i16 1 to ptr)"
        sim shouldContain "store volatile i8 47, ptr inttoptr (i16 0 to ptr)"

        val emulated = llLines(LlvmTarget(4), false, "llvm32-memmapped")
        listOf(".memmapped.d020", ".memmapped.400", ".memmapped.fb", ".memmapped.ff0000").forEach { name -> emulated.any { it.startsWith("@$name = ") } shouldBe true }
        emulated shouldContain "store i8 1, ptr @.memmapped.d020"
        emulated shouldContain "store i8 47, ptr null"
        emulated.count { it.contains("volatile") } shouldBe 0
    }

    test("sys.inp and sys.outp call the C library's inp and outp with the 16-bit port on the z80, and do nothing on the 6502") {
        val source = $$"""
%zeropage basicsafe
main {
    sub start() {
        sys.outp($1234, 99)
        @($c000) = sys.inp($fe)
    }
}"""
        fun llLines(profile: String) =
            compiledLlFile(compileText(LlvmTarget(2, LlvmTripleProfile.resolve(profile)), false, source,
                outputDir.resolve("llvm16-ports-$profile").createDirectories(), assemble = false)).readLines().map { it.trim() }
        val z80 = llLines("z80-test")
        z80.any { it.matches(Regex("""%\S+ = call i16 @inp\(i16 %\S+\)""")) } shouldBe true
        z80.any { it.matches(Regex("""call void @outp\(i16 %\S+, i16 %\S+\)""")) } shouldBe true
        val mos = llLines("mos-sim")
        mos.count { it.contains("@inp(") || it.contains("@outp(") } shouldBe 0
    }

    test("the trs80 module tells the TRS-80 model, DOS and lower case, sys.wait waits by the clock, and capitals shows capitals, in trs80gp")
        .config(enabledOrReasonIf = requiresTrs80gp) {
        val source = """
%import textio
%import trs80
%zeropage basicsafe
main {
    sub start() {
        ubyte model = trs80.model()
        ubyte dos = trs80.dos()
        bool lower = trs80.has_lowercase()
        uword t0 = sys.ticks()
        sys.wait(60)
        uword elapsed = sys.ticks() - t0
        txt.plot(0, 10)
        trs80.capitals(true)
        txt.print("ab")
        trs80.capitals(false)
        txt.plot(0, 11)
        txt.print("ab")
        txt.plot(0, 12)
        txt.print("model ")
        txt.print_ub(model)
        txt.print(" dos ")
        txt.print_ub(dos)
        txt.print(" lower ")
        txt.print_bool(lower)
        txt.print(" wait ")
        if elapsed == 0
            txt.print("none")
        else if elapsed >= 60 and elapsed <= 63
            txt.print("ok")
        else
            txt.print_uw(elapsed)
        txt.print(" screen ")
        txt.print_ub(txt.getchr(0, 10))
        txt.spc()
        txt.print_ub(txt.getchr(0, 11))
        txt.nl()
    }
}"""
        val expected = listOf(
            "trs80gp-m1" to "model 1 dos 1 lower true wait ok screen 65 97",
            "trs80gp-m1-ldos" to "model 1 dos 5 lower true wait ok screen 65 97",
            "trs80gp-m1-nlc" to "model 1 dos 5 lower false wait ok screen 65 33",
            "trs80gp-m3" to "model 3 dos 5 lower true wait ok screen 65 97",
            "trs80gp-m3-trsdos" to "model 3 dos 1 lower true wait none screen 65 97")
        for ((name, line) in expected) {
            withClue(name) {
                val runner = Llvm16ProgramRunner(testProfile(name), name, requiresTrs80gp, emptyMap(), pythonScript = true)
                val llFile = compiledLlFile(compileText(LlvmTarget(2, runner.profile), true, source, outputDir.resolve("trs80-module-$name").createDirectories()))
                val (exitCode, output) = runner.buildAndRun(llFile)
                withClue(output) { exitCode shouldBe 0 }
                output.lines().last { it.isNotEmpty() }.substringAfter("{22,44,32}") shouldBe line
            }
        }
    }

    test("sys.ticks calls the profile's ticks_symbol, timespec_get on llvm32 and llvm64, and is 0 without either") {
        val source = $$"""
%zeropage basicsafe
main {
    sub start() {
        pokew($c000, sys.ticks())
    }
}"""
        fun llLines(target: LlvmTarget, name: String) =
            compiledLlFile(compileText(target, false, source, outputDir.resolve("ticks-$name").createDirectories(), assemble = false)).readLines().map { it.trim() }
        llLines(LlvmTarget(2, LlvmTripleProfile.resolve("z80-trs80-m4")), "m4").any { it.matches(Regex("""%\S+ = call i16 @prog8_trs80_ticks\(\)""")) } shouldBe true
        llLines(LlvmTarget(2, LlvmTripleProfile.resolve("mc6809-coco")), "coco").any { it.matches(Regex("""%\S+ = call i16 @prog8_coco_ticks\(\)""")) } shouldBe true
        // the Windows (MSVC) profile, a Windows host's, calls the _timespec64_get behind its inline timespec_get
        llLines(LlvmTarget(8), "llvm64").any { it.matches(Regex("""%\S+ = call i32 @(_timespec64_get|timespec_get)\(ptr %time, i32 1\)""")) } shouldBe true
        val cpm = llLines(LlvmTarget(2, LlvmTripleProfile.resolve("z80-cpm")), "cpm")
        cpm.count { it.contains("_ticks(") || it.contains("@timespec_get(") } shouldBe 0
    }

    test("sys.wait and sys.waitvsync call the profile's wait_symbol, with the jiffies and with 1") {
        val source = $$"""
%zeropage basicsafe
main {
    sub start() {
        sys.wait(cx16.r0)
        sys.waitvsync()
    }
}"""
        val lines = compiledLlFile(compileText(LlvmTarget(2, LlvmTripleProfile.resolve("z80-trs80-cmd")), true, source,
            outputDir.resolve("wait-trs80").createDirectories(), assemble = false)).readLines().map { it.trim() }
        lines.any { it.matches(Regex("""call void @prog8_trs80_wait\(i16 %\S+\)""")) } shouldBe true
        lines.any { it == "call void @prog8_trs80_wait(i16 1)" } shouldBe true
        lines.count { it.contains("@usleep(") } shouldBe 0
    }

    test("diskio.last_drive calls the profile's last_drive_symbol, and is 255 without one") {
        val source = $$"""
%import diskio
%zeropage basicsafe
main {
    sub start() {
        @($c000) = diskio.last_drive()
    }
}"""
        fun llLines(profile: String) =
            compiledLlFile(compileText(LlvmTarget(2, LlvmTripleProfile.resolve(profile)), false, source,
                outputDir.resolve("llvm16-last-drive-$profile").createDirectories(), assemble = false)).readLines().map { it.trim() }
        llLines("z80-trs80-m4").any { it.matches(Regex("""%\S+ = call i16 @prog8_trs80_last_drive\(\)""")) } shouldBe true
        val cpm = llLines("z80-cpm")
        cpm.count { it.contains("@prog8_trs80_last_drive") } shouldBe 0
        cpm.any { it.matches(Regex("""store i8 -1, ptr %r\d+\.slot""")) } shouldBe true
    }

    test("llvm16 builds and runs a program in mos-sim").config(enabledOrReasonIf = requiresMosSim) {
        val source = """
%import textio
%zeropage basicsafe
main {
    sub start() {
        uword @shared n = 12345
        txt.print("hello ")
        txt.print_uw(n)
        txt.nl()
        sys.exit(3)
    }
}"""
        val target = LlvmTarget(2)
        val llFile = compiledLlFile(compileText(target, false, source, outputDir.resolve("mos-sim").createDirectories()))
        val executable = llFile.resolveSibling("hello16.sim")
        LlvmProgramRunner().build(llFile, executable, target.profile) shouldBe true
        val (exitCode, output) = execute(*LlvmTripleProfile.runCommandFor(target.profile.runCommand, executable.toString(), emptyList()).toTypedArray(), profile = target.profile)
        output shouldBe "hello 12345\n"
        exitCode shouldBe 3
    }

    test("llvm16 on mos-sim declares no C function that its C library lacks, has a 256-byte value stack and no curdir buffer; llvm32 keeps them") {
        val dir = outputDir.resolve("llvm16-lacks").createDirectories()
        val sim = compiledLlFile(compileText(LlvmTarget(2), false, lacksSource, dir, assemble = false)).readLines()
        for (name in LlvmTripleProfile.resolve("mos-sim").libcLacks)
            withClue(name) { sim.none { it.startsWith("declare ") && "@$name(" in it } shouldBe true }
        sim.any { it == "define i16 @main() #0 {" } shouldBe true
        sim.any { it == "@.stack.data = internal global [256 x i8] zeroinitializer" } shouldBe true
        sim.none { ".sys.curdir.buf" in it || "@.sys.argc" in it } shouldBe true
        sim.none { "@llvm.sqrt" in it || "fptosi" in it } shouldBe true
        sim.any { it.startsWith("define internal i16 @.math.isqrt.i16(") } shouldBe true

        val llvm32 = compiledLlFile(compileText(LlvmTarget(4), false, lacksSource, outputDir.resolve("llvm32-lacks").createDirectories(), assemble = false)).readLines()
        llvm32.any { it == "define i32 @__main_argc_argv(i32 %argc, ptr %argv) {" } shouldBe true
        llvm32.any { it == "@.stack.data = internal global [1024 x i8] zeroinitializer" } shouldBe true
        llvm32.any { it == "@.sys.curdir.buf = internal global [4096 x i8] zeroinitializer" } shouldBe true
        llvm32.any { it.startsWith("declare ") && "@fopen(" in it } shouldBe true
        llvm32.any { "@llvm.sqrt.f64" in it } shouldBe true
        llvm32.none { ".math.isqrt" in it } shouldBe true
    }

    test("on mos-sim, math.atan2 needs atan2f and floorf, which is an error only when the program can reach it") {
        val unused = "%import math\n%zeropage basicsafe\nmain {\n sub start() {\n  ubyte @shared b = 3\n  sys.exit(b)\n }\n}"
        compileText(LlvmTarget(2), false, unused, outputDir.resolve("llvm16-atan-unused").createDirectories(), assemble = false) shouldNotBe null
        val used = "%import math\n%zeropage basicsafe\nmain {\n sub start() {\n  ubyte @shared b = 3\n  sys.exit(math.atan2(0, 0, b, b))\n }\n}"
        val errors = ErrorReporterForTests()
        compileText(LlvmTarget(2), false, used, outputDir.resolve("llvm16-atan-used").createDirectories(), errors = errors, assemble = false) shouldBe null
        errors.errors.single() shouldContain "math.atan2 needs C functions atan2f and floorf, which the C library of llvm triple profile 'mos-sim' lacks"
    }

    test("llvm16 in mos-sim: integer square roots, no command line arguments, and the failure results of the syscalls whose C functions are lacking").config(enabledOrReasonIf = requiresMosSim) {
        val target = LlvmTarget(2)
        val llFile = compiledLlFile(compileText(target, false, lacksSource, outputDir.resolve("mos-sim-lacks").createDirectories()))
        val executable = llFile.resolveSibling("lacks16.sim")
        LlvmProgramRunner().build(llFile, executable, target.profile) shouldBe true
        val (exitCode, output) = execute(*LlvmTripleProfile.runCommandFor(target.profile.runCommand, executable.toString(), emptyList()).toTypedArray(), profile = target.profile)
        fun root(value: Long) = if (value < 0) 0L else kotlin.math.sqrt(value.toDouble()).toLong()
        val expected = buildString {
            append((0L..255L).joinToString(" ", postfix = "\n") { root(it).toString() })
            append(((0L..65535L step 257) + lacksWords).joinToString(" ", postfix = "\n") { root(it).toString() })
            append(lacksLongs.joinToString(" ", postfix = "\n") { root(it).toString() })
            append("0\n|\n|\nfalse true false false true false false\n7\n")
        }
        output shouldBe expected
        exitCode shouldBe 0
    }

    for (runner in llvm16ProgramRunners) {
        val target = LlvmTarget(2, runner.profile)
        val dirName = runner.directoryName
        if (programs.keys.any(runner::runs)) test("the llvm16 programs compute the right results in ${runner.displayName}").config(enabledOrReasonIf = runner.requires) {
            val dir = outputDir.resolve(dirName).createDirectories()
            for ((name, source) in programs.filterKeys(runner::runs)) {
                for (optimize in listOf(false, true)) {
                    val llFile = compiledLlFile(compileText(target, optimize, source, dir))
                    val (exitCode, output) = runner.buildAndRun(llFile)
                    withClue("$name optimize=$optimize: exit code = the number of the failed check; $output") { exitCode shouldBe 0 }
                }
            }
        }

        for ((name, program) in outputPrograms.filterKeys(runner::runs)) {
            test("$name: gives the expected exit code and console output as an llvm16 program in ${runner.displayName}, which leaves no files behind").config(enabledOrReasonIf = runner.requires) {
                for (optimize in listOf(false, true)) {
                    withClue("optimize=$optimize") {
                        val workingDirectory = outputDir.resolve("$dirName-run")
                        workingDirectory.toFile().deleteRecursively()
                        workingDirectory.createDirectories()
                        val llFile = compiledLlFile(compileText(target, optimize, program.source, outputDir.resolve(dirName).createDirectories()))
                        val (exitCode, output) = runner.buildAndRun(llFile, program.input, workingDirectory, program.args.takeIf { runner.profile.programArgs }.orEmpty())
                        withClue(output) { exitCode shouldBe program.exitCode }
                        output shouldBe (when (runner.profile.library) {
                            "z88dk", "trs80" -> program.z88dkConsoleOutput
                            "trs80m4" -> program.trs80m4ConsoleOutput
                            else -> null
                        } ?: program.llvm16Output ?: program.output)
                        withClue("the files left in the working directory") { workingDirectory.listDirectoryEntries() shouldBe emptyList() }
                    }
                }
            }
        }

        if (runner.profile.library == null || runner.profile.library == "cpm") for ((name, source) in keyboardPrograms.filterKeys(runner::runs)) {
            test("$name: reads the keys of stdin as an llvm16 program in ${runner.displayName}").config(enabledOrReasonIf = runner.requires) {
                for (optimize in listOf(false, true)) {
                    withClue("optimize=$optimize") {
                        val llFile = compiledLlFile(compileText(target, optimize, source, outputDir.resolve(dirName).createDirectories()))
                        val (exitCode, output) = runner.buildAndRun(llFile, keyboardInput)
                        withClue(output) { exitCode shouldBe 0 }
                        output shouldBe if (runner.profile.library == "cpm") cpmKeyboardOutput else keyboardOutput
                    }
                }
            }
        }

        if (runner.profile.floats) for ((name, program) in float32Programs.filterKeys(runner::runs)) {
            test("$name: gives the expected exit code and console output with 32-bit floats in ${runner.displayName}").config(enabledOrReasonIf = runner.requires) {
                for (optimize in listOf(false, true)) {
                    withClue("optimize=$optimize") {
                        val llFile = compiledLlFile(compileText(target, optimize, program.source, outputDir.resolve(dirName).createDirectories()))
                        val (exitCode, output) = runner.buildAndRun(llFile)
                        withClue(output) { exitCode shouldBe program.exitCode }
                        output shouldBe program.output
                    }
                }
            }
        }

        val textioPrograms = when (runner.profile.library) {
            "z88dk", "trs80" -> z88dkTextioPrograms
            "trs80m4" -> trs80m4TextioPrograms
            else -> emptyMap()
        }
        for ((name, program) in textioPrograms.filterKeys(runner::runs)) {
            test("$name: gives the expected exit code and console output with the ${runner.profile.library} textio in ${runner.displayName}").config(enabledOrReasonIf = runner.requires) {
                for (optimize in listOf(false, true)) {
                    withClue("optimize=$optimize") {
                        val llFile = compiledLlFile(compileText(target, optimize, program.source, outputDir.resolve(dirName).createDirectories()))
                        val (exitCode, output) = runner.buildAndRun(llFile)
                        withClue("$output: exit code = the number of the failed check") { exitCode shouldBe program.exitCode }
                        output shouldBe program.output
                    }
                }
            }
        }
    }

    test("the notRun maps and only sets of the llvm16 program runners only name existing programs") {
        for (runner in llvm16ProgramRunners) {
            withClue("the programs that the notRun map of ${runner.displayName} names") { runner.notRun.keys.filter { it !in programs && it !in outputPrograms && it !in z88dkTextioPrograms && it !in trs80m4TextioPrograms } shouldBe emptyList() }
            withClue("the programs that the only set of ${runner.displayName} names") {
                runner.only.orEmpty().filter { it !in programs && it !in outputPrograms && it !in z88dkTextioPrograms && it !in trs80m4TextioPrograms && it !in float32Programs } shouldBe emptyList()
            }
        }
    }

    for (linker in linkOnlyProfiles) {
        val profile = linker.profile
        val target = LlvmTarget(2, profile)
        test("the llvm16 programs build, optimized, into ${profile.outputExtension.ifEmpty { "extensionless" }} files with the ${profile.name} profile").config(enabledOrReasonIf = { enabledUnless(linker.toolsReason(profile)) }) {
            val dir = outputDir.resolve("${profile.name}-link").createDirectories()
            val sources = programs + outputPrograms.mapValues { it.value.source } +
                z88dkTextioPrograms.mapValues { it.value.source }.takeIf { profile.library in listOf("z88dk", "trs80", "z88dk-ansi") }.orEmpty() +
                cocoTextioPrograms.takeIf { profile.library == "coco" }.orEmpty() +
                c64TextioPrograms.takeIf { profile.library == "c64" }.orEmpty() +
                trs80m4TextioPrograms.mapValues { it.value.source }.takeIf { profile.library == "trs80m4" }.orEmpty() +
                float32Programs.mapValues { it.value.source }.takeIf { profile.floats }.orEmpty() + keyboardPrograms
            val failed = sources.filterKeys { it !in linker.notLinked && it !in programsWithArenaState }.filter { (_, source) ->
                val result = compileText(target, true, source, dir) ?: return@filter true
                val llFile = compiledLlFile(result)
                val executable = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + profile.outputExtension)
                Files.deleteIfExists(executable)
                !LlvmProgramRunner().build(llFile, executable, profile) || !executable.exists()
            }.keys
            withClue("the programs that didn't compile or build, see the messages on stdout and stderr") { failed shouldBe emptySet() }
        }
    }

    test("the notLinked maps of the link-only profiles only name existing programs") {
        for (linker in linkOnlyProfiles)
            withClue(linker.profile.name) { linker.notLinked.keys.filter { it !in programs && it !in outputPrograms } shouldBe emptyList() }
    }

    test($$"-o with the mos-c64 profile builds a C64 .prg file that loads at $0801 and starts with a BASIC SYS line").config(enabledOrReasonIf = requiresMosC64Clang) {
        val dir = outputDir.resolve("mos-c64").createDirectories()
        val target = LlvmTarget(2, LlvmTripleProfile.resolve("mos-c64"))
        compileText(target, false, nativeHello.source, dir, outputFile = dir.resolve("hello")).shouldNotBeNull()
        val prg = Files.readAllBytes(dir.resolve("hello.prg")).map { it.toInt() and 255 }
        withClue("the load address") { prg[0] + 256 * prg[1] shouldBe 0x0801 }
        withClue("the SYS token after the link and the line number") { prg[6] shouldBe 0x9e }
        val sysAddress = prg.drop(7).takeWhile { it != 0 }.map { it.toChar() }.joinToString("").trim().toInt()
        val end = 0x0801 + prg.size - 2
        withClue("the SYS address $sysAddress lies in the program") { (sysAddress in 0x0801 until end) shouldBe true }
    }

    test($$"-o with the mc6809-coco profile builds a DECB binary that LOADM puts at $3F00 and EXEC starts in the program").config(enabledOrReasonIf = requiresMc6809Clang) {
        val dir = outputDir.resolve("mc6809-coco").createDirectories()
        val target = LlvmTarget(2, LlvmTripleProfile.resolve("mc6809-coco"))
        compileText(target, false, nativeHello.source, dir, outputFile = dir.resolve("hello")).shouldNotBeNull()
        val bin = Files.readAllBytes(dir.resolve("hello.bin")).map { it.toInt() and 255 }
        val length = 256 * bin[1] + bin[2]
        withClue("the preamble") { listOf(bin[0], 256 * bin[3] + bin[4]) shouldBe listOf(0, 0x3f00) }
        withClue("one segment and then the postamble") { bin.size shouldBe 5 + length + 5 }
        val postamble = bin.takeLast(5)
        postamble.take(3) shouldBe listOf(0xff, 0, 0)
        val exec = 256 * postamble[3] + postamble[4]
        withClue("the exec address $exec lies in the program") { (exec in 0x3f00 until 0x3f00 + length) shouldBe true }
    }

    test($$"%address and -address load an mc6809-coco program at another page, -address in place of %address").config(enabledOrReasonIf = requiresMc6809Clang) {
        val dir = outputDir.resolve("mc6809-coco-address").createDirectories()
        val target = LlvmTarget(2, LlvmTripleProfile.resolve("mc6809-coco"))
        fun loadAndExec(name: String): Pair<Int, Int> {
            val bin = Files.readAllBytes(dir.resolve("$name.bin")).map { it.toInt() and 255 }
            return (256 * bin[3] + bin[4]) to (256 * bin[bin.size - 2] + bin.last())
        }
        val withDirective = "%address $2500\n" + nativeHello.source
        compileText(target, false, withDirective, dir, outputFile = dir.resolve("directive")).shouldNotBeNull()
        loadAndExec("directive").first shouldBe 0x2500
        compileText(target, false, withDirective, dir, outputFile = dir.resolve("option"), loadAddress = 0x1800u).shouldNotBeNull()
        val (load, exec) = loadAndExec("option")
        load shouldBe 0x1800
        withClue("the program starts after its direct page") { exec shouldBe 0x1900 }
        withClue("the link script is removed after the link") { Files.list(dir).use { files -> files.noneMatch { it.toString().endsWith(".lds") } } shouldBe true }
    }

    test("the load address of an llvm program can only be set on a profile with a load_address, and must be aligned") {
        val dir = outputDir.resolve("load-address").createDirectories()
        val coco = LlvmTarget(2, LlvmTripleProfile.resolve("mc6809-coco"))
        compileText(coco, false, "main { sub start() { } }", dir, writeAssembly = false)!!.compilationOptions.loadAddress shouldBe 0x3f00u
        compileText(coco, false, "%address $2500\nmain { sub start() { } }", dir, writeAssembly = false)!!.compilationOptions.loadAddress shouldBe 0x2500u
        compileText(coco, false, "%address $2500\nmain { sub start() { } }", dir, writeAssembly = false, loadAddress = 0x1000u)!!
            .compilationOptions.loadAddress shouldBe 0x1000u
        fun rejected(target: LlvmTarget, source: String, loadAddress: UInt? = null): List<String> {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, source, dir, errors = errors, writeAssembly = false, loadAddress = loadAddress) shouldBe null
            return errors.errors.map { it.substringAfter(": ") }
        }
        rejected(coco, "main { sub start() { } }", 0x2510u) shouldBe listOf("the load address $2510 must be a multiple of 256 on llvm triple profile 'mc6809-coco'")
        rejected(coco, "main { sub start() { } }", 0x12000u) shouldBe listOf("the load address $012000 is beyond the 16-bit address space")
        rejected(LlvmTarget(2, mc6809SimProfile), "main { sub start() { } }", 0x2000u) shouldBe
            listOf("the llvm triple profile 'mc6809-sim' has no load_address, so the program's load address can't be set")
        rejected(LlvmTarget(), "%address $2500\nmain { sub start() { } }") shouldBe listOf("the %address directive is not available on the hosted llvm64 target")
    }

    test("-o without .ll builds a native executable with the LLVM IR next to it").config(enabledOrReasonIf = requiresNativeLlvm) {
        val dir = outputDir.resolve("named").createDirectories()
        val executable = hostExecutable(dir.resolve("hello-native"))
        compileText(hostLlvmTarget, false, nativeHello.source, dir, outputFile = dir.resolve("hello-native")).shouldNotBeNull()
        withClue("the LLVM IR next to the executable") { dir.resolve("hello-native.ll").exists() shouldBe true }
        withClue("$executable should be executable") { Files.isExecutable(executable) shouldBe true }
        execute(executable.toString()) shouldBe (nativeHello.exitCode to nativeHello.output)

        val irFile = dir.resolve("hello-ir.ll")
        compileText(hostLlvmTarget, false, nativeHello.source, dir, outputFile = irFile).shouldNotBeNull()
        irFile.exists() shouldBe true
        withClue("an -o name ending in .ll only gets the LLVM IR") { dir.resolve("hello-ir").exists() shouldBe false }

        val built = Files.getLastModifiedTime(executable)
        printedOnStdout { hostLlvmTarget.launchEmulator(1, executable, quiet = false) } shouldContain "Program exited with status 42"
        withClue("an existing -o executable runs as it is") { Files.getLastModifiedTime(executable) shouldBe built }
        withClue("prog8c -emu exits with the status that launchEmulator returns") { hostLlvmTarget.launchEmulator(1, executable, quiet = true, emptyList()) shouldBe 42 }
    }

    test("subroutine locals that only their own subroutine uses live in stack slots, the others stay static") {
        val src = """
%zeropage basicsafe
main {
    sub start() {
        void work(3)
        outer()
    }

    sub work(ubyte n) -> uword {
        uword total = 0
        ubyte @dirty kept
        ubyte[4] table
        ubyte taken
        ^^ubyte ptr = &taken
        table[n] = n
        kept += n
        repeat n
            total += table[n] + kept + @(ptr)
        return total
    }

    sub outer() {
        ubyte seen = 1
        inner()
        cx16.r0L = seen

        sub inner() {
            seen++
        }
    }
}"""
        val lines = compiledLlFile(compileText(LlvmTarget(), false, src, outputDir)).readLines()
        for (local in listOf("n", "total", "ptr"))
            withClue(local) {
                lines.any { it.trim().startsWith("%local.$local = alloca") } shouldBe true
                lines.none { it.startsWith("@main.work.$local ") } shouldBe true
            }
        for (static in listOf("main.work.kept", "main.work.table", "main.work.taken", "main.outer.seen"))
            withClue(static) { lines.any { it.startsWith("@$static = internal global") } shouldBe true }
    }

    test("a recursive subroutine gets a warning on llvm only for the static storage its recursive calls share") {
        val src = """
%zeropage basicsafe
main {
    sub start() {
        void fib(10)
        void walk(3)
    }

    sub fib(ubyte n) -> uword {
        if n < 2
            return n
        uword a = fib(n - 1)
        return a + fib(n - 2)
    }

    struct Point { ubyte x  ubyte y }

    sub walk(ubyte depth) -> uword {
        ubyte[4] scratch
        uword @dirty calls
        Point here
        calls++
        scratch[0] = depth
        here.x = depth
        if depth == 0
            return 1
        uword wide = depth
        if wide == 1 or wide == 2 or wide == 3 or wide == 5 or wide == 9
            calls--
        return walk(depth - 1) + scratch[0] + here.x
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, src, outputDir, errors = errors).shouldNotBeNull()
        errors.warnings.filter { "recursive" in it }.map { it.substringAfter(": ") } shouldBe
            listOf("recursive subroutine 'walk' keeps 'scratch', 'calls', 'here' in static storage, which its recursive calls share")
    }

    test("a long loop counter gives the warning that it could be slow on llvm16 only") {
        val src = """
%zeropage basicsafe
main {
    sub start() {
        long @shared total
        long @shared n = 100000
        long i
        for i in 0 to n
            total++
        repeat n
            total++
        repeat 70000
            total++
    }
}"""
        for ((target, warnings) in listOf(LlvmTarget() to 0, LlvmTarget(4) to 0, LlvmTarget(2, LlvmTripleProfile.resolve("mos-sim")) to 3)) {
            withClue(target.cpu) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src, outputDir, errors = errors, writeAssembly = false).shouldNotBeNull()
                errors.warnings.count { "long counter could be very slow" in it } shouldBe warnings
            }
        }
    }

    test("native inline assembly, also as the body of an asmsub, is a compilation error") {
        val src = """
main {
    sub start() {
        %asm {{
            nop
        }}
        foo()
    }

    asmsub foo() {
        %asm {{
            rts
        }}
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, src, outputDir, errors = errors) shouldBe null
        errors.errors.size shouldBe 2
        errors.errors.forEach { it shouldContain "%asm with native assembly code can't be used on the llvm targets, use %ir instead" }
    }

    test("%asmbinary and %asminclude in an asmsub body are a compilation error") {
        val binary = outputDir.resolve("native-blob.bin").also { it.writeBytes(byteArrayOf(0x60)) }
        val include = outputDir.resolve("native-include.asm").also { it.writeText("    rts\n") }
        val src = """
main {
    sub start() {
        foo()
        bar()
    }

    asmsub foo() {
        %asmbinary "$binary"
    }

    asmsub bar() {
        %asminclude "$include"
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, src, outputDir, errors = errors) shouldBe null
        errors.errors.count { "%asmbinary with native code can't be used on the llvm targets" in it } shouldBe 1
        errors.errors.count { "%asminclude with native code can't be used on the llvm targets" in it } shouldBe 1
    }

    test("quad and uquad are rejected on every retro target, and go through code generation on llvm64 and virtual") {
        val src = $$"""
main {
    quad @shared big = 5000000000
    uquad[2] @shared masks = [$ffff_ffff_0000_0000, 1]

    struct Stamp {
        uquad seconds
    }

    sub start() {
        ^^Stamp @shared stamp = ^^Stamp : [$1_0000_0000]
        big = scaled(big, masks[0]) + (stamp.seconds as quad)
    }

    sub scaled(quad value, uquad mask) -> quad {
        return value * 3 + (mask as quad)
    }
}"""
        for (target in listOf(C64Target(), C128Target(), Cx16Target(), PETTarget(), Qemu68kTarget(), Amiga500Target(), Amiga1200Target())) {
            withClue(target.name) {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(target, false, src, outputDir, errors = errors, writeAssembly = false) shouldBe null
                errors.errors.shouldNotBeEmpty()
                errors.errors.forEach { it shouldContain "64-bit integer types (quad/uquad) are not supported on target ${target.name}" }
            }
        }
        for (target in listOf(LlvmTarget(), VMTarget())) {
            for (optimize in listOf(false, true)) {
                withClue("${target.name} optimize=$optimize") {
                    compileText(target, optimize, src, outputDir).shouldNotBeNull()
                }
            }
        }
    }

    test("the quad programs give the same results on the virtual machine") {
        // the llvm tests compile the same sources, to a file of the same name, which also writes a .p8ir
        val vmDir = outputDir.resolve("vm-quad").createDirectories()
        for (name in quadProgramsForTheVm) {
            for (optimize in listOf(false, true)) {
                val result = compileText(VMTarget(), optimize, programs.getValue(name), vmDir).shouldNotBeNull()
                val irFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
                withClue("$name optimize=$optimize: exit status = the number of the failed check") { exitStatusOnVirtualMachine(irFile) shouldBe 0 }
            }
        }
    }

    test("the multi-value return, repeat, struct field index and field address programs also pass on the virtual machine") {
        val vmDir = outputDir.resolve("vm-ircodegen").createDirectories()
        for (name in listOf("multi-value returns with a call in the first value or a float value, and repeat counts above 65536", "struct pointer field indexes beyond 64 KiB and negative ones",
                "the address of an indexed pointer field, with a variable, constant, long and negative index")) {
            for (optimize in listOf(false, true)) {
                val result = compileText(VMTarget(), optimize, programs.getValue(name), vmDir).shouldNotBeNull()
                val irFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
                withClue("$name optimize=$optimize: exit status = the number of the failed check") { exitStatusOnVirtualMachine(irFile) shouldBe 0 }
            }
        }
    }

    test("the float printing and the math, sorting and lineclip programs print the same on the virtual machine as on the llvm targets") {
        for (name in listOf("floats printing, conversion to and from strings, and random numbers", "math atan2, direction, mul16_last_upper, sorting and lineclip")) {
            val program = outputPrograms.getValue(name)
            // the VM prints with Double.toString, which only gives the shortest digits from JDK 19 on (JDK-4511638)
            val expected = if (Runtime.version().feature() < 19) program.output.replace("\n1.0E23 true\n", "\n9.999999999999999E22 true\n") else program.output
            for (optimize in listOf(false, true)) {
                val result = compileText(VMTarget(), optimize, program.source, outputDir.resolve("vm-output").createDirectories()).shouldNotBeNull()
                val irFile = result.compilationOptions.outputDir.resolve(result.compilerAst.name + ".p8ir")
                // after the line in which the IR file reader names the file
                withClue("$name optimize=$optimize") { printedOnStdout { exitStatusOnVirtualMachine(irFile) } shouldEndWith "\n" + expected }
            }
        }
    }

    test("sys.ticks counts 60ths of a second in a native executable for the host and under wasmtime").config(enabledOrReasonIf = requiresNativeLlvm) {
        val source = """
%import textio
%zeropage basicsafe
main {
    sub start() {
        uword t0 = sys.ticks()
        sys.wait(30)
        uword elapsed = sys.ticks() - t0
        if elapsed >= 28 and elapsed <= 90
            txt.print("ok")
        else
            txt.print_uw(elapsed)
        txt.nl()
    }
}"""
        buildAndRun(compiledLlFile(compileText(hostLlvmTarget, true, source, outputDir.resolve("ticks-native").createDirectories()))) shouldBe (0 to "ok\n")
        if (requiresWasm(testCase).isEnabled) {
            val llFile = compiledLlFile(compileText(LlvmTarget(4), true, source, outputDir.resolve("ticks-wasm").createDirectories()))
            buildAndRunWasm(llFile, "", emptyList(), outputDir.resolve("ticks-wasm")) shouldBe (0 to "ok\n")
        }
    }

    test("sys.wait sleeps for the jiffies, and sys.waitvsync for one, in a native executable for the host").config(enabledOrReasonIf = requiresNativeLlvm) {
        fun runTime(body: String): Long {
            val program = """
                %zeropage basicsafe
                main {
                    sub start() {
                        uword @shared jiffies = 30
                        $body
                    }
                }"""
            val llFile = compiledLlFile(compileText(hostLlvmTarget, true, program, outputDir))
            buildAndRun(llFile).first shouldBe 0
            val started = System.nanoTime()
            execute(hostExecutable(llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll"))).toString()).first shouldBe 0
            return (System.nanoTime() - started) / 1_000_000
        }
        withClue("milliseconds of sys.wait(30)") { (runTime("sys.wait(jiffies)") in 490L..5000L) shouldBe true }
        withClue("milliseconds of 30 sys.waitvsync()") { (runTime("repeat jiffies sys.waitvsync()") in 490L..5000L) shouldBe true }
    }

    test("word multiplications keep their upper 16 bits only in programs that call math.mul16_last_upper") {
        fun references(callsIt: Boolean): Int {
            val program = """
                %import math
                %zeropage basicsafe
                main {
                    sub start() {
                        uword @shared a = 50000
                        uword @shared b = 3000
                        a *= b
                        ${if (callsIt) "a = math.mul16_last_upper()" else ""}
                    }
                }"""
            return compiledLlFile(compileText(LlvmTarget(), true, program, outputDir)).readLines().count { "@.math.mul16_upper" in it }
        }
        references(callsIt = false) shouldBe 0
        (references(callsIt = true) > 0) shouldBe true
    }

    test("an unknown target name is rejected") {
        shouldThrow<IllegalArgumentException> { getCompilationTargetByName("llvm8") }
    }

    test("a byte pointer or str parameter needs a cast to become another typed pointer, and call() an untyped address, on llvm64 as on the virtual machine") {
        val src = """
main {
    struct Node {
        ubyte kind
    }
    ubyte[4] @shared buffer
    ^^Node @shared node

    sub start() {
        ^^ubyte @shared bytes = &buffer
        ^^Node @shared other = bytes
        node = bytes
        bytes = node
        setkind(bytes)
        fromtext("abc")
        uword @shared result = call(node)
    }

    sub setkind(^^Node n) {
        n.kind = 1
    }

    sub fromtext(str s) {
        node = s
    }
}"""
        fun errorsOn(target: ICompilationTarget): List<String> {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(target, false, src, outputDir, errors = errors, writeAssembly = false) shouldBe null
            return errors.errors.map { it.substringAfter(".p8:") }
        }
        val llvmErrors = errorsOn(LlvmTarget())
        llvmErrors shouldBe listOf(
            "11:32: cannot assign different pointer type, expected ^^main.Node or uword but got ^^ubyte",
            "12:16: cannot assign different pointer type, expected ^^main.Node or uword but got ^^ubyte",
            "13:17: cannot assign different pointer type, expected ^^ubyte or uword but got ^^main.Node",
            "14:17: argument 1 type mismatch, was: ^^ubyte expected: ^^main.Node",
            "16:37: argument 1 type mismatch, was: ^^main.Node expected: POINTER",
            "24:16: cannot assign different pointer type, expected ^^main.Node or uword but got ^^ubyte")
        errorsOn(VMTarget()) shouldBe llvmErrors

        val casted = """
main {
    struct Node {
        ubyte kind
    }
    ubyte[4] @shared buffer
    ^^Node @shared node

    sub start() {
        ^^ubyte @shared bytes = &buffer
        ^^Node @shared other = bytes as ^^Node
        node = bytes as ^^Node
        bytes = node as ^^ubyte
        setkind(bytes as ^^Node)
        fromtext("abc")
        uword @shared result = call(node as pointer)
    }

    sub setkind(^^Node n) {
        n.kind = 1
    }

    sub fromtext(str s) {
        node = s as ^^Node
    }
}"""
        for (target in listOf(LlvmTarget(), VMTarget()))
            withClue(target.name) { compileText(target, false, casted, outputDir, writeAssembly = false).shouldNotBeNull() }
    }

    test("the untyped pointer type is the address integer type on every target, uquad on llvm64, and has the size of a pointer") {
        val src = """
main {
    pointer @shared global
    pointer[3] @shared table = [&global, 0, 0]
    ubyte @shared size = sizeof(pointer)

    struct Node {
        pointer data
    }

    sub start() {
        pointer @shared local = &global
        local = identity(local as pointer)
    }

    sub identity(pointer address) -> pointer {
        return address
    }
}"""
        fun types(result: CompilationResult?): List<DataType> {
            val main = result.shouldNotBeNull().compilerAst.allBlocks.first { it.name == "main" }
            val variables = main.statements.filterIsInstance<VarDecl>().associate { it.name to it.datatype }
            val identity = main.statements.filterIsInstance<Subroutine>().first { it.name == "identity" }
            val local = result.compilerAst.entrypoint.statements.filterIsInstance<VarDecl>().first { it.name == "local" }
            val field = main.statements.filterIsInstance<StructDecl>().single().fields.single()
            return listOf(variables.getValue("global"), local.datatype, identity.parameters.single().type, identity.returntypes.single(),
                field.type, variables.getValue("table"))
        }
        fun size(result: CompilationResult?): Double {
            val main = result.shouldNotBeNull().compilerAst.allBlocks.first { it.name == "main" }
            return (main.statements.filterIsInstance<Assignment>().single { it.target.identifier?.nameInSource == listOf("size") }.value as NumericLiteral).number
        }
        for (target in listOf(LlvmTarget(), VMTarget(), Qemu68kTarget(), Cx16Target())) {
            withClue(target.name) {
                val result = compileText(target, false, src, outputDir, writeAssembly = false)
                val table = if (target.POINTER_MEM_SIZE == 2u) DataType.splitWordArrayFor(BaseDataType.UWORD) else DataType.arrayFor(target.pointerBaseType, target)
                types(result) shouldBe List(5) { target.pointerType } + table
                size(result) shouldBe target.POINTER_MEM_SIZE.toDouble()
            }
        }
        LlvmTarget().pointerType shouldBe DataType.UQUAD
    }

    test("the untyped pointer converts implicitly to and from typed pointers on every target, as the address integer type that it is") {
        val src = """
main {
    struct Node {
        ubyte kind
        pointer data
    }
    ^^Node node
    pointer[2] @shared table = [0, 0]

    sub start() {
        node = ^^Node: [1, 0]
        pointer anything = node
        ^^Node back = anything
        anything = back
        node = anything
        node.data = node
        back = node.data
        table[1] = node
        back = table[1]
        back = kindless(node)
        ubyte @shared kind = kindof(anything)
        pointer routine = &answer
        uword @shared result = call(routine)
    }

    sub kindof(^^Node n) -> ubyte {
        return n.kind
    }

    sub kindless(pointer p) -> pointer {
        return p
    }

    sub answer() -> uword {
        return 42
    }
}"""
        for (target in listOf(LlvmTarget(), VMTarget(), Cx16Target()))
            withClue(target.name) { compileText(target, false, src, outputDir, writeAssembly = false).shouldNotBeNull() }
    }

    test("on llvm64 two different typed pointers still need an explicit cast") {
        val src = """
main {
    sub start() {
        ^^uword @shared words = 0
        ^^word @shared signedwords = words
    }
}"""
        val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
        compileText(LlvmTarget(), false, src, outputDir, errors = errors, writeAssembly = false) shouldBe null
        errors.errors.single() shouldContain "cannot assign different pointer type, expected ^^word or uword but got ^^uword"
    }

    for ((name, program) in externalPrograms) {
        test("$name: extsubs are declared and called by their bare C name, with the Prog8 widths and no extension attributes, with and without optimization") {
            for (optimize in listOf(false, true)) {
                withClue("optimize=$optimize") {
                    val lines = compiledLlFile(compileText(LlvmTarget(), optimize, program.source, outputDir)).readLines()
                    lines.filter { it.startsWith("declare") && "putchar" in it } shouldBe listOf("declare i8 @putchar(i8)")
                    lines.none { ("declare" in it || "call" in it) && ("@main." in it && ("putchar" in it || "puts" in it || "getchar" in it)) } shouldBe true
                    lines.none { it.startsWith("declare") && ("zeroext" in it || "signext" in it) } shouldBe true
                    lines.any { it.trim().startsWith("call i8 @putchar(i8 ") || it.trim().contains("= call i8 @putchar(i8 ") } shouldBe true
                }
            }
        }

        test("$name: gives the expected exit code and output as a native executable for the host").config(enabledOrReasonIf = requiresNativeLlvm) {
            for (optimize in listOf(false, true)) {
                withClue("optimize=$optimize") {
                    val llFile = compiledLlFile(compileText(hostLlvmTarget, optimize, program.source, outputDir))
                    val (exitCode, output) = buildAndRun(llFile, program.input)
                    withClue(output) { exitCode shouldBe program.exitCode }
                    output shouldBe program.output
                }
            }
        }
    }

    test("the declarations and calls of extsubs for putchar, puts and getchar, with their Prog8 types") {
        val src = """
%zeropage basicsafe
%option no_sysinit

main {
    extsub putchar(ubyte char) -> ubyte
    extsub puts(str msg) -> uword
    extsub getchar() -> ubyte

    sub start() {
        putchar('A')
        void puts("Hello world\n")
        ubyte @shared x = getchar() + 1
        void putchar(x)
    }
}"""
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val lines = compiledLlFile(compileText(LlvmTarget(), optimize, src, outputDir)).readLines().map { it.trim() }
                lines shouldContain "declare i8 @putchar(i8)"
                lines shouldContain "declare i16 @puts(ptr)"
                lines shouldContain "declare i8 @getchar()"
                lines.count { it.startsWith("call i8 @putchar(i8 ") } shouldBe 2
                lines.count { it.startsWith("call i16 @puts(ptr ") } shouldBe 1
                lines.count { it.contains("= call i8 @getchar()") } shouldBe 1
            }
        }
    }

    test("extsub parameter and return types keep their exact LLVM widths") {
        val src = """
%zeropage basicsafe
%option no_sysinit
%option enable_floats

main {
    struct Point { ubyte x, y }
    extsub all(bool a, byte b, ubyte c, word d, uword e, long f, quad g, uquad h, float i, ^^Point j, ^^ubyte k, str l) -> float
    extsub nothing(long value)
    extsub flag() -> bool
    extsub quads() -> uquad
    extsub node() -> ^^Point

    sub start() {
        ^^Point @shared p = 0
        ubyte @shared bytes = 5
        float @shared r = all(true, -1, 2, -3, 4, 5, 6, 7, 8.5, p, &bytes, "text")
        nothing(9)
        bool @shared flagged = flag()
        uquad @shared big = quads()
        p = node()
    }
}"""
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val lines = compiledLlFile(compileText(LlvmTarget(), optimize, src, outputDir)).readLines().map { it.trim() }
                lines shouldContain "declare double @all(i8, i8, i8, i16, i16, i32, i64, i64, double, ptr, ptr, ptr)"
                lines shouldContain "declare void @nothing(i32)"
                lines shouldContain "declare i8 @flag()"
                lines shouldContain "declare i64 @quads()"
                lines shouldContain "declare ptr @node()"
                lines.any { it.startsWith("call void @nothing(i32 ") } shouldBe true
                lines.any { it.contains("= call double @all(i8 ") } shouldBe true
            }
        }
    }

    test("the .p8ir file has the external routines with their flag, and reading it back keeps them") {
        val src = """
%zeropage basicsafe
%option no_sysinit

main {
    extsub putchar(ubyte char) -> ubyte
    extsub puts(str msg) -> uword

    sub start() {
        void putchar('A')
        void puts("Hello")
    }
}"""
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val result = compileText(LlvmTarget(), optimize, src, outputDir).shouldNotBeNull()
                val irFile = compiledLlFile(result).resolveSibling("${result.compilerAst.name}.p8ir")
                val lines = irFile.readLines()
                lines.count { it.startsWith("<ASMSUB NAME=\"main.putchar\"") && it.endsWith("EXTERNAL=\"true\">") } shouldBe 1
                lines.count { it.startsWith("<ASMSUB NAME=\"main.puts\"") && it.endsWith("EXTERNAL=\"true\">") } shouldBe 1
                lines.any { it.trim().startsWith("call main.putchar(char=") } shouldBe true
                val subs = IRFileReader().read(irFile).allAsmSubs().filter { it.isExternal }.associateBy { it.label }
                subs.keys shouldBe setOf("main.putchar", "main.puts")
                subs.getValue("main.putchar").returns.single().dt shouldBe DataType.UBYTE
                subs.getValue("main.puts").parameters.single().dt.base shouldBe BaseDataType.POINTER
            }
        }
    }

    test("an extsub that nothing calls is dropped by the optimizer, and declared without it") {
        val src = """
%zeropage basicsafe
%option no_sysinit

main {
    extsub getchar() -> ubyte
    sub start() {
        cx16.r0L = 1
    }
}"""
        compiledLlFile(compileText(LlvmTarget(), false, src, outputDir)).readLines() shouldContain "declare i8 @getchar()"
        compiledLlFile(compileText(LlvmTarget(), true, src, outputDir)).readLines().none { "@getchar" in it } shouldBe true
    }

    test("extsubs whose C function the llvm64 runtime declares differently are a compilation error that names the extsub") {
        fun errorsOf(src: String, optimize: Boolean): List<String> {
            val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
            compileText(LlvmTarget(), optimize, src, outputDir, errors = errors) shouldBe null
            return errors.errors
        }
        val textio = """
%import textio
%zeropage basicsafe

main {
    extsub putchar(ubyte char) -> ubyte
    sub start() {
        txt.print("hi")
        void putchar('A')
    }
}"""
        val getchar = """
%import textio
%zeropage basicsafe

main {
    extsub getchar() -> ubyte
    sub start() {
        void txt.chrin()
        void getchar()
    }
}"""
        val die = """
%zeropage basicsafe
%option no_sysinit

main {
    extsub putchar(ubyte char) -> ubyte
    sub start() {
        void putchar('A')
        sys.die(1, "x")
    }
}"""
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                errorsOf(textio, optimize).single() shouldContain "extsub main.putchar declares C function 'putchar' as i8 (i8), which conflicts with the llvm64 runtime that declares it as i32 (i32)"
                errorsOf(getchar, optimize).single() shouldContain "extsub main.getchar declares C function 'getchar' as i8 (), which conflicts with the llvm64 runtime that declares it as i32 ()"
                errorsOf(die, optimize).single() shouldContain "extsub main.putchar declares C function 'putchar' as i8 (i8), which conflicts with the llvm64 runtime"
            }
        }
    }

    test("two extsubs that declare a C function with different types are a compilation error that names both, with the same types it is fine") {
        fun src(otherType: String) = """
%zeropage basicsafe
%option no_sysinit

main {
    extsub putchar(ubyte char) -> ubyte
    sub start() {
        void putchar('A')
        other.hello()
    }
}

other {
    extsub putchar($otherType
    sub hello() {
        void putchar('B')
    }
}"""
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val errors = ErrorReporterForTests(keepMessagesAfterReporting = true)
                compileText(LlvmTarget(), optimize, src("long char) -> long"), outputDir, errors = errors) shouldBe null
                val message = errors.errors.single()
                message shouldContain "extsub other.putchar declares C function 'putchar' as i32 (i32), which conflicts with extsub main.putchar (at "
                message shouldContain ") that declares it as i8 (i8)"
                compiledLlFile(compileText(LlvmTarget(), optimize, src("ubyte c) -> ubyte"), outputDir)).readLines().count { it == "declare i8 @putchar(i8)" } shouldBe 1
            }
        }
    }

    test("c-header-to-prog8.py bindings of stdio.h work natively for the host, and FILE has the size of the C struct").config(enabledOrReasonIf = requiresNativeLlvmAndPython) {
        val dir = outputDir.resolve("bindings-stdio").createDirectories()
        val lines = generateBindings(dir, "stdio.p8", checkNotNull(hostLlvmProfile).triple, "stdio.h").readLines().map { it.trim() }
        lines.any { Regex("""extsub fopen\(str \w+, str \w+\) -> \^\^FILE""").matches(it) } shouldBe true
        lines.any { Regex("""extsub fread\(pointer \w+, uquad \w+, uquad \w+, \^\^FILE \w+\) -> uquad""").matches(it) } shouldBe true
        lines shouldContain "const byte EOF = -1"
        lines.any { it.startsWith("; skipped, variadic:") } shouldBe true
        // variadic, and in the Microsoft C library also inline
        lines.none { it.startsWith("extsub printf(") || it.startsWith("extsub fprintf(") } shouldBe true
        val sizeofFile = dir.resolve("sizeof_file.c").also {
            it.writeText("#include <stdio.h>\nint main(void) { printf(\"%zu\\n\", sizeof(FILE)); return 0; }\n")
        }
        val profile = checkNotNull(hostLlvmProfile)
        val cProgram = hostExecutable(dir.resolve("sizeof_file"))
        execute(clangOf(profile), *profile.clangArgs.toTypedArray(), sizeofFile.toString(), "-o", cProgram.toString(), profile = profile).first shouldBe 0
        // this C program writes its stdout in text mode, which ends a line with \r\n on Windows
        val cSize = execute(cProgram.toString()).second.replace("\r\n", "\n")
        val program = stdioBindingsProgram("^^c_stdio.FILE", "txt.print_uw(sizeof(c_stdio.FILE))\ntxt.nl()")
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val llFile = compiledLlFile(compileText(hostLlvmTarget, optimize, program, dir))
                val (exitCode, output) = buildAndRun(llFile, directory = dir)
                withClue(output) { exitCode shouldBe 0 }
                output shouldBe "written by fputs\n33\n-1\n-1\n$cSize"
                dir.resolve("bindings.tmp").exists() shouldBe false
            }
        }
    }

    test("c-header-to-prog8.py bindings of math.h work natively for the host, with the double functions and M_PI, and leave out the sqrt builtin")
        .config(enabledOrReasonIf = requiresNativeLlvmAndPython) {
        val dir = outputDir.resolve("bindings-libm").createDirectories()
        // the Microsoft C library only defines M_PI and the other constants with _USE_MATH_DEFINES
        val triple = checkNotNull(hostLlvmProfile).triple
        val defines = if (triple.endsWith("-windows-msvc")) arrayOf("-D", "_USE_MATH_DEFINES") else emptyArray()
        val lines = generateBindings(dir, "libm.p8", triple, "math.h", "--block", "libm", *defines).readLines().map { it.trim() }
        lines shouldContain "libm {"
        lines.any { Regex("""extsub pow\(float \w+, float \w+\) -> float""").matches(it) } shouldBe true
        lines shouldContain "const float M_PI = 3.141592653589793"
        lines.any { it.startsWith("; skipped, name is a Prog8 keyword or builtin function:") && "sqrt" in it } shouldBe true
        lines.any { it.startsWith("; skipped, parameter type float:") } shouldBe true
        lines.none { it.startsWith("extsub sinf(") } shouldBe true
        val program = """
            %import textio
            %import floats
            %import libm
            %zeropage basicsafe
            main {
                sub start() {
                    float @shared x = 2.0
                    show(sqrt(x))
                    show(libm.pow(x, 10.0))
                    show(libm.sin(libm.M_PI / 2))
                    show(libm.cbrt(27.0))
                    show(libm.fabs(-3.5))
                    show(libm.round(2.5))
                    txt.print_l(libm.ilogb(1024.0))
                    txt.nl()
                }
                sub show(float f) {
                    txt.print_l((f * 1000.0) as long)
                    txt.spc()
                }
            }"""
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val (exitCode, output) = buildAndRun(compiledLlFile(compileText(hostLlvmTarget, optimize, program, dir)))
                withClue(output) { exitCode shouldBe 0 }
                output shouldBe "1414 1024000 1000 3000 3500 3000 10\n"
            }
        }
    }

    test("c-header-to-prog8.py bindings of stdio.h for wasm32-wasip1 have 32-bit size_t and an opaque FILE, and pass the signature checks under wasmtime")
        .config(enabledOrReasonIf = requiresWasmAndPython) {
        val dir = outputDir.resolve("bindings-wasm-stdio").createDirectories()
        val lines = generateBindings(dir, "stdio.p8", "wasm32-wasip1", "stdio.h").readLines().map { it.trim() }
        lines.any { Regex("""extsub fread\(pointer \w+, long \w+, long \w+, pointer \w+\) -> long""").matches(it) } shouldBe true
        lines.none { it.startsWith("struct FILE") } shouldBe true
        val program = stdioBindingsProgram("pointer", "")
        for (optimize in listOf(false, true)) {
            withClue("optimize=$optimize") {
                val (exitCode, output) = buildAndRunWasm(compiledLlFile(compileText(LlvmTarget(4), optimize, program, dir)), directory = dir)
                withClue(output) { exitCode shouldBe 0 }
                output shouldBe "written by fputs\n33\n-1\n-1\n"
                dir.resolve("bindings.tmp").exists() shouldBe false
            }
        }
    }
})


/** Runs scripts/c-header-to-prog8.py for the [triple] profile, with the clang of the tests, writing the module [fileName] in [dir]. */
private val lacksWords = listOf(0L, 1L, 255L, 256L, 65024L, 65025L, 65534L, 65535L)
private val lacksLongs = listOf(0L, 1L, 2L, 3L, 4L, 999999L, 1000000L, 65536L, 2147395599L, 2147395600L, 2147483647L, -1L, -2147483648L)

/** Integer square roots, the command line arguments, the file and directory syscalls, a wait and the value stack. */
private val lacksSource = """
%import textio
%import diskio
%import fileio
%zeropage basicsafe
main {
    sub start() {
        uword[] words = [${lacksWords.joinToString()}]
        long[] longs = [${lacksLongs.joinToString()}]
        ubyte @shared b
        uword @shared w
        ubyte @shared i
        ubyte[4] buffer
        b = 0
        repeat 256 {
            txt.print_ub(sqrt(b))
            if b != 255
                txt.spc()
            b++
        }
        txt.nl()
        w = 0
        repeat 256 {
            txt.print_ub(sqrt(w))
            txt.spc()
            w += 257
        }
        for i in 0 to len(words)-1 {
            txt.print_ub(sqrt(words[i]))
            if i != len(words)-1
                txt.spc()
        }
        txt.nl()
        for i in 0 to len(longs)-1 {
            txt.print_l(sqrt(longs[i]))
            if i != len(longs)-1
                txt.spc()
        }
        txt.nl()
        txt.print_uw(sys.argc())
        txt.nl()
        txt.print(sys.argv(0))
        txt.print("|\n")
        txt.print(diskio.curdir())
        txt.print("|\n")
        diskio.mkdir("d")
        diskio.delete("x")
        txt.print_bool(diskio.f_open("x"))
        txt.spc()
        txt.print_bool(diskio.load("x", &buffer) == 0)
        txt.spc()
        txt.print_bool(diskio.save("x", &buffer, 4))
        txt.spc()
        txt.print_bool(diskio.exists("x"))
        txt.spc()
        txt.print_bool(fileio.open("x", "rb") == 0)
        txt.spc()
        txt.print_bool(fileio.flush(0))
        txt.spc()
        txt.print_bool(diskio.directory())
        txt.nl()
        sys.wait(1)
        push(7)
        txt.print_ub(pop())
        txt.nl()
    }
}"""

private fun generateBindings(dir: Path, fileName: String, triple: String, vararg args: String): Path {
    val output = dir.resolve(fileName)
    val (exitCode, messages) = execute(checkNotNull(python3), Path("..", "scripts", "c-header-to-prog8.py").toAbsolutePath().normalize().toString(),
        *args, "--triple", triple, "--clang", clangOf(null), "-o", output.toString())
    withClue(messages) { exitCode shouldBe 0 }
    return output
}

/** A program that writes, reads back and removes a file through the generated c_stdio bindings, keeping the FILE pointers in [fileType] variables. */
private fun stdioBindingsProgram(fileType: String, extra: String) = """
    %import textio
    %import stdio
    %zeropage basicsafe
    main {
        sub start() {
            $fileType f = c_stdio.fopen("bindings.tmp", "w")
            void c_stdio.fputs("written by fputs\n", f)
            void c_stdio.fputc('!', f)
            void c_stdio.fclose(f)
            f = c_stdio.fopen("bindings.tmp", "r")
            ubyte[40] buffer
            void c_stdio.fgets(buffer, len(buffer), f)
            txt.print(buffer)
            txt.print_l(c_stdio.fgetc(f))
            txt.nl()
            txt.print_l(c_stdio.fgetc(f))
            txt.nl()
            txt.print_l(c_stdio.EOF)
            txt.nl()
            $extra
            void c_stdio.fclose(f)
            void c_stdio.remove("bindings.tmp")
        }
    }"""

// a python.org install on Windows has no python3 command, and its python is Python 3
private val python3: String? = listOf("python3", "python").firstOrNull { LlvmToolLocator.find(it) != null }

// a pty and its TIOCSWINSZ only exist on Unix
private val requiresPty: (TestCase) -> Enabled = {
    when {
        System.getProperty("os.name").orEmpty().startsWith("Windows") -> Enabled.disabled("a pty needs Unix")
        python3 == null -> Enabled.disabled("python3 not found on the PATH")
        else -> requiresNativeLlvm(it)
    }
}

/** Runs the program given as its argument in a pty of 132 x 43, then again with an argument in one of 100 x 30 that becomes 120 x 40. */
private val ptyScript = """
import fcntl, os, pty, select, struct, sys, termios, time

def set_size(fd, columns, rows):
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, columns, 0, 0))

def run(args, columns, rows, resize=None):
    pid, fd = pty.fork()
    if pid == 0:
        os.execv(args[0], args)
    set_size(fd, columns, rows)
    output = b""
    start = time.time()
    resized = False
    while time.time() - start < 20:
        if resize and not resized and b"\n" in output:
            set_size(fd, *resize)
            resized = True
        ready, _, _ = select.select([fd], [], [], 0.1)
        if ready:
            try:
                data = os.read(fd, 1024)
            except OSError:
                break
            if not data:
                break
            output += data
    os.waitpid(pid, 0)
    return output.decode()

program = sys.argv[1]
sys.stdout.write(run([program], 132, 43))
sys.stdout.write(run([program, "wait"], 100, 30, resize=(120, 40)))
""".trimIndent()

private val requiresNativeLlvmAndPython: (TestCase) -> Enabled = {
    if (python3 == null) Enabled.disabled("python3 not found on the PATH") else requiresNativeLlvm(it)
}

private val requiresWasmAndPython: (TestCase) -> Enabled = {
    if (python3 == null) Enabled.disabled("python3 not found on the PATH") else requiresWasm(it)
}


/**
 * Builds a static library with p8test_answer() returning 42 in a directory with a space in its name, links it into a program
 * for [target] with -Xlink, and checks that launchEmulator builds and runs the program, which exits with that answer.
 */
private fun linksExtraLibrary(outputDir: Path, target: LlvmTarget, dirName: String, ar: Path, compileLibrary: (Path, Path) -> List<String>) {
    val dir = outputDir.resolve(dirName).createDirectories()
    val libraryDir = dir.resolve("lib dir").createDirectories()
    val source = libraryDir.resolve("p8test.c").also { it.writeText("int p8test_answer(void) { return 42; }\n") }
    val objectFile = libraryDir.resolve("p8test.o")
    withClue("compiling the library") { execute(*compileLibrary(source, objectFile).toTypedArray()).first shouldBe 0 }
    // the Microsoft linker finds -lp8test as p8test.lib
    val archive = if (target.profile.triple.endsWith("-windows-msvc")) "p8test.lib" else "libp8test.a"
    withClue("archiving the library") { execute(ar.toString(), "rcs", libraryDir.resolve(archive).toString(), objectFile.toString()).first shouldBe 0 }
    val linking = LlvmTarget(target.pointerSize, target.profile, extraLinkArgs = listOf("-L$libraryDir", "-lp8test"))
    val program = """
        %zeropage basicsafe
        main {
            extsub p8test_answer() -> long
            sub start() {
                sys.exit(p8test_answer() as ubyte)
            }
        }"""
    val llFile = compiledLlFile(compileText(linking, false, program, dir))
    printedOnStdout { linking.launchEmulator(1, llFile, quiet = false) } shouldContain "Program exited with status 42"
}

private fun compiledLlFile(result: CompilationResult?): Path {
    val compiled = result.shouldNotBeNull()
    val file = OutputFiles.of(compiled.compilationOptions, compiled.compilerAst.name).programFile
    withClue("$file should exist") { file.exists() shouldBe true }
    return file
}

// llvm-as and clang of one LLVM installation; Homebrew installs LLVM keg-only, outside the PATH
// the clang that prog8c uses by default, which is the one next to llvm-as if there is one
private val defaultClang: Path? = LlvmToolLocator.clang()
private val llvmAr: Path? = LlvmToolLocator.besideClang("llvm-ar", defaultClang)

/** The clang that prog8c builds the programs of [profile] with, or the default one when there is no profile. */
private fun clangOf(profile: LlvmTripleProfile?): String = checkNotNull(profile?.resolveClang(null) ?: defaultClang).toString()

private val requiresNativeLlvm: (TestCase) -> Enabled = {
    when {
        noHostLlvmProfileReason != null -> Enabled.disabled(noHostLlvmProfileReason!!)
        defaultClang == null -> Enabled.disabled("clang not found on the PATH or in /opt/homebrew/opt/llvm/bin")
        else -> Enabled.enabled
    }
}

private val requiresNativeLlvmAndAr: (TestCase) -> Enabled = {
    if (llvmAr == null) Enabled.disabled("llvm-ar not found next to clang or on the PATH") else requiresNativeLlvm(it)
}

/**
 * Runs a bare metal program with qemu's [command]. On a Windows host, the double quotes of the semihosting arguments need
 * backslashes, as LlvmToolchain.runExecutable gives them, and qemu writes the console output with \r\n line ends.
 */
private fun runOnQemu(command: List<String>, stdin: Path, directory: Path?, profile: LlvmTripleProfile? = null): Pair<Int, String> {
    val windows = System.getProperty("os.name").startsWith("Windows")
    val words = if (windows) command.map { word -> Regex("""(\\*)"""").replace(word) { it.groupValues[1] + it.groupValues[1] + "\\\"" } } else command
    val (exitCode, output) = execute(*words.toTypedArray(), stdin = stdin, directory = directory, profile = profile).also { Files.deleteIfExists(stdin) }
    return exitCode to if (windows) output.replace("\r\n", "\n") else output
}

/** The ar of the gcc toolchain whose gcc is [gcc], which may have a .exe extension. */
private fun archiverBeside(gcc: String): Path {
    val extension = if (gcc.endsWith(".exe")) ".exe" else ""
    return Path(gcc.removeSuffix(extension).removeSuffix("gcc") + "ar" + extension)
}

/** [file] with the output extension of the host's triple profile, such as .exe on Windows. */
private fun hostExecutable(file: Path): Path = file.resolveSibling(file.fileName.toString() + checkNotNull(hostLlvmProfile).outputExtension)

/**
 * Builds the .ll file, compiled for [hostLlvmTarget], into an executable as the compiler does with the host's profile, and runs it with [input]
 * on stdin and the command line [args], in the working [directory] if there is one; returns its exit code and output, or clang's if that failed.
 */
private fun buildAndRun(llFile: Path, input: String = "", args: List<String> = emptyList(), directory: Path? = null): Pair<Int, String> {
    val executable = hostExecutable(llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll")))
    if (!LlvmProgramRunner().build(llFile, executable, hostLlvmProfile))
        return 1 to "building $executable failed, see the messages on stderr"
    val stdin = executable.resolveSibling("${executable.fileName}.stdin").also { it.writeText(input) }
    return execute(executable.toString(), *args.toTypedArray(), stdin = stdin, directory = directory)
}

private val requiresWasm: (TestCase) -> Enabled = skippedInLightRuns {
    val sysroot = System.getenv("WASI_SYSROOT") ?: "/opt/homebrew/opt/wasi-libc/share/wasi-sysroot"
    fun onPath(tool: String) = LlvmToolLocator.find(tool) != null
    when {
        defaultClang == null -> Enabled.disabled("clang not found on the PATH or in /opt/homebrew/opt/llvm/bin")
        !Files.isDirectory(Path(sysroot)) -> Enabled.disabled("no WASI sysroot in WASI_SYSROOT or $sysroot")
        !onPath("wasm-ld") -> Enabled.disabled("wasm-ld (from lld) not found on the PATH")
        !onPath("wasmtime") -> Enabled.disabled("wasmtime not found on the PATH")
        else -> Enabled.enabled
    }
}

/**
 * Builds the .ll file into a .wasm file with clang and the clang arguments of the llvm32 target's profile, and runs it
 * with the profile's run command, in the working [directory] (default: next to the .ll file). The profile makes wasm-ld
 * warnings fatal, because a function signature mismatch only warns, and traps when called.
 */
private fun buildAndRunWasm(llFile: Path, input: String = "", args: List<String> = emptyList(), directory: Path? = null): Pair<Int, String> {
    val profile = LlvmTarget(4).profile
    val wasm = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + profile.outputExtension)
    val compiled = execute(clangOf(profile), *profile.clangArgs.toTypedArray(), "-O2", "-Wno-override-module",
        llFile.toString(), "-o", wasm.toString(), profile = profile)
    if (compiled.first != 0)
        return compiled
    val stdin = wasm.resolveSibling("${wasm.fileName}.stdin").also { it.writeText(input) }
    val command = LlvmTripleProfile.runCommandFor(profile.runCommand, wasm.toAbsolutePath().toString(), args)
    return execute(*command.toTypedArray(), stdin = stdin, directory = directory ?: llFile.parent, profile = profile)
}

private val requiresWasmAndAr: (TestCase) -> Enabled = {
    if (llvmAr == null) Enabled.disabled("llvm-ar not found next to clang or on the PATH") else requiresWasm(it)
}

private val armProfile = LlvmTripleProfile.resolve("armv7a-none-eabihf")

private fun armTarget() = LlvmTarget(4, armProfile)

private val requiresArm: (TestCase) -> Enabled = skippedInLightRuns {
    val linker = try { armProfile.linkCommand?.first()?.let { Path(LlvmToolLocator.executableName(it)) } } catch (_: IllegalArgumentException) { null } catch (_: InvalidPathException) { null }
    fun onPath(tool: String) = LlvmToolLocator.find(tool) != null
    when {
        defaultClang == null -> Enabled.disabled("clang not found on the PATH or in /opt/homebrew/opt/llvm/bin")
        linker == null || !Files.isExecutable(linker) -> Enabled.disabled("arm-none-eabi-gcc of the Arm GNU Toolchain not found in ARM_GNU_TOOLCHAIN or its default location")
        !onPath("qemu-system-arm") -> Enabled.disabled("qemu-system-arm not found on the PATH")
        else -> Enabled.enabled
    }
}

/**
 * Builds the .ll file into a .elf file with clang and the link command and console code of the bare metal ARM profile, and runs it on qemu
 * with [input] and a Ctrl-D, which ends it, on stdin, the command line [args] and the working [directory] (default: next to the .ll file).
 */
private fun buildAndRunArm(llFile: Path, input: String = "", args: List<String> = emptyList(), directory: Path? = null): Pair<Int, String> {
    val elf = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + armProfile.outputExtension)
    val objectFile = elf.resolveSibling("${elf.fileName}.o")
    val compiled = execute(clangOf(armProfile), *armProfile.clangArgs.toTypedArray(), "-O2", "-Wno-override-module", "-c",
        llFile.toString(), "-o", objectFile.toString(), profile = armProfile)
    if (compiled.first != 0)
        return compiled
    return linkAndRunOnQemu(armProfile, checkNotNull(armProfile.linkCommand), objectFile, elf, input, args, directory ?: llFile.parent)
}

private val riscvProfile = LlvmTripleProfile.resolve("riscv32-unknown-elf")

private fun riscvTarget() = LlvmTarget(4, riscvProfile)

// riscv-none-elf-gcc from RISCV_NONE_ELF_GCC, the PATH, or the default install location of the xPack toolchain
private val riscvGcc: Path? = System.getenv("RISCV_NONE_ELF_GCC")?.let { try { Path(it) } catch (_: InvalidPathException) { null } }
    ?: LlvmToolLocator.find("riscv-none-elf-gcc")
    ?: Path(System.getProperty("user.home"), "Library/xPacks/@xpack-dev-tools/riscv-none-elf-gcc").toFile().listFiles().orEmpty()
        .sortedDescending().map { it.toPath().resolve(".content/bin/riscv-none-elf-gcc") }.firstOrNull { Files.isExecutable(it) }

private val requiresRiscv: (TestCase) -> Enabled = skippedInLightRuns {
    fun onPath(tool: String) = LlvmToolLocator.find(tool) != null
    when {
        defaultClang == null -> Enabled.disabled("clang not found on the PATH or in /opt/homebrew/opt/llvm/bin")
        riscvGcc == null -> Enabled.disabled("riscv-none-elf-gcc not found in RISCV_NONE_ELF_GCC, on the PATH or in ~/Library/xPacks")
        !onPath("qemu-system-riscv32") -> Enabled.disabled("qemu-system-riscv32 not found on the PATH")
        else -> Enabled.enabled
    }
}

// launchEmulator links with the profile's own link command, which finds riscv-none-elf-gcc only through RISCV_NONE_ELF_GCC or the PATH
private val requiresRiscvOnThePath: (TestCase) -> Enabled = skippedInLightRuns {
    val linker = riscvProfile.linkCommand?.first()
    val found = linker != null && LlvmToolLocator.find(linker) != null || System.getenv("RISCV_NONE_ELF_GCC") != null
    if (!found) Enabled.disabled("riscv-none-elf-gcc is not in RISCV_NONE_ELF_GCC or on the PATH") else requiresRiscv(it)
}

/** Builds the .ll file with the link command, boot and console code of the bare metal RISC-V profile, and runs it as [buildAndRunArm] does. */
private fun buildAndRunRiscv(llFile: Path, input: String = "", args: List<String> = emptyList(), directory: Path? = null): Pair<Int, String> {
    val elf = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + riscvProfile.outputExtension)
    val objectFile = elf.resolveSibling("${elf.fileName}.o")
    val compiled = execute(clangOf(riscvProfile), *riscvProfile.clangArgs.toTypedArray(), "-O2", "-Wno-override-module", "-c",
        llFile.toString(), "-o", objectFile.toString(), profile = riscvProfile)
    if (compiled.first != 0)
        return compiled
    val linkCommand = listOf(checkNotNull(riscvGcc).toString()) + checkNotNull(riscvProfile.linkCommand).drop(1)
    return linkAndRunOnQemu(riscvProfile, linkCommand, objectFile, elf, input, args, directory ?: llFile.parent)
}

private val mosSimProfile = LlvmTripleProfile.resolve("mos-sim")
private val z80Profile = LlvmTripleProfile.resolve("z80-test")
private val mc6809SimProfile = LlvmTripleProfile.resolve("mc6809-sim")

/**
 * Why [profile] can't build for here, or null when the [variables] (name to what it names) are set and its clang is found,
 * and with [needsTools] also the programs of its link and run commands.
 */
private fun noProfileToolsReason(profile: LlvmTripleProfile, variables: Map<String, String>, needsTools: Boolean): String? {
    variables.entries.firstOrNull { System.getenv(it.key) == null }?.let { return "${it.key}, ${it.value}, is not set" }
    val clang = try { profile.resolveClang(null) } catch (x: IllegalArgumentException) { return x.message }
    if (clang == null)
        return "the clang of llvm triple profile '${profile.name}' was not found"
    if (needsTools) {
        for ((program, command) in listOfNotNull(profile.linkCommand?.first()?.let { it to "link" }, profile.runCommand?.first()?.let { it to "run" })) {
            val found = try { LlvmToolLocator.locate(program) { profile.tools.directories() } } catch (x: IllegalArgumentException) { return x.message }
            if (found == null)
                return "the program '$program' of the $command command of llvm triple profile '${profile.name}' was not found"
        }
    }
    return null
}

// gradle -Plight leaves out the slow runs: on emulators, qemu, wasm, node and the llvm16 tool chains
private val lightTestRun = System.getProperty("prog8.lightTests") == "true"
private const val LIGHT_TEST_RUN = "a light test run (gradle -Plight) leaves out the runs on other platforms and emulators"

private fun skippedInLightRuns(check: (TestCase) -> Enabled): (TestCase) -> Enabled =
    { if (lightTestRun) Enabled.disabled(LIGHT_TEST_RUN) else check(it) }

private fun enabledUnless(reason: String?): Enabled =
    if (lightTestRun) Enabled.disabled(LIGHT_TEST_RUN) else reason?.let { Enabled.disabled(it) } ?: Enabled.enabled

private val requiresMosSim: (TestCase) -> Enabled = {
    enabledUnless(noProfileToolsReason(mosSimProfile, mapOf("LLVM_MOS" to "the llvm-mos SDK directory"), true))
}

private val requiresMosC64Clang: (TestCase) -> Enabled = {
    enabledUnless(noProfileToolsReason(LlvmTripleProfile.resolve("mos-c64"), mapOf("LLVM_MOS" to "the llvm-mos SDK directory"), false))
}

/** Why [profile], built on z80-z88dk, can't build or run here, or null. */
private fun z88dkReason(profile: LlvmTripleProfile): String? =
    noProfileToolsReason(profile, mapOf("LLVM_Z80" to "the llvm-z80 directory", "Z88DK" to "the z88dk directory"), true)
        ?: Path(System.getenv("LLVM_Z80"), "lib", "z80", "z80_rt_z88dk.lib").takeUnless { it.exists() }
            ?.let { "$it, llvm-z80's support library built for z88dk, was not found" }

private val requiresZ80: (TestCase) -> Enabled = { enabledUnless(z88dkReason(z80Profile)) }

private val requiresMc6809Sim: (TestCase) -> Enabled = {
    enabledUnless(noProfileToolsReason(mc6809SimProfile, mapOf("LLVM_MC6809" to "the llvm-mc6809 directory"), true))
}

private val requiresMc6809Clang: (TestCase) -> Enabled = {
    enabledUnless(noProfileToolsReason(LlvmTripleProfile.resolve("mc6809-coco"), mapOf("LLVM_MC6809" to "the llvm-mc6809 directory"), false))
}

private fun testProfile(name: String) = LlvmTripleProfile.load(fixturesDir.resolve("llvm-triples/$name.properties").toAbsolutePath())

private val tnylpoProfile = testProfile("tnylpo-cpm")

// the run commands of these test profiles start with python, so the emulators are checked here, and zcc in their base profiles
private val requiresTnylpo: (TestCase) -> Enabled = {
    enabledUnless(z88dkReason(LlvmTripleProfile.resolve("z80-cpm"))
        ?: "tnylpo not found on the PATH".takeIf { LlvmToolLocator.find("tnylpo") == null }
        ?: "python3 not found on the PATH".takeIf { python3 == null })
}

// trs80gp opens a window for every run, so its tests only run when TRS80GP names it
private val requiresTrs80gp: (TestCase) -> Enabled = {
    val trs80gp = System.getenv("TRS80GP")
    enabledUnless(z88dkReason(LlvmTripleProfile.resolve("z80-trs80-cmd"))
        ?: "TRS80GP, the path of the trs80gp emulator, is not set".takeIf { trs80gp == null }
        ?: "TRS80GP names $trs80gp, which doesn't exist".takeIf { trs80gp != null && !Path(trs80gp).isRegularFile() }
        ?: "python3 not found on the PATH".takeIf { python3 == null })
}

/**
 * An llvm16 profile whose run command runs the programs here, in [displayName]; [notRun] names the programs that don't run there,
 * with the reason, and [only], when given, the only programs that run there. [runnerOutput] matches what the runner itself prints,
 * which is removed from the output. With [pythonScript] the run command's first word is replaced by the python found here.
 */
private class Llvm16ProgramRunner(val profile: LlvmTripleProfile, val displayName: String, val requires: (TestCase) -> Enabled, val notRun: Map<String, String>,
                                  val runnerOutput: Regex? = null, val only: Set<String>? = null, val pythonScript: Boolean = false) {
    fun runs(program: String) = program !in notRun && (only == null || program in only)

    // a profile loaded from a file is named by its path
    val directoryName = Path(profile.name).fileName.toString().removeSuffix(".properties")

    /**
     * Builds the .ll file, compiled for llvm16 with [profile], as the compiler does, and runs it with [input] on stdin and the command line [args],
     * in the working [directory].
     */
    fun buildAndRun(llFile: Path, input: String = "", directory: Path? = null, args: List<String> = emptyList()): Pair<Int, String> {
        val executable = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + profile.outputExtension)
        if (!LlvmProgramRunner().build(llFile, executable, profile))
            return 1 to "building $executable failed, see the messages on stderr"
        val stdin = executable.resolveSibling("${executable.fileName}.stdin").also { it.writeText(input) }
        val command = LlvmTripleProfile.runCommandFor(profile.runCommand, executable.toAbsolutePath().toString(), args)
            .let { if (pythonScript) listOf(checkNotNull(python3)) + it.drop(1) else it }
        val (exitCode, output) = execute(*command.toTypedArray(), stdin = stdin, directory = directory ?: llFile.parent, profile = profile).also { Files.deleteIfExists(stdin) }
        return exitCode to (runnerOutput?.replace(output, "") ?: output)
    }
}

/** Links [objectFile] and the startup sources of [profile] into [elf] with [linkCommand], and runs it on qemu with [input] and a Ctrl-D on stdin. */
private fun linkAndRunOnQemu(profile: LlvmTripleProfile, linkCommand: List<String>, objectFile: Path, elf: Path, input: String, args: List<String>,
                             directory: Path): Pair<Int, String> {
    val startup = profile.writeStartupSources(elf)
    val link = linkCommand.flatMap { word ->
        if (word == "{startup}") startup.map { it.toString() }
        else listOf(word.replace("{object}", objectFile.toString()).replace("{file}", elf.toString()))
    }
    val linked = execute(*link.toTypedArray(), profile = profile)
    Files.deleteIfExists(objectFile)
    startup.forEach { Files.deleteIfExists(it) }
    if (linked.first != 0)
        return linked
    val stdin = elf.resolveSibling("${elf.fileName}.stdin").also { it.writeText(input + "\u0004") }
    val command = LlvmTripleProfile.runCommandFor(profile.runCommand, elf.toAbsolutePath().toString(), args)
    return runOnQemu(command, stdin, directory, profile)
}

private val emscriptenProfile = LlvmTripleProfile.resolve("wasm32-unknown-emscripten")

private fun emscriptenTarget() = LlvmTarget(4, emscriptenProfile)

private val emcc: Path? = System.getenv("EMCC")?.let { try { Path(it) } catch (_: InvalidPathException) { null } }
    ?: System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .mapNotNull { try { Path(it).resolve("emcc") } catch (_: InvalidPathException) { null } }.firstOrNull { Files.isExecutable(it) }

private val requiresEmscripten: (TestCase) -> Enabled = skippedInLightRuns {
    fun onPath(tool: String) = LlvmToolLocator.find(tool) != null
    when {
        defaultClang == null -> Enabled.disabled("clang not found on the PATH or in /opt/homebrew/opt/llvm/bin")
        emcc == null -> Enabled.disabled("emcc not found in EMCC or on the PATH")
        !onPath("node") -> Enabled.disabled("node not found on the PATH")
        else -> Enabled.enabled
    }
}

// launchEmulator runs the profile's own link command, which finds emcc only through EMCC or the PATH
private val requiresEmscriptenOnThePath: (TestCase) -> Enabled = skippedInLightRuns {
    val found = System.getenv("EMCC") != null || System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .any { try { Files.isExecutable(Path(it).resolve("emcc")) } catch (_: InvalidPathException) { false } }
    if (!found) Enabled.disabled("emcc is not in EMCC or on the PATH") else requiresEmscripten(it)
}

/**
 * Builds the .ll file into a single .js file with clang and the link command of the Emscripten profile, and runs it with node,
 * giving it [input] on stdin and the command line [args], in the working [directory] (default: next to the .ll file).
 */
private fun buildAndRunEmscripten(llFile: Path, input: String = "", args: List<String> = emptyList(), directory: Path? = null): Pair<Int, String> {
    val js = llFile.resolveSibling(llFile.fileName.toString().removeSuffix(".ll") + emscriptenProfile.outputExtension)
    val objectFile = js.resolveSibling("${js.fileName}.o")
    val compiled = execute(clangOf(emscriptenProfile), *emscriptenProfile.clangArgs.toTypedArray(), "-O2", "-Wno-override-module", "-c",
        llFile.toString(), "-o", objectFile.toString(), profile = emscriptenProfile)
    if (compiled.first != 0)
        return compiled
    val link = listOf(checkNotNull(emcc).toString()) + checkNotNull(emscriptenProfile.linkCommand).drop(1)
        .map { it.replace("{object}", objectFile.toString()).replace("{file}", js.toString()) }
    val linked = execute(*link.toTypedArray(), profile = emscriptenProfile)
    Files.deleteIfExists(objectFile)
    if (linked.first != 0)
        return linked
    val stdin = js.resolveSibling("${js.fileName}.stdin").also { it.writeText(input) }
    val command = LlvmTripleProfile.runCommandFor(emscriptenProfile.runCommand, js.toAbsolutePath().toString(), args)
    return execute(*command.toTypedArray(), stdin = stdin, directory = directory ?: llFile.parent, profile = emscriptenProfile)
}

/** The program exits with 20 times its argument count, plus the length of its first argument, plus 1 if the second is "-v"; WASI only allows a status below 126. */
private fun launchesWithArguments(target: LlvmTarget, directory: Path) {
    val source = """
        %import strings
        %zeropage basicsafe
        main {
            sub start() {
                ubyte status = lsb(sys.argc()) * 20 + strings.length(sys.argv(1))
                if strings.compare(sys.argv(2), "-v") == 0
                    status++
                sys.exit(status)
            }
        }"""
    val llFile = compiledLlFile(compileText(target, false, source, directory.createDirectories()))
    printedOnStdout { target.launchEmulator(1, llFile, quiet = false, listOf("a, b c", "-v", "")) } shouldContain "Program exited with status ${4 * 20 + 6 + 1}"
    printedOnStdout { target.launchEmulator(1, llFile, quiet = false) } shouldContain "Program exited with status 20"
}

private fun execute(vararg command: String, stdin: Path? = null, directory: Path? = null, profile: LlvmTripleProfile? = null): Pair<Int, String> {
    val builder = LlvmTripleProfile.processBuilder(profile, command.toList()).redirectErrorStream(true)
    stdin?.let { builder.redirectInput(it.toFile()) }
    directory?.let { builder.directory(it.toFile()) }
    val process = builder.start()
    if (stdin == null)
        process.outputStream.close()
    // read on another thread, so that a program that hangs, like qemu after a crash, is stopped after the timeout
    val output = CompletableFuture.supplyAsync { process.inputStream.bufferedReader().use { it.readText() } }
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly().waitFor()
        error("${command.first()} did not finish within 60 seconds and was stopped")
    }
    return process.exitValue() to output.join()
}

/** Other specs may print on System.out at the same time, so only check that the captured text contains something. */
private fun printedOnStdout(action: () -> Unit): String {
    val original = System.out
    val captured = ByteArrayOutputStream()
    System.setOut(PrintStream(captured, true, Charsets.UTF_8))
    try {
        action()
    } finally {
        System.setOut(original)
    }
    return captured.toString(Charsets.UTF_8)
}

private fun exitStatusOnVirtualMachine(irFile: Path): Int {
    val vm = VirtualMachine(IRFileReader().read(irFile))
    try {
        while (true)
            vm.step(1000)
    } catch (exit: ProgramExitException) {
        return exit.status
    }
}

// these use uquad as the address type, which only holds addresses where pointers have 8 bytes
private val programsWith64BitAddresses = setOf(
    "64-bit addresses",
    "64-bit addresses beyond 4 GiB through pushp, popp, pokep and peekp, and defer with computed untyped addresses",
    "uquad addresses with signed operands, long values, strings and typed address initializers",
    "uquad and typed pointer loop variables over uquad address arrays",
    "uquad struct fields indexed like the address they hold",
    "a uquad address dereferenced with ^^ reads and writes the byte at that address",
    "inlined subroutines compute with pointer arguments as their integer parameters, and with integer arguments as their pointer parameters",
    "uquad constants folded with signed operands as at runtime, and typed pointers compared with negative numbers",
    "the untyped pointer is a uquad in variables, constants, parameters, return values, struct fields and arrays",
    "a goto through a uquad address variable ends a subroutine that returns a value",
    "in-place updates of uquad and pointer address array elements with a variable index",
    "negative and signed indexes on a uquad address",
    "abs, min, max, clamp, sgn and sqrt with quads and uquads, and sgn of unsigned values"
)

// these declare C functions with the 64-bit size_t of LP64 hosts, so they only link and run right where pointers have 8 bytes
private val programsWithLp64Extsubs = setOf(
    "extsubs call C library functions with long, quad, uquad, float, string and pointer types"
)

// programs that don't run as they are under wasmtime: WASI's working directory is "/" rather than a host path;
// and extsubs declared with the 64-bit size_t of LP64 hosts don't link against wasi-libc
private val notRunUnderWasmtime = setOf(
    "diskio directories, renaming and deleting"
) + programsWithLp64Extsubs

// programs that don't run as they are with Emscripten: extsubs declared with the 64-bit size_t of LP64 hosts don't link
private val notRunUnderEmscripten = programsWithLp64Extsubs

// programs that don't run as they are on bare metal ARM: newlib on semihosting has no mkdir, chdir, rmdir and getcwd,
// its rename fails, and it loses the position in a file when a seek fails; extsubs declared with the 64-bit size_t of LP64 hosts get wrong results
private val notRunOnArm = setOf(
    "diskio directories, renaming and deleting",
    "diskio directory listings of the files and subdirectories, sorted by name",
    "diskio writing, reading lines, seeking in and deleting a text file",
    "fileio copying between two open files, seeking and the end of the file",
    "diskio renaming and deleting files",
    "diskio status of the last disk operation"
) + programsWithLp64Extsubs

// the same on bare metal RISC-V, except that its newlib keeps the position in a file when a seek fails
private val notRunOnRiscv = setOf(
    "diskio directories, renaming and deleting",
    "diskio directory listings of the files and subdirectories, sorted by name",
    "diskio renaming and deleting files",
    "diskio status of the last disk operation"
) + programsWithLp64Extsubs

// llvm16 has the arena of the 6502 targets, without the Arena state of llvm32 and llvm64
private val programsWithArenaState = setOf("arena allocations aligned to 8 bytes, and sys.wait and sys.waitvsync")

private val programsWithWideAddresses =
    programsWith64BitAddresses - "abs, min, max, clamp, sgn and sqrt with quads and uquads, and sgn of unsigned values" + listOf(
        $$"32-bit literals above $7fff_ffff keep their written value as a uquad, quad or pointer, also in comparisons and regrouped constants",
        "untyped pointers",
        "pointer element updates and offsets beyond 64 KiB",
        "memcopy, memset and memsetw of more than 65535 bytes, and overlapping copies in both directions",
        "lsb, msb, lsw and msw of quads and addresses, and signed offsets to addresses",
        "struct pointer field indexes beyond 64 KiB and negative ones"
    )

private val programsWithFloats = listOf(
    "multi-value returns with a call in the first value or a float value, and repeat counts above 65536",
    "subroutines with parameters and return values",
    "arrays",
    "64-bit quad and uquad integers",
    "quad and uquad conversions",
    "extsubs call C library functions with long, quad, uquad, float, string and pointer types",
    "floats library",
    "floats printing, conversion to and from strings, and random numbers"
)

// the programs that don't run as they are on llvm16 in mos-sim, with the reason
private val notRunOnMos: Map<String, String> =
    programsWithWideAddresses.associateWith { "addresses wider than the 16-bit pointers of llvm16" } +
    programsWithFloats.associateWith { "floats are not supported yet on llvm16" } +
    listOf(
        "command line arguments",
        "command line arguments when there are none",
        "sys.argc and sys.argv with a single argument"
    ).associateWith { "mos-sim passes no command line, not even the program name: argc is 0" } +
    listOf(
        "diskio writing, reading lines, seeking in and deleting a text file",
        "diskio directories, renaming and deleting",
        "diskio directory listings of the files and subdirectories, sorted by name",
        "fileio copying between two open files, seeking and the end of the file",
        "diskio saving and loading memory",
        "fileio appending to a file",
        "diskio renaming and deleting files",
        "diskio status of the last disk operation"
    ).associateWith { "mos-sim has no file system" } +
    mapOf(
        "math atan2, direction, mul16_last_upper, sorting and lineclip" to "math.atan2 needs atan2f and floorf, which the mos-sim C library lacks",
        "arena allocations aligned to 8 bytes, and sys.wait and sys.waitvsync" to "the llvm16 arena is the word arena of the 6502 targets, without an Arena state"
    )

// the programs that don't run as they are on llvm16 in usim09batch, with the reason
private val notRunOn6809: Map<String, String> =
    programsWithWideAddresses.associateWith { "addresses wider than the 16-bit pointers of llvm16" } +
    programsWithFloats.associateWith { "floats are not supported yet on llvm16" } +
    listOf(
        "command line arguments",
        "command line arguments when there are none",
        "sys.argc and sys.argv with a single argument"
    ).associateWith { "usim09batch passes no command line, not even the program name: argc is 0" } +
    listOf(
        "diskio writing, reading lines, seeking in and deleting a text file",
        "diskio directories, renaming and deleting",
        "diskio directory listings of the files and subdirectories, sorted by name",
        "fileio copying between two open files, seeking and the end of the file",
        "diskio saving and loading memory",
        "fileio appending to a file",
        "diskio renaming and deleting files",
        "diskio status of the last disk operation"
    ).associateWith { "picolibc's semihost build for usim09batch has no file system: fopen links but returns NULL" } +
    mapOf(
        "math atan2, direction, mul16_last_upper, sorting and lineclip" to "math.atan2 needs atan2f and floorf, which picolibc lacks without its float library",
        "arena allocations aligned to 8 bytes, and sys.wait and sys.waitvsync" to "the llvm16 arena is the word arena of the 6502 targets, without an Arena state"
    )

// the programs that don't run as they are on llvm16 in z88dk-ticks, with the reason
private val notRunOnZ80: Map<String, String> =
    mapOf(
        "floats printing, conversion to and from strings, and random numbers" to "its values need 64-bit floats; llvm16's are 32 bits (see the 32-bit version)",
        "extsubs call C library functions with long, quad, uquad, float, string and pointer types" to "z88dk's math32 library has no cbrt"
    ) +
    programsWithWideAddresses.associateWith { "addresses wider than the 16-bit pointers of llvm16" } +
    listOf(
        "command line arguments",
        "command line arguments when there are none",
        "sys.argc and sys.argv with a single argument"
    ).associateWith { "z88dk-ticks passes no command line, not even the program name: argc is 0" } +
    listOf(
        "diskio directories, renaming and deleting",
        "diskio directory listings of the files and subdirectories, sorted by name",
        "diskio renaming and deleting files",
        "diskio status of the last disk operation"
    ).associateWith { "z88dk +test has no directories, and z88dk-ticks can't rename or delete files" } +
    listOf(
        "diskio writing, reading lines, seeking in and deleting a text file",
        "diskio saving and loading memory",
        "fileio appending to a file"
    ).associateWith { "the ftell of z88dk-ticks always gives -1, so the file position and size are unknown, and it can't delete a file" } +
    mapOf(
        "fileio copying between two open files, seeking and the end of the file" to
            "the fread of z88dk +test doesn't set the end-of-file flag, so a loop that reads until fileio.eof() never ends",
        "arena allocations aligned to 8 bytes, and sys.wait and sys.waitvsync" to "the llvm16 arena is the word arena of the 6502 targets, without an Arena state",
        "pointers to memory-mapped variables use the same storage as the variables" to
            $$"the +test program starts at address 0, so its own variables are at the memory-mapped $0400"
    )

// what no z88dk platform runs as it is
private val notRunOnZ88dk: Map<String, String> =
    mapOf(
        "floats printing, conversion to and from strings, and random numbers" to "its values need 64-bit floats; llvm16's are 32 bits (see the 32-bit version)",
        "extsubs call C library functions with long, quad, uquad, float, string and pointer types" to "z88dk's math32 library has no cbrt"
    ) +
    programsWithWideAddresses.associateWith { "addresses wider than the 16-bit pointers of llvm16" } +
    mapOf(
        "arena allocations aligned to 8 bytes, and sys.wait and sys.waitvsync" to "the llvm16 arena is the word arena of the 6502 targets, without an Arena state"
    )

// the programs that don't run as they are on llvm16 in tnylpo, with the reason
private val notRunOnTnylpo: Map<String, String> = notRunOnZ88dk +
    listOf(
        "console input",
        "line input ends the program at the end of the input",
        "line input reports the end of the input with eof_exit false"
    ).associateWith {
        "tnylpo turns each LF of the input into a CR, so a CR LF line end is two line ends, and at the end of the input it " +
            "gives ^Z (CP/M's end of file) forever, which z88dk's fgetc_cons passes on as a character"
    } +
    listOf(
        "diskio writing, reading lines, seeking in and deleting a text file",
        "diskio saving and loading memory",
        "fileio appending to a file"
    ).associateWith { "a CP/M file is a whole number of 128-byte records, so its size is rounded up and a read goes on past the written end" } +
    listOf(
        "diskio directories, renaming and deleting",
        "diskio directory listings of the files and subdirectories, sorted by name"
    ).associateWith { "CP/M has no directories" } +
    mapOf(
        "command line arguments" to "the CCP upper-cases the command line and splits it at spaces, without quoting, so an empty argument is lost",
        "sys.argc and sys.argv with a single argument" to "z88dk's CP/M startup code gives an empty program name",
        "command line arguments when there are none" to "z88dk's CP/M startup code gives an empty program name",
        "fileio copying between two open files, seeking and the end of the file" to
            "the fread of z88dk's CP/M library doesn't set the end-of-file flag, so a loop that reads until fileio.eof() never ends",
        "strings library" to "CP/M's console output expands a tab into spaces",
        "pointers to memory-mapped variables use the same storage as the variables" to
            $$"the CP/M program starts at $0100, so the memory-mapped $0400 is in its own code"
    )

// the programs that don't run as they are on llvm16 in trs80gp, with the reason
private val notRunOnTrs80gp: Map<String, String> = notRunOnZ88dk +
    listOf(
        "console input",
        "line input ends the program at the end of the input",
        "line input reports the end of the input with eof_exit false"
    ).associateWith {
        "trs80gp's keyboard input options (-i, -if, -ifr, -id, -ip) stop it from running the program file it is given, " +
            "and a keyboard has no end of the input, which these programs need"
    } +
    listOf(
        "command line arguments",
        "command line arguments when there are none",
        "sys.argc and sys.argv with a single argument"
    ).associateWith { "trs80gp passes no command line, and z88dk's TRS-80 startup code then gives argc 0, without a program name" } +
    listOf(
        "diskio directories, renaming and deleting",
        "diskio directory listings of the files and subdirectories, sorted by name"
    ).associateWith { "TRSDOS and LDOS have no directories" } +
    mapOf(
        "pointers to memory-mapped variables use the same storage as the variables" to
            $$"the memory-mapped $0400 is in the TRS-80's ROM, so the stores to it are lost"
    )

// the programs that don't run as they are on llvm16 from a .cas file in trs80gp, with the reason
private val notRunOnTrs80gpCas: Map<String, String> = notRunOnTrs80gp +
    listOf(
        "diskio writing, reading lines, seeking in and deleting a text file",
        "diskio directories, renaming and deleting",
        "diskio directory listings of the files and subdirectories, sorted by name",
        "fileio copying between two open files, seeking and the end of the file",
        "diskio saving and loading memory",
        "fileio appending to a file",
        "diskio renaming and deleting files",
        "diskio status of the last disk operation",
        "diskio.last_drive gives the drive that the DOS found or created the file on"
    ).associateWith { "without a DOS, z88dk's TRS-80 file routines are stubs that fail" } +
    mapOf("sys.ticks counts two for each tick of the DOS's 30 Hz clock" to "without LDOS there is no interrupt task, and sys.ticks() is 0",
        "sys.wait waits by the clock of sys.ticks" to "without LDOS there is no clock, and sys.wait() returns at once")

// the programs that don't run as they are on llvm16 under TRSDOS 1.3 in trs80gp, with the reason
private val notRunOnTrs80gpTrsdos: Map<String, String> = notRunOnTrs80gp +
    mapOf(
        "sys.ticks counts two for each tick of the DOS's 30 Hz clock" to "TRSDOS 1.3 has no interrupt tasks, and sys.ticks() is 0",
        "sys.wait waits by the clock of sys.ticks" to "TRSDOS 1.3 has no clock, and sys.wait() returns at once",
        "diskio saving and loading memory" to
            "creating the file hangs: the floppy controller stays busy while the DOS loads an overlay, and the DOS aborts to its prompt (not understood yet)"
    )

// a few programs for the other TRS-80 models, as a run takes about 2 seconds
private val trs80gpSmokeTests = setOf(
    "text output",
    "the z88dk textio routines",
    "the trs80m4 textio routines",
    "number formatting",
    "strings library",
    "memory routines and sys.exit",
    "recursive subroutines with only scalar locals and parameters"
)

// declared after the notRun maps, which a top-level value can only use once they are initialized
private val llvm16ProgramRunners = listOf(
    Llvm16ProgramRunner(mosSimProfile, "mos-sim", requiresMosSim, notRunOnMos),
    // z88dk-ticks prints the cycle count when the program exits, also with its -no-cycles option
    Llvm16ProgramRunner(z80Profile, "z88dk-ticks", requiresZ80, notRunOnZ80, Regex("""\nTicks: \d+\n$""")),
    Llvm16ProgramRunner(mc6809SimProfile, "usim09batch", requiresMc6809Sim, notRunOn6809),
    Llvm16ProgramRunner(tnylpoProfile, "tnylpo (CP/M)", requiresTnylpo, notRunOnTnylpo, pythonScript = true),
    Llvm16ProgramRunner(testProfile("trs80gp-m3"), "trs80gp (TRS-80 Model III, LDOS)", requiresTrs80gp, notRunOnTrs80gp, pythonScript = true),
    Llvm16ProgramRunner(testProfile("trs80gp-m3-trsdos"), "trs80gp (TRS-80 Model III, TRSDOS 1.3)", requiresTrs80gp, notRunOnTrs80gpTrsdos, pythonScript = true),
    Llvm16ProgramRunner(testProfile("trs80gp-m1"), "trs80gp (TRS-80 Model I, TRSDOS)", requiresTrs80gp, notRunOnTrs80gp, only = trs80gpSmokeTests, pythonScript = true),
    Llvm16ProgramRunner(testProfile("trs80gp-m1-ldos"), "trs80gp (TRS-80 Model I, LDOS)", requiresTrs80gp, notRunOnTrs80gp, only = trs80gpSmokeTests, pythonScript = true),
    Llvm16ProgramRunner(testProfile("trs80gp-m4"), "trs80gp (TRS-80 Model 4, TRSDOS 6)", requiresTrs80gp, notRunOnTrs80gp, pythonScript = true),
    Llvm16ProgramRunner(testProfile("trs80gp-m4-lsdos"), "trs80gp (TRS-80 Model 4, LS-DOS 6.3)", requiresTrs80gp, notRunOnTrs80gp, only = trs80gpSmokeTests, pythonScript = true),
    Llvm16ProgramRunner(testProfile("trs80gp-cas"), "trs80gp (TRS-80 Model III, ROM BASIC, .cas)", requiresTrs80gp, notRunOnTrs80gpCas, pythonScript = true)
)

/**
 * A profile whose programs are only built, as nothing here runs them; [notLinked] names the programs that don't build, with the reason.
 * [toolsReason] tells why the profile can't build here, or null.
 */
private class LinkOnlyProfile(name: String, val notLinked: Map<String, String>, val toolsReason: (LlvmTripleProfile) -> String? = ::z88dkReason) {
    val profile = LlvmTripleProfile.resolve(name)
}

private val notLinkedOnZ88dk: Map<String, String> =
    mapOf(
        "floats printing, conversion to and from strings, and random numbers" to "its values need 64-bit floats; llvm16's are 32 bits (see the 32-bit version)",
        "extsubs call C library functions with long, quad, uquad, float, string and pointer types" to "z88dk's math32 library has no cbrt"
    ) +
    programsWithWideAddresses.associateWith { "addresses wider than the 16-bit pointers of llvm16" }

private val notLinkedOnMos: Map<String, String> =
    programsWithWideAddresses.associateWith { "addresses wider than the 16-bit pointers of llvm16" } +
    programsWithFloats.associateWith { "floats are not supported yet on llvm16" } +
    mapOf("math atan2, direction, mul16_last_upper, sorting and lineclip" to "math.atan2 needs atan2f and floorf, which the llvm-mos SDK lacks") +
    listOf(
        "diskio writing, reading lines, seeking in and deleting a text file",
        "fileio copying between two open files, seeking and the end of the file"
    ).associateWith { "too large for the C64: the program overflows the RAM below the BASIC ROM by about 20 KB" }

private val notLinkedOnCoco: Map<String, String> =
    programsWithWideAddresses.associateWith { "addresses wider than the 16-bit pointers of llvm16" } +
    programsWithFloats.associateWith { "floats are not supported yet on llvm16" } +
    mapOf("math atan2, direction, mul16_last_upper, sorting and lineclip" to "math.atan2 needs atan2f and floorf, which picolibc for DECB lacks")

private val linkOnlyProfiles = listOf(
    LinkOnlyProfile("z80-trs80", notLinkedOnZ88dk),
    LinkOnlyProfile("z80-trs80-cmd", notLinkedOnZ88dk),
    LinkOnlyProfile("z80-trs80-m3-trsdos", notLinkedOnZ88dk),
    LinkOnlyProfile("z80-trs80-m4", notLinkedOnZ88dk),
    LinkOnlyProfile("z80-cpm", notLinkedOnZ88dk),
    LinkOnlyProfile("z80-zx", notLinkedOnZ88dk),
    LinkOnlyProfile("z80-c128", notLinkedOnZ88dk),
    LinkOnlyProfile("mos-c64", notLinkedOnMos) { profile -> noProfileToolsReason(profile, mapOf("LLVM_MOS" to "the llvm-mos SDK directory"), false) },
    LinkOnlyProfile("mc6809-coco", notLinkedOnCoco) { profile -> noProfileToolsReason(profile, mapOf("LLVM_MC6809" to "the llvm-mc6809 directory"), false) }
)

// the 64-bit programs that don't use the constants of the llvm64 library, so they also run on the virtual machine
private val quadProgramsForTheVm = listOf(
    "quad and uquad arithmetic, bitwise logic and shifts",
    "64-bit literals and constant folding",
    "quad and uquad conversions",
    "quad and uquad arrays, structs and memory",
    "pointer element updates and offsets beyond 64 KiB",
    "lsb, msb, lsw and msw of quads and addresses, and signed offsets to addresses",
    "arithmetic on the elements of a pointer to untyped pointers",
    "pushq, popq, pushp, popp, pokep and peekp, and defer with quad, long and pointer return values",
    "quad and uquad loop variables over quad and uquad arrays",
    "never written quad and uquad variables become constants of their own type"
)

/** Complete programs that exit with 0, or with the number of the first check that fails. @shared inputs can't be constant folded. */
private val programs = mapOf(
    "the address of an indexed pointer field, with a variable, constant, long and negative index" to $$"""
main {
    struct Buf {
        ^^ubyte data
        ^^uword words
    }

    ubyte[] storage = [10, 11, 12, 13, 14, 15, 16, 17]
    uword[] @nosplit wstorage = [1000, 1001, 1002, 1003, 1004]
    ubyte[16] space

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ^^Buf b = &space
        b.data = &storage
        b.words = &wstorage
        long @shared from = 3
        ubyte @shared i = 3
        word @shared w = -1
        ^^ubyte direct = b.data
        ^^ubyte p = &b.data[from]
        if p^^ != 13 or &direct[from] != p or b.data + from != p
            return 1
        p = &b.data[2]
        if p^^ != 12
            return 2
        ^^uword q = &b.words[i]
        if q^^ != 1003
            return 3
        q = &b.words[2]
        if q^^ != 1002
            return 4
        b.words = &wstorage[2]
        q = &b.words[w]
        if q^^ != 1001
            return 5
        return 0
    }
}""",
    "multi-value returns with a call in the first value or a float value, and repeat counts above 65536" to $$"""
%import floats
main {
    sub start() {
        sys.exit(check())
    }

    sub pair() -> uword, ubyte {
        return 100, 99
    }

    sub first() -> uword {
        uword r
        ubyte t
        r, t = pair()
        return r + 1
    }

    sub outer() -> uword, ubyte {
        return first(), 7
    }

    sub binary(ubyte depth) -> uword, ubyte {
        if depth == 0
            return 1, 2
        return inner(depth), 7
    }

    sub inner(ubyte depth) -> uword {
        uword r
        ubyte t
        r, t = binary(depth - 1)
        return r + 10
    }

    sub withfloat(ubyte x) -> bool, float {
        if x == 0
            return false, 0.0
        return true, 1.5
    }

    sub check() -> ubyte {
        uword a
        ubyte b
        a, b = outer()
        if a != 101 or b != 7
            return 1
        a, b = binary(3)
        if a != 31 or b != 7
            return 2
        bool ok
        float f
        ok, f = withfloat(1)
        if not ok or f != 1.5
            return 3
        ok, f = withfloat(0)
        if ok or f != 0.0
            return 4
        long count = 0
        repeat 70000
            count++
        if count != 70000
            return 5
        return 0
    }
}""",
    "struct pointer field indexes beyond 64 KiB and negative ones" to $$"""
main {
    struct Buf {
        ^^uword data
        long len
    }

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ^^Buf b = memory("buf", sizeof(Buf), 0)
        b.data = memory("data", 200000, 0)
        ^^uword d = b.data
        long @shared i = 70000
        word @shared w = -1
        d[70000 - 32768] = 0
        b.data[i] = 4242
        b.data[70001] = 4343
        if d[70000] != 4242 or b.data[i] != 4242
            return 1
        if d[70001] != 4343 or b.data[70001] != 4343
            return 2
        if d[70000 - 32768] != 0
            return 3
        d[1] = 0
        b.data += 2
        b.data[w] = 77
        if d[1] != 77
            return 4
        d[1] = 55
        if b.data[w] != 55
            return 5
        return 0
    }
}""",
    "sys.ticks moves on during sys.wait, or is 0 without a clock" to """
main {
    sub start() {
        uword t0 = sys.ticks()
        sys.wait(6)
        uword elapsed = sys.ticks() - t0
        if elapsed == 0 or (elapsed >= 4 and elapsed <= 120)
            sys.exit(0)
        sys.exit(1)
    }
}""",
    "arithmetic expressions" to $$"""
main {
    ubyte @shared ub1 = 200
    ubyte @shared ub2 = 100
    byte @shared b1 = -100
    uword @shared uw1 = 60000
    word @shared w1 = -1234
    long @shared l1 = 100000
    long @shared l2 = -3

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ubyte ub = ub1 + ub2
        if ub != 44
            return 1
        byte b = b1 - 100
        if b != 56
            return 2
        uword uw = uw1 + 6000
        if uw != 464
            return 3
        word w = w1 * 3
        if w != -3702
            return 4
        long l = l1 * l2
        if l != -300000
            return 5
        if l1 / 7 != 14285 or l1 % 7 != 5
            return 6
        if w1 / 10 != -123 or uw1 / 1000 != 60
            return 7
        if (ub1 as uword) * 4 != 800
            return 8
        if ub1 >> 3 != 25 or uw1 << 2 != 43392 or b1 >> 2 != -25
            return 9
        if (ub1 & $0f) | $30 != $38 or ub1 ^ $ff != 55 or ~ub2 != 155
            return 10
        if -w1 != 1234 or abs(w1) != 1234
            return 11
        if l2 * l2 * l2 != -27
            return 12
        if sqrt(uw1) != 244
            return 13
        if min(ub1, ub2) != 100 or max(w1, 5) != 5 or clamp(w1, -100, 100) != -100
            return 14
        if msb(uw1) != $ea or lsb(uw1) != $60 or mkword($12, $34) != $1234
            return 15
        if sgn(w1) != -1 or sgn(l1) != 1
            return 16
        return 0
    }
}""",
    "pointers to memory-mapped variables use the same storage as the variables" to $$"""
main {
    &ubyte[4] regs = $0400
    &uword wreg = $0410
    ^^ubyte @shared globalPointer = &&regs

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        regs[1] = 5
        regs[3] = 7
        wreg = $1234
        ^^ubyte p = &&regs
        if p[1] != 5
            return 1
        ^^ubyte @shared q
        q = &&regs[3]
        if q^^ != 7
            return 2
        if globalPointer[1] != 5
            return 3
        ^^uword @shared wp = &&wreg
        if wp^^ != $1234
            return 4
        p[2] = 9
        if regs[2] != 9
            return 5
        return 0
    }
}""",
    $$"32-bit literals above $7fff_ffff keep their written value as a uquad, quad or pointer, also in comparisons and regrouped constants" to $$"""
main {
    uquad @shared globalQuad = $9000_0000

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        uquad @shared q = $ffff_ffff
        quad @shared sq = $8000_0000
        long @shared l = $ffff_ffff
        uquad @shared q2
        q2 = 4294967295
        pointer @shared p = $9000_0000
        if q != 4294967295 or (q >> 31) != 1
            return 1
        if sq <= 0
            return 2
        if l != -1 or l != $ffff_ffff
            return 3
        if q2 != q
            return 4
        if (globalQuad >> 28) != 9 or globalQuad != $9000_0000
            return 5
        if q + 1 != $1_0000_0000
            return 6
        if (globalQuad | $ffff_ffff) != $ffff_ffff or (q & $8000_0000) != $8000_0000
            return 7
        if p != $9000_0000
            return 8
        uquad @shared one = 1
        quad @shared signedOne = 1
        if one + 70000 != 70001 or 70000 + one != 70001 or one * 70000 < 5
            return 9
        if one - 1 + $9000_0000 != $9000_0000 or one + $ffff_ffff != $1_0000_0000 or $ffff_ffff - one != $ffff_fffe
            return 10
        if one + 2147483647 + 2147483647 != 4294967295 or one * 65536 * 65536 != $1_0000_0000
            return 11
        if signedOne - 5 - 2147483647 != -2147483651 or (one + 2147483647) + (one + 2147483647) != 4294967296
            return 12
        return 0
    }
}""",
    "if/else, when and loops" to """
main {
    ubyte @shared count = 10
    word @shared signedstart = -5

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        uword sum = 0
        ubyte i
        for i in 1 to count {
            sum += i
        }
        if sum != 55
            return 1
        sum = 0
        for i in count downto 1 step -3 {
            sum += i
        }
        if sum != 22
            return 2
        word ws = 0
        word wi
        for wi in signedstart to 5 step 2 {
            ws += wi
        }
        if ws != 0
            return 3
        ubyte n = 0
        while n < count {
            n++
            if n == 7
                break
        }
        if n != 7
            return 4
        ubyte odds = 0
        n = 0
        do {
            n++
            if n % 2 == 0
                continue
            odds++
        } until n >= count
        if odds != 5
            return 5
        ubyte reps = 0
        repeat count {
            reps++
        }
        if reps != 10
            return 6
        if classify(-5) != 1 or classify(0) != 2 or classify(9) != 3
            return 7
        if weekday(3) != 30 or weekday(6) != 99 or weekday(1) != 10
            return 8
        n = 0
again:
        n++
        if n < 5
            goto again
        if n != 5
            return 9
        return 0
    }

    sub classify(byte value) -> ubyte {
        if value < 0
            return 1
        else if value == 0
            return 2
        else
            return 3
    }

    sub weekday(ubyte day) -> ubyte {
        when day {
            1 -> return 10
            2, 3 -> return day * 10
            4 to 5 -> return 50
            else -> return 99
        }
    }
}""",
    "subroutines with parameters and return values" to """
%option enable_floats

main {
    ubyte @shared seven = 7
    ubyte counter

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        if add3(1, 2, seven) != 10
            return 1
        if scale(-300, 4) != -1200
            return 2
        ubyte q, r
        q, r = divide(100, seven)
        if q != 14 or r != 2
            return 3
        if fib(15) != 610
            return 4
        if not isodd(seven) or isodd(8)
            return 5
        if twice(2.25) != 4.5
            return 6
        if longsum(100000, 200000) != 300000
            return 7
        repeat 5 {
            bump()
        }
        if counter != 5
            return 8
        return 0
    }

    sub bump() {
        counter++
    }

    sub add3(ubyte a, ubyte b, ubyte c) -> ubyte {
        return a + b + c
    }

    sub scale(word value, byte factor) -> word {
        return value * factor
    }

    sub divide(ubyte dividend, ubyte divisor) -> ubyte, ubyte {
        return dividend / divisor, dividend % divisor
    }

    sub fib(ubyte n) -> uword {
        uword a = 0
        uword b = 1
        repeat n {
            uword t = a + b
            a = b
            b = t
        }
        return a
    }

    sub isodd(ubyte value) -> bool {
        return value & 1 == 1
    }

    sub twice(float value) -> float {
        return value * 2.0
    }

    sub longsum(long a, long b) -> long {
        return a + b
    }
}""",
    "arrays" to """
%option enable_floats

main {
    ubyte @shared idx = 2
    ubyte[] bytes = [10, 20, 30, 40, 50]
    uword[] words = [1000, 2000, 3000, 4000]
    long[] longs = [-1, 100000, 7]
    float[] floats = [1.5, 2.5, 3.5]
    bool[] flags = [true, false, true]
    str[] names = ["alpha", "beta", "gamma"]
    ubyte[8] buffer

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        if bytes[idx] != 30 or bytes[4] != 50
            return 1
        if words[idx] != 3000 or words[idx+1] != 4000
            return 2
        if longs[idx-1] != 100000 or floats[idx] != 3.5
            return 3
        if flags[idx-1] or not flags[idx]
            return 4
        bytes[idx] = 99
        words[idx] += 5
        if bytes[2] != 99 or words[2] != 3005
            return 5
        uword total = 0
        ubyte b
        for b in bytes {
            total += b
        }
        if total != 219
            return 6
        if 40 not in bytes or 41 in bytes
            return 7
        if 4000 not in words or 100000 not in longs or 2.5 not in floats
            return 8
        ubyte i
        for i in 0 to len(buffer)-1 {
            buffer[i] = i * 3
        }
        if buffer[7] != 21
            return 9
        ^^ubyte name = names[idx]
        if name[1] != 'a' or name[4] != 'a' or name[5] != 0
            return 10
        return 0
    }
}""",
    "strings" to """
main {
    str hello = "hello"
    str other = "help!"
    str buffer = "?????????"

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        if hello == other or hello >= other or not (hello < other)
            return 1
        if 'l' not in hello or 'z' in hello
            return 2
        if hello[1] != 'e'
            return 3
        ubyte i
        for i in 0 to 5 {
            buffer[i] = hello[i]
        }
        if buffer != hello or buffer[6] != '?'
            return 4
        ubyte vowels = 0
        ubyte char
        for char in hello {
            if char in "aeiou"
                vowels++
        }
        if vowels != 2
            return 5
        hello[0] = 'j'
        if hello != "jello"
            return 6
        return 0
    }
}""",
    "typed pointers and structs" to """
main {
    ubyte[10] data
    uword[4] words = [100, 200, 300, 400]

    struct Node {
        ubyte kind
        uword value
        ^^Node next
    }

    ^^Node first
    ^^Node second

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ^^ubyte p = &data
        ubyte i
        for i in 0 to 9 {
            p^^ = i * 2
            p++
        }
        if data[9] != 18 or data[3] != 6
            return 1
        ^^uword wp = &words
        wp += 2
        if wp^^ != 300
            return 2
        wp[1] = 999
        if words[3] != 999
            return 3
        first = ^^Node: [1, 1111, 0]
        second = ^^Node: [2, 2222, 0]
        first.next = second
        if first.next.value != 2222 or first.next.kind != 2
            return 4
        second.value += 3
        uword total = 0
        ^^Node n = first
        while n != 0 {
            total += n.value
            n = n.next
        }
        if total != 3336
            return 5
        return 0
    }
}""",
    "global initializers, defer and builtins" to $$"""
main {
    ubyte @shared five = 5
    uword @shared computed = five * 100 + 3
    long @shared biglong = $12345678
    ^^ubyte slab = memory("scratch", 16, 0)
    ubyte deferflag

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ; no widening in Prog8: the ubyte expression wraps around before it is assigned
        if computed != 247
            return 1
        ubyte a = 1
        ubyte b = 2
        swap(a, b)
        if a != 2 or b != 1
            return 2
        if msw(biglong) != $1234 or lsw(biglong) != $5678
            return 3
        uword w = $abcd
        setlsb(w, $11)
        setmsb(w, $22)
        if w != $2211
            return 4
        poke(slab, 42)
        pokew(slab + 2, $beef)
        if peek(slab) != 42 or peekw(slab + 2) != $beef
            return 5
        ubyte carrybits = %10000001
        sys.clear_carry()
        rol(carrybits)
        rol(carrybits)
        if carrybits != %00000101
            return 6
        if defertest() != 1 or deferflag != 2
            return 7
        return 0
    }

    sub defertest() -> ubyte {
        deferflag = 1
        defer deferflag = 2
        return deferflag
    }
}""",
    "untyped pointers" to """
main {
    ubyte[16] buffer
    uword @shared wordoffset = 12
    long @shared longoffset = 13
    word @shared negativeoffset = -5
    str message = "hello"
    pointer[3] ptrs = [&buffer, 0, 0]
    pointer slab = memory("ptrslab", 32, 0)

    struct Node {
        ubyte kind
        uword value
        pointer data
        ^^Node next
    }

    ^^Node first
    ^^Node second

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        pointer p = &buffer
        @(p) = 11
        p[1] = 22
        p += 2
        @(p) = 33
        if buffer[0] != 11 or buffer[1] != 22 or buffer[2] != 33
            return 1
        pointer q = p + 5
        if q - p != 5 or p == 0 or not (q > p)
            return 2
        poke(slab, 7)
        pokew(slab + 4, 1234)
        if peek(slab) != 7 or peekw(slab + 4) != 1234
            return 3
        pointer m = message
        if m[4] != 'o'
            return 4
        first = ^^Node: [1, 1111, 0, 0]
        second = ^^Node: [2, 2222, 0, 0]
        first.next = second
        pointer anynode = first.next
        ^^Node back = anynode
        if back.value != 2222
            return 5
        anynode = first
        back = anynode
        if back.kind != 1
            return 6
        first.data = second
        ^^Node fromdata = first.data
        if fromdata.value != 2222
            return 7
        if kindof(anynode) != 1 or kindof(first.data) != 2
            return 8
        ^^Node viareturn = untyped(second)
        if viareturn.value != 2222
            return 9
        if ptrs[0] != &buffer or ptrs[1] != 0
            return 10
        ptrs[1] = ptrs[0] + 1
        ptrs[2] = second
        if @(ptrs[1]) != 22
            return 11
        ^^Node fromarray = ptrs[2]
        if fromarray.value != 2222
            return 12
        pointer routine = &answer
        if call(routine) != 4242
            return 13
        buffer[12] = 120
        buffer[13] = 130
        buffer[7] = 70
        if @(p + wordoffset - 2) != 120 or @(&buffer + longoffset) != 130
            return 14
        q = p + wordoffset
        q += negativeoffset
        if @(q - 2) != 70
            return 15
        return 0
    }

    sub kindof(^^Node node) -> ubyte {
        return node.kind
    }

    sub untyped(pointer address) -> pointer {
        return address
    }

    sub answer() -> uword {
        return 4242
    }
}""",
    "jumps into other subroutines" to """
main {
    ubyte @shared counter

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ; return f() of a subroutine f without parameters becomes a jump to f
        if pick(true) != 11 or pick(false) != 22
            return 1
        if widened() != 22
            return 2
        bump()
        if counter != 11
            return 3
        return 0
    }

    sub pick(bool first) -> ubyte {
        if first
            return eleven()
        return twentytwo()
    }

    sub eleven() -> ubyte {
        return 11
    }

    sub twentytwo() -> ubyte {
        return 22
    }

    sub widened() -> uword {
        return twentytwo()
    }

    sub bump() {
        counter += 10
        goto increment
    }

    sub increment() {
        counter++
    }
}""",
    "short-circuit conditions and the cx16 virtual registers" to $$"""
main {
    ubyte @shared upper = 'A'
    ubyte @shared lower = 'q'
    ubyte @shared zero = 0

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        if islower(upper) or not islower(lower)
            return 1
        if not isedge(zero) or isedge(upper)
            return 2
        cx16.r0 = 1234
        cx16.r1L = 5
        cx16.r1H = 6
        if cx16.r0 != 1234 or cx16.r1 != $0605 or cx16.r0r1sl != $060504d2
            return 3
        return 0
    }

    sub islower(ubyte char) -> bool {
        return char >= 'a' and char <= 'z'
    }

    sub isedge(ubyte char) -> bool {
        return char == 0 or char >= 250
    }
}""",
    "64-bit quad and uquad integers" to $$"""
%option enable_floats

main {
    quad @shared qmax = sys.MAX_QUAD
    quad @shared qmin = sys.MIN_QUAD
    uquad @shared umax = sys.MAX_UQUAD
    quad @shared qzero = 0
    uquad @shared uzero = 0
    quad @shared qminus1 = -1
    quad @shared q5e9 = 5000000000
    quad @shared qneg = -7000000000
    uquad @shared ucross = $1_0000_0001
    uquad @shared pattern = $ffff_ffff_ffff_fff6
    quad @shared qseven = 7
    uquad @shared useven = 7
    ubyte @shared n40 = 40
    uquad @shared ubelow = $7fff_ffff_0000_0005
    uquad @shared uabove = $8000_0000_0000_0005
    byte @shared bm5 = -5
    ubyte @shared ub200 = 200
    word @shared wm300 = -300
    uword @shared uw65535 = 65535
    long @shared lmin = -2147483648
    uquad @shared mixed = $1234_5678_8765_4321
    uquad @shared ubig = $8000_0000_0000_0800
    float @shared fneg = -123456789012.75
    float @shared fbig = 1.0e19
    quad[] @shared qarr = [-1, 5000000000, -9223372036854775808, 1234567890123456789]
    ubyte @shared idx = 2
    quad @shared needle = $2_2a05_f200
    ubyte[16] buffer
    quad @shared beyond53 = 9007199254740993
    uquad @shared highlow = $ffff_ffff_0000_0001

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        quad q = qmax + 1
        uquad u = umax + 1
        if q != sys.MIN_QUAD or qmin - 1 != sys.MAX_QUAD or -qmin != sys.MIN_QUAD or u != 0 or uzero - 1 != sys.MAX_UQUAD
            return 1
        if ucross * ucross != ($2_0000_0001 as uquad) or q5e9 * qneg != 1893488147419103232
            return 2
        if (pattern as quad) / qseven != -1 or (pattern as quad) % qseven != -3
            return 3
        if pattern / useven != ($2492_4924_9249_2490 as uquad) or pattern % useven != 6
            return 4
        if q5e9 / qzero != sys.MAX_QUAD or qneg / qzero != sys.MAX_QUAD or qneg % qzero != 0
            return 5
        if umax / uzero != sys.MAX_UQUAD or umax % uzero != 0 or qmin / qminus1 != sys.MIN_QUAD or qmin % qminus1 != 0
            return 6
        if qminus1 << n40 != -1099511627776 or umax << n40 != ($ffff_ff00_0000_0000 as uquad)
            return 7
        if qmin >> n40 != -8388608 or (qmin as uquad) >> n40 != ($80_0000 as uquad) or umax >> n40 != ($ff_ffff as uquad)
            return 8
        if uabove <= ubelow or (uabove as quad) >= (ubelow as quad) or uabove == ubelow or (uabove as long) != (ubelow as long)
            return 9
        q = bm5
        u = ub200
        if q != -5 or q + wm300 != -305 or (bm5 as uquad) != $ffff_ffff_ffff_fffb or u + uw65535 != (65735 as uquad) or (uw65535 as quad) != 65535
            return 10
        q = lmin
        if q != -2147483648 or (lmin as uquad) != $ffff_ffff_8000_0000
            return 11
        if (mixed as long) != -2023406815 or (mixed as word) != $4321 or (mixed as ubyte) != $21
            return 12
        float f = ubig as float
        if sizeof(f) == 8 {
            if f != 9223372036854777856.0 or (f as uquad) != ubig
                return 13
        } else {
            ; a 32-bit float (llvm16) has 24 bits: ubig rounds to 2^63
            if f != 9223372036854775808.0 or (f as uquad) != $8000_0000_0000_0000
                return 13
        }
        if sizeof(f) == 8 {
            if (qneg as float) != -7000000000.0 or (fneg as quad) != -123456789012 or (fbig as uquad) != 10000000000000000000
                return 14
        } else {
            ; the nearest 32-bit floats of -123456789012.75 and 1.0e19
            if (qneg as float) != -7000000000.0 or (fneg as quad) != -123456790528 or (fbig as uquad) != 9999999980506447872
                return 14
        }
        if qarr[idx] != sys.MIN_QUAD or qarr[idx+1] != 1234567890123456789 or q5e9 not in qarr or needle in qarr
            return 15
        qarr[idx] = qneg
        if qarr[2] != -7000000000 or qneg not in qarr
            return 16
        if addq(q5e9, qneg) != -2000000000 or addq(qmax, 1) != sys.MIN_QUAD
            return 17
        q, u = two()
        if q != -14000000000 or u != $ffff_ffff_ffff_fffe
            return 18
        ; little-endian, like the arm64 host
        pokeq(&buffer, qneg)
        pokeq(&buffer + 8, umax - 1)
        if peekq(&buffer) != qneg or buffer[8] != $fe or buffer[15] != $ff
            return 19
        buffer[15] = $7f
        if peekq(&buffer + 8) != sys.MAX_QUAD - 1
            return 20
        if beyond53 % 10 != 3 or beyond53 - 9007199254740000 != 993 or (highlow as long) != 1 or highlow >> 32 != ($0_ffff_ffff as uquad)
            return 21
        return 0
    }

    sub addq(quad x, quad y) -> quad {
        return x + y
    }

    sub two() -> quad, uquad {
        return qneg * 2, umax - 1
    }
}""",
    "quad and uquad arithmetic, bitwise logic and shifts" to $$"""
main {
    quad @shared qmax = 9223372036854775807
    quad @shared qmin = -9223372036854775808
    uquad @shared umax = $ffff_ffff_ffff_ffff
    uquad @shared utop = $8000_0000_0000_0000
    quad @shared qzero = 0
    uquad @shared uzero = 0
    quad @shared qone = 1
    uquad @shared uone = 1
    quad @shared qminus1 = -1
    quad @shared q31 = $7fff_ffff
    quad @shared q32 = $0_ffff_ffff
    uquad @shared u32 = $0_ffff_ffff
    quad @shared big = 123456789012345
    quad @shared nbig = -98765432109876
    quad @shared q7e9 = 7000000001
    quad @shared qn7e9 = -7000000001
    quad @shared q1e9 = 1000000000
    quad @shared qn1e9 = -1000000000
    uquad @shared upat = $9234_5678_9abc_def1
    uquad @shared hi = $ffff_ffff_0000_0000
    uquad @shared magic = $1234_5678_9abc_def0
    uquad @shared nibbles = $0f0f_0f0f_0f0f_0f0f
    ; the same low 32 bits $8000_0001
    quad @shared qa = $1_8000_0001
    quad @shared qb = -6442450943
    quad @shared qc = $2_8000_0001
    ubyte @shared n33 = 33
    ubyte @shared n36 = 36

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        quad qpat = (upat as quad)
        if big + nbig != 24691356902469 or nbig - big != -222222221122221 or qzero - big != -123456789012345 or nbig + nbig != -197530864219752
            return 1
        if u32 + u32 != ($1_ffff_fffe as uquad) or hi + u32 != umax or hi - u32 != $ffff_fffe_0000_0001
            return 2
        if upat - magic != $8000_0000_0000_0001 or magic - upat != ($7fff_ffff_ffff_ffff as uquad)
            return 3
        if q1e9 * qn7e9 != -7000000001000000000 or qn1e9 * qn1e9 != 1000000000000000000 or nbig * -3 != 296296296329628
            return 4
        ; wraparound
        if qmax + qmax != -2 or qmin + qmin != 0 or qmin + qminus1 != qmax or qmax - qminus1 != qmin
            return 5
        if uzero - uone != umax or umax + umax != $ffff_ffff_ffff_fffe or umax * umax != 1 or hi * hi != 0
            return 6
        if qmax * qmax != 1 or qmin * qmin != 0 or qmin * qminus1 != qmin or q7e9 * q7e9 != -6340232207128654847
            return 7
        if u32 * u32 != $ffff_fffe_0000_0001 or upat * 3 != $b69d_0369_d036_9cd3 or magic * 16 != ($2345_6789_abcd_ef00 as uquad)
            return 8
        ; signed division truncates toward zero, the remainder has the sign of the dividend
        if qn7e9 / q1e9 != -7 or qn7e9 % q1e9 != -1 or q7e9 / qn1e9 != -7 or q7e9 % qn1e9 != 1 or qn7e9 / qn1e9 != 7 or qn7e9 % qn1e9 != -1
            return 9
        if nbig / 10000000000 != -9876 or nbig % 10000000000 != -5432109876 or big / -10000000000 != -12345 or big % -10000000000 != 6789012345
            return 10
        if umax / u32 != ($1_0000_0001 as uquad) or umax % u32 != 0
            return 11
        if upat / (u32 + uone) != ($0_9234_5678 as uquad) or upat % (u32 + uone) != ($0_9abc_def1 as uquad)
            return 12
        ; hi is -2^32 as a quad
        if hi / u32 != ($1_0000_0000 as uquad) or hi % u32 != 0 or (hi as quad) / q32 != -1 or (hi as quad) % q32 != -1
            return 13
        if hi / ($1_0000 as uquad) != ($ffff_ffff_0000 as uquad) or (hi as quad) / $1_0000 != -65536 or hi % 7 != 5 or (hi as quad) % 7 != -4
            return 14
        ; like the VM: dividing by 0 gives the largest value, and a remainder of 0
        if qmin / qzero != qmax or qzero / qzero != qmax or qmin % qzero != 0 or uone / uzero != umax or uzero / uzero != umax or utop % uzero != 0
            return 15
        if qmax / qminus1 != qmin + 1 or (qmin + 1) / qminus1 != qmax or qmin / -1 != qmin or qmin % -1 != 0 or qmin / qmax != -1 or qmin % qmax != -1
            return 16
        quad q = qmin
        q = -q
        if q != qmin or -nbig != 98765432109876 or -qmax != qmin + 1 or (-(q32 + qone) as uquad) != hi
            return 17
        if ~qzero != umax or ~uzero != umax or ~hi != u32 or ~big != -123456789012346 or ~qmin != qmax or ~magic != $edcb_a987_6543_210f
            return 18
        if magic & nibbles != ($0204_0608_0a0c_0e00 as uquad) or magic | nibbles != ($1f3f_5f7f_9fbf_dfff as uquad)
            return 19
        if magic ^ nibbles != ($1d3b_5977_95b3_d1ff as uquad) or magic ^ $ffff_ffff_0000_0000 != $edcb_a987_9abc_def0
            return 20
        if magic & $ffff_ffff_0000_0000 != ($1234_5678_0000_0000 as uquad) or magic | $ffff_ffff_0000_0000 != $ffff_ffff_9abc_def0
            return 21
        if qmin | qmax != umax or qmin & qmax != 0 or qpat ^ (magic as quad) != qmin + 1
            return 22
        if qpat & $0f0f_0f0f_0f0f_0f0f != $0204_0608_0a0c_0e01 or ((qpat | $0f0f_0f0f_0f0f_0f0f) as uquad) != $9f3f_5f7f_9fbf_dfff
            return 23

        ; compound assignments on a quad
        q = q32
        q += qone
        if q != $1_0000_0000
            return 24
        q -= 4294967297
        q *= nbig
        if q != 98765432109876
            return 25
        q /= -1000
        q %= 1000000
        if q != -432109
            return 26
        q = qpat
        q &= -4294967296
        q |= $0f0f_0f0f
        q ^= qminus1
        if q != $6dcb_a987_f0f0_f0f0
            return 27
        q = qpat
        q >>= n33
        q <<= 4
        if (q as uquad) != $ffff_fffc_91a2_b3c0
            return 28
        q >>= 2
        if (q as uquad) != $ffff_ffff_2468_acf0
            return 29

        ; compound assignments on a uquad
        uquad u = u32
        u += uone
        u -= ($1_0000_0001 as uquad)
        if u != umax
            return 30
        u *= u32
        if u != $ffff_ffff_0000_0001
            return 31
        u /= ($1_0000 as uquad)
        u %= 1000
        if u != 120
            return 32
        u = magic
        u &= hi
        u |= nibbles
        u ^= $ffff_ffff_ffff_ffff
        if u != $e0c0_a080_f0f0_f0f0
            return 33
        u = upat
        u <<= 4
        u >>= n33
        if u != ($11a2_b3c4 as uquad)
            return 34
        q = nbig
        q /= qzero
        u = upat
        u /= uzero
        if q != qmax or u != umax
            return 35
        q = qmin
        q %= qzero
        u = upat
        u %= uzero
        if q != 0 or u != 0
            return 36
        q = qmin
        q /= qminus1
        if q != qmin
            return 37

        ; ++ and -- carry across bit 31 of a quad and bit 32 of a uquad
        q = q31
        q++
        u = u32
        u++
        if q != $0_8000_0000 or u != ($1_0000_0000 as uquad)
            return 38
        q--
        u--
        u--
        if q != $7fff_ffff or u != ($0_ffff_fffe as uquad)
            return 39
        q = qmax
        q++
        u = uzero
        u--
        if q != qmin or u != umax
            return 40
        q--
        u++
        if q != qmax or u != 0
            return 41

        ; shifts by every count in a variable
        uquad up = 1
        uquad down
        ubyte n
        for n in 1 to 63 {
            up += up
            down = utop / up
            if uone << n != up or qminus1 << n != -(up as quad) or utop >> n != down or qmin >> n != -(down as quad)
                return 42
        }
        if up != utop
            return 43

        ; shifts by constant counts
        if upat << 1 != ($2468_acf1_3579_bde2 as uquad) or upat << 31 != ($4d5e_6f78_8000_0000 as uquad) or upat << 32 != $9abc_def1_0000_0000
            return 44
        if upat << 33 != ($3579_bde2_0000_0000 as uquad) or upat << 63 != utop
            return 45
        if upat >> 1 != ($491a_2b3c_4d5e_6f78 as uquad) or upat >> 31 != ($1_2468_acf1 as uquad) or upat >> 32 != ($0_9234_5678 as uquad)
            return 46
        if upat >> 33 != ($491a_2b3c as uquad) or upat >> 63 != 1
            return 47
        if ((qpat >> 1) as uquad) != $c91a_2b3c_4d5e_6f78 or ((qpat >> 31) as uquad) != $ffff_ffff_2468_acf1
            return 48
        if ((qpat >> 32) as uquad) != $ffff_ffff_9234_5678 or ((qpat >> 33) as uquad) != $ffff_ffff_c91a_2b3c or qpat >> 63 != -1
            return 49
        if q32 << 1 != 8589934590 or q32 << 31 != 9223372034707292160 or q32 << 32 != -4294967296 or q32 << 33 != -8589934592 or q32 << 63 != qmin
            return 50
        ; shifted left and back right: logical clears, arithmetic sign extends the upper bits
        if (upat << 32) >> 32 != ($0_9abc_def1 as uquad) or (((qpat << 32) >> 32) as uquad) != $ffff_ffff_9abc_def1 or (upat >> 32) << 32 != upat & hi
            return 51
        if (upat << n36) >> n36 != ($0abc_def1 as uquad) or (((qpat << n36) >> n36) as uquad) != $ffff_ffff_fabc_def1
            return 52

        ; comparisons of values that differ only above bit 31
        if qa == qc or qa >= qc or qc <= qa or qb >= qa or qa <= qb or qb == qa
            return 53
        if not (qa != qc and qa < qc and qc > qa and qb < qa and qa > qb and qb <= qa)
            return 54
        if (qb as uquad) <= (qa as uquad) or (qa as uquad) >= (qc as uquad) or (qc as uquad) > (qb as uquad)
            return 55
        if qa >= $2_8000_0001 or qb >= $0_8000_0001 or qc <= $1_8000_0001 or (qb as uquad) <= ($2_8000_0001 as uquad)
            return 56
        if umax <= u32 or u32 >= ($1_ffff_ffff as uquad) or umax == u32
            return 57
        return 0
    }
}""",
    "64-bit literals and constant folding" to $$"""
main {
    quad @shared q1 = 1
    uquad @shared u1 = 1
    uquad @shared uzero = 0
    quad @shared q1e6 = 1_000_000
    quad @shared q1e7 = 10_000_000
    quad @shared q1e10 = 10_000_000_000
    quad @shared q922337 = 922_337
    quad @shared q7 = 7
    quad @shared qmax = 9223372036854775807
    quad @shared qmin = -9223372036854775808
    quad @shared qabove = 9007199254740993
    quad @shared qbig = 100_000_000_000_003
    quad @shared qodd = -1_000_000_000_000_000_001
    uquad @shared uall = $ffff_ffff_ffff_ffff
    uquad @shared utop = $8000_0000_0000_0000
    uquad @shared ubase = 1234567890123456789
    uquad @shared ufff6 = $ffff_ffff_ffff_fff6
    uquad @shared u3 = 3
    uquad @shared u7 = 7
    uquad @shared ulow32 = $0000_0000_ffff_ffff
    uquad @shared upattern = $1234_5678_9abc_def0
    uquad @shared uhigh = $1234_5678_0000_0000
    ubyte @shared n8 = 8
    ubyte @shared n32 = 32
    ubyte @shared n40 = 40
    ubyte @shared n53 = 53
    ubyte @shared n62 = 62
    ubyte @shared n63 = 63
    ubyte @shared idx = 2

    const quad TEN_T = 10_000_000_000_000
    const quad PRODUCT = TEN_T * 922_337
    const quad ABOVE53 = 9007199254740993 + 2
    const quad BIT62 = (1 as quad) << 62
    const uquad TOPBIT = $8000_0000_0000_0000 >> 63
    const quad SIGNBITS = -9223372036854775808 >> 63
    const uquad HIGH32 = ~$0000_0000_ffff_ffff
    const quad MINQ = -(9223372036854775807) - 1
    const quad QDIV = -100_000_000_000_003 / 7
    const quad QREM = -100_000_000_000_003 % 7
    const quad QDIVN = 100_000_000_000_003 / -7
    const quad QREMN = 100_000_000_000_003 % -7
    const uquad UDIV = $ffff_ffff_ffff_fff6 / 3
    const uquad UREM = $ffff_ffff_ffff_fff6 % 7
    const quad WRAP = 9223372036854775807 + 1
    const uquad UWRAP = $ffff_ffff_ffff_ffff + 1
    const quad MULWRAP = 10_000_000_000 * 10_000_000_000
    const uquad ANDED = $1234_5678_9abc_def0 & $ffff_0000_ffff_0000
    const uquad ORED = $1234_5678_0000_0000 | $0_9abc_def0
    const uquad XORED = $ffff_ffff_ffff_ffff ^ $0123_4567_89ab_cdef
    const quad SAR8 = -1_000_000_000_000_000_001 >> 8

    quad[] @shared qtab = [PRODUCT, -TEN_T * 3, WRAP, (1 as quad) << 40, QDIV]
    uquad[] @shared utab = [$ffff_ffff_ffff_ffff / 3, HIGH32, TOPBIT, 12345678901234567891 % 1000]

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ; literals beyond 32 bits become quads, or uquads above the signed range, keeping all 64 bits
        quad q = 10_000_000_000_000
        if q != q1e6 * q1e7 or q >> n32 != 2328 or (q as long) != 1316134912
            return 1
        if q != $918_4e72_a000 or qmax != $7fff_ffff_ffff_ffff or 18446744073709551615 != $ffff_ffff_ffff_ffff
            return 2
        q = 9223372036854775807
        if q != ((q1 << n62) - 1) * 2 + 1 or q >> n32 != $7fff_ffff
            return 3
        uquad u = $8000_0000_0000_0000
        if u != u1 << n63 or u / 2 != ($4000_0000_0000_0000 as uquad) or u <= u1
            return 4
        u = $ffff_ffff_ffff_ffff
        if u != uzero - u1 or u != 18446744073709551615 or u % 10 != 5
            return 5
        q = -9223372036854775808
        if q != q1 << n63 or q >= q1 or -9223372036854775808 != -$8000_0000_0000_0000
            return 6
        q = $1_0000_0000
        if q != q1 << n32 or q != 4294967296 or $1_0000_0000 - 1 != $0_ffff_ffff
            return 7
        q = %1_0000000000_0000000000_0000000000_0000000000
        if q != q1 << n40 or q != $100_0000_0000 or q != 1099511627776
            return 8
        ; above 2^53 a Double can't hold every value anymore
        q = 9007199254740993
        if q != (q1 << n53) + 1 or q % 10 != 3 or 9007199254740993 == 9007199254740992
            return 9
        u = 12345678901234567891
        if u != ubase * 10 + 1 or u % 1000 != 891 or u != $ab54_a98c_eb1f_0ad3 or 18446744073709551615 % 10 != 5
            return 10

        ; each folded constant equals its hand-derived value and the same expression computed at runtime
        if PRODUCT != 9223370000000000000 or 10_000_000_000_000 * 922_337 != PRODUCT or q1e6 * q1e7 * q922337 != PRODUCT
            return 11
        if ABOVE53 != 9007199254740995 or qabove + 2 != ABOVE53
            return 12
        if BIT62 != 4611686018427387904 or q1 << n62 != BIT62
            return 13
        if TOPBIT != 1 or utop >> n63 != TOPBIT or SIGNBITS != -1 or qmin >> n63 != SIGNBITS
            return 14
        if HIGH32 != $ffff_ffff_0000_0000 or ~ulow32 != HIGH32
            return 15
        if MINQ != -9223372036854775808 or -qmax - 1 != MINQ
            return 16
        if QDIV != -14285714285714 or QREM != -5 or -qbig / q7 != QDIV or -qbig % q7 != QREM
            return 17
        if QDIVN != -14285714285714 or QREMN != 5 or qbig / -q7 != QDIVN or qbig % -q7 != QREMN
            return 18
        if UDIV != $5555_5555_5555_5552 or UREM != 6 or ufff6 / u3 != UDIV or ufff6 % u7 != UREM
            return 19
        if WRAP != -9223372036854775808 or UWRAP != 0 or qmax + 1 != WRAP or uall + 1 != UWRAP
            return 20
        if MULWRAP != 7766279631452241920 or q1e10 * q1e10 != MULWRAP
            return 21
        if ANDED != $1234_0000_9abc_0000 or upattern & $ffff_0000_ffff_0000 != ANDED
            return 22
        if ORED != $1234_5678_9abc_def0 or uhigh | ($0_9abc_def0 as uquad) != ORED
            return 23
        if XORED != $fedc_ba98_7654_3210 or uall ^ ($0123_4567_89ab_cdef as uquad) != XORED
            return 24
        if SAR8 != -3_906_250_000_000_001 or qodd >> n8 != SAR8
            return 25

        ; constants in array initializers, and constants compared with variables
        if qtab[0] != 9223370000000000000 or qtab[idx - 1] != -30_000_000_000_000 or qtab[idx] != WRAP
            return 26
        if qtab[idx + 1] != 1099511627776 or qtab[idx + 2] != -14285714285714
            return 27
        if utab[0] != ($5555_5555_5555_5555 as uquad) or utab[idx - 1] != HIGH32 or utab[idx] != 1 or utab[idx + 1] != 891
            return 28
        if PRODUCT <= qabove or not (qmin < SIGNBITS) or MINQ != qmin or HIGH32 >= uall or not (TOPBIT < utop)
            return 29
        return 0
    }
}""",
    "quad and uquad conversions" to $$"""
%option enable_floats

main {
    ubyte @shared ubmin = 0
    ubyte @shared ubmid = 128
    ubyte @shared ubmax = 255
    byte @shared bmin = -128
    byte @shared bmid = -1
    byte @shared bmax = 127
    uword @shared uwmin = 0
    uword @shared uwmid = 32768
    uword @shared uwmax = 65535
    word @shared wmin = -32768
    word @shared wmid = -2
    word @shared wmax = 32767
    long @shared lmin = -2147483648
    long @shared lmid = -1
    long @shared lmax = 2147483647
    quad @shared qzero = 0
    quad @shared qone = 1
    quad @shared qminus1 = -1
    quad @shared qminus2 = -2
    quad @shared qmin = -9223372036854775808
    quad @shared qmax = 9223372036854775807
    quad @shared mixed = $1234_5678_9abc_def0
    quad @shared qneg = -4886718345
    quad @shared two31 = $0_8000_0000
    quad @shared two32 = $1_0000_0000
    quad @shared two53 = 9007199254740992
    quad @shared two53plus1 = 9007199254740993
    quad @shared two53plus3 = 9007199254740995
    quad @shared negtwo53plus3 = -9007199254740995
    uquad @shared uzero = 0
    uquad @shared umax = $ffff_ffff_ffff_ffff
    uquad @shared utop = $8000_0000_0000_0000
    uquad @shared uhigh = $ffff_ffff_0000_0000
    uquad @shared upattern = $fedc_ba98_7654_3210
    uquad @shared two63plus1024 = $8000_0000_0000_0400
    uquad @shared two63plus1025 = $8000_0000_0000_0401
    uquad @shared two63plus2048 = $8000_0000_0000_0800
    float @shared fnegfrac = -123456789012.75
    float @shared fposfrac = 98765.99
    float @shared fminus1 = -1.0
    float @shared f1e18 = 1.0e18
    float @shared ftwo63 = 9223372036854775808.0
    float @shared f1e19 = 1.0e19
    float @shared fbelow2pow64 = 18446744073709549568.0
    float @shared f1e20 = 1.0e20
    bool @shared btrue = true

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ; implicit widening by assignment: unsigned sources zero extend, signed sources sign extend
        quad qa = ubmin
        quad qb = ubmid
        quad qc = ubmax
        quad qd = uwmin
        quad qe = uwmid
        quad qf = uwmax
        if qa != 0 or qb != 128 or qc != 255 or qd != 0 or qe != 32768 or qf != 65535
            return 1
        qa = bmin
        qb = bmid
        qc = bmax
        qd = wmin
        qe = wmid
        qf = wmax
        if qa != -128 or qb != -1 or qc != 127 or qd != -32768 or qe != -2 or qf != 32767
            return 2
        qa = lmin
        qb = lmid
        qc = lmax
        if qa != -2147483648 or qb != -1 or qc != 2147483647
            return 3
        uquad ua = ubmid
        uquad ub = ubmax
        uquad uc = uwmid
        uquad ud = uwmax
        if ua != 128 or ub != 255 or uc != 32768 or ud != 65535
            return 4

        ; implicit widening of the other operand of a binary operation
        if qzero + ubmax != 255 or ubmid - qone != 127 or qminus1 * uwmax != -65535 or uwmid + qzero != 32768
            return 5
        if qzero + bmin != -128 or bmid * qone != -1 or qzero - bmax != -127 or wmin + qzero != -32768 or qone + wmid != -1 or wmax - qone != 32766
            return 6
        if lmin + qzero != -2147483648 or qminus1 * lmid != 1 or lmax + qone != $0_8000_0000
            return 7
        if (utop | ubmax) != $8000_0000_0000_00ff or (utop | uwmid) != $8000_0000_0000_8000 or (umax & uwmax) != 65535 or uzero + ubmid != 128
            return 8
        if qminus1 != bmid or qminus1 != lmid or qminus1 == ubmax or qminus1 == uwmax or umax == uwmax or bmin >= qzero or wmin > qminus1
            return 9
        quad acc = qzero
        acc += bmin
        acc -= ubmax
        acc += wmin
        acc -= uwmax
        acc += lmax
        uquad uacc = uzero
        uacc += ubmax
        uacc -= uwmax
        if acc != 2147384961 or uacc != $ffff_ffff_ffff_0100
            return 10

        ; implicit widening of arguments and return values
        if not argq(ubmax, 255) or not argq(bmin, -128) or not argq(uwmid, 32768) or not argq(wmid, -2) or not argq(lmin, -2147483648) or not argq(lmax, 2147483647)
            return 11
        if not argu(ubmid, 128) or not argu(uwmax, 65535) or not argu(ubmin, 0)
            return 12
        if retq(1) != 255 or retq(2) != -1 or retq(3) != 65535 or retq(4) != -32768 or retq(5) != -1 or retq(6) != 2147483647
            return 13
        if retu(true) != 128 or retu(false) != 32768
            return 14

        ; explicit widening casts: signed sources sign extend, also to uquad
        if (bmin as uquad) != $ffff_ffff_ffff_ff80 or (bmid as uquad) != $ffff_ffff_ffff_ffff or (bmax as uquad) != 127
            return 15
        if (wmin as uquad) != $ffff_ffff_ffff_8000 or (wmid as uquad) != $ffff_ffff_ffff_fffe or (wmax as uquad) != 32767
            return 16
        if (lmin as uquad) != $ffff_ffff_8000_0000 or (lmid as uquad) != $ffff_ffff_ffff_ffff or (lmax as uquad) != ($7fff_ffff as uquad)
            return 17
        if (ubmax as quad) != 255 or (uwmax as quad) != 65535 or (ubmid as uquad) != 128 or (uwmid as uquad) != 32768
            return 18
        if (bmin as quad) != -128 or (wmid as quad) != -2 or (lmin as quad) != -2147483648
            return 19

        ; truncation keeps the low bits: $9abc_def0, $def0 and $f0 as signed numbers
        if (mixed as long) != -1698898192 or (mixed as word) != -8464 or (mixed as uword) != $def0 or (mixed as byte) != -16 or (mixed as ubyte) != $f0
            return 20
        ; qneg is $ffff_fffe_dcba_9877
        if (qneg as long) != -591751049 or (qneg as word) != -26505 or (qneg as uword) != $9877 or (qneg as byte) != $77 or (qneg as ubyte) != $77
            return 21
        if (qminus2 as long) != -2 or (qminus2 as word) != -2 or (qminus2 as uword) != 65534 or (qminus2 as byte) != -2 or (qminus2 as ubyte) != 254
            return 22
        if (upattern as long) != $7654_3210 or (upattern as word) != $3210 or (upattern as uword) != $3210 or (upattern as byte) != $10 or (upattern as ubyte) != $10
            return 23
        if (umax as long) != -1 or (umax as word) != -1 or (umax as uword) != 65535 or (umax as byte) != -1 or (umax as ubyte) != 255
            return 24
        if (two31 as long) != -2147483648 or (two31 as word) != 0 or (two32 as long) != 0 or (two32 as ubyte) != 0
            return 25
        if ((mixed as word) as uquad) != $ffff_ffff_ffff_def0 or ((mixed as uword) as quad) != $def0 or ((qneg as long) as uquad) != $ffff_ffff_dcba_9877
            return 26

        ; quad <-> uquad keeps all 64 bits
        if (qminus1 as uquad) != $ffff_ffff_ffff_ffff or (utop as quad) != -9223372036854775808 or (qmin as uquad) != utop or (umax as quad) != -1
            return 27
        if (umax as quad) >= qzero or (utop as quad) >= qzero or (qminus1 as uquad) < (qmax as uquad) or ((mixed as uquad) as quad) != mixed
            return 28

        ; integer to float rounds to nearest, ties to even, beyond 2^53
        if (two53 as float) != 9007199254740992.0 or (two53plus1 as float) != 9007199254740992.0 or (two53plus3 as float) != 9007199254740996.0 or (negtwo53plus3 as float) != -9007199254740996.0
            return 29
        if (qmin as float) != -9223372036854775808.0 or (qmax as float) != 9223372036854775808.0 or (qneg as float) != -4886718345.0
            return 30
        if (two63plus2048 as float) != 9223372036854777856.0 or (two63plus1024 as float) != 9223372036854775808.0 or (two63plus1025 as float) != 9223372036854777856.0 or (umax as float) != 18446744073709551616.0
            return 31
        float f = two53plus3
        if f != 9007199254740996.0 or fminus1 * umax != -18446744073709551616.0 or fminus1 + two53plus1 != 9007199254740991.0
            return 32

        ; float to integer truncates toward zero
        if sizeof(f) == 8 {
            if (fnegfrac as quad) != -123456789012 or (fposfrac as quad) != 98765 or (fposfrac as uquad) != (98765 as uquad)
                return 33
            if (f1e18 as quad) != 1000000000000000000 or ((-f1e18) as quad) != -1000000000000000000
                return 34
            if (ftwo63 as uquad) != utop or (f1e19 as uquad) != 10000000000000000000 or (fbelow2pow64 as uquad) != $ffff_ffff_ffff_f800
                return 35
        } else {
            ; the nearest 32-bit floats; 18446744073709549568.0 rounds up to 2^64, which saturates
            if (fnegfrac as quad) != -123456790528 or (fposfrac as quad) != 98765 or (fposfrac as uquad) != (98765 as uquad)
                return 33
            if (f1e18 as quad) != 999999984306749440 or ((-f1e18) as quad) != -999999984306749440
                return 34
            if (ftwo63 as uquad) != utop or (f1e19 as uquad) != 9999999980506447872 or (fbelow2pow64 as uquad) != umax
                return 35
        }
        ; out of range: quad saturates, a negative float wraps to uquad like a signed conversion, NaN gives 0
        float fnan = sqrt(fminus1)
        if (f1e19 as quad) != 9223372036854775807 or ((-f1e19) as quad) != -9223372036854775808
            return 36
        if (fminus1 as uquad) != umax or (f1e20 as uquad) != umax
            return 37
        ; z88dk's math32 (llvm16 on the z80) compares a NaN as equal to itself, so it converts it as a large number
        if sizeof(f) == 8 and ((fnan as quad) != 0 or (fnan as uquad) != 0)
            return 37

        ; bool conversions test all 64 bits
        if (qzero as bool) or not (qone as bool) or not (two32 as bool) or not (qmin as bool) or not (utop as bool) or not (uhigh as bool) or (uzero as bool)
            return 38
        if (btrue as quad) != 1 or (btrue as uquad) != 1 or ((not btrue) as quad) != 0
            return 39
        return 0
    }

    sub argq(quad value, quad expected) -> bool {
        return value == expected
    }

    sub argu(uquad value, uquad expected) -> bool {
        return value == expected
    }

    sub retq(ubyte which) -> quad {
        when which {
            1 -> return ubmax
            2 -> return bmid
            3 -> return uwmax
            4 -> return wmin
            5 -> return lmid
            else -> return lmax
        }
    }

    sub retu(bool small) -> uquad {
        if small
            return ubmid
        return uwmid
    }
}""",
    "quad and uquad arrays, structs and memory" to $$"""
main {
    struct Item {
        ubyte tag
        quad q
        uquad u
        quad[2] hist
    }

    quad[] @shared qvals = [-9223372036854775808, -1, 9007199254740993, 5000000000, -9007199254740995, 9223372036854775807]
    uquad[] @shared uvals = [$ffff_ffff_ffff_ffff, $1_0000_0005, $8000_0000_0000_0001, 7]
    quad[5] @shared qzero
    uquad[3] @shared uzero
    quad[10] @shared qops = [$0_ffff_ffff, -5000000000, 5000000000, -9000000000000000001, -10000000007,
                             $1234_5678_9abc_def0, 1, -1, 3, -9223372036854775808]
    uquad[10] @shared uops = [$1_0000_0000, $ffff_ffff_ffff_ffff, $ffff_ffff_ffff_fffe, $0_ffff_ffff, $0123_4567_89ab_cdef,
                              $ffff_ffff_ffff_ffff, $0123_4567_89ab_cdef, $8000_0000_0000_0000, $8000_0000_0000_0000, $0_ffff_ffff]
    ubyte @shared i0 = 0
    ubyte @shared i1 = 1
    ubyte @shared i3 = 3
    ubyte @shared i5 = 5
    ubyte @shared i7 = 7
    ubyte @shared i9 = 9
    quad @shared q5e9 = 5000000000
    quad @shared low32 = $2a05_f200
    quad @shared qnull = 0
    uquad @shared ulow = 5
    ubyte[24] @shared membuf
    ubyte[40] @shared itembuf
    ^^Item @shared stat = ^^Item : [7, -5000000000, $fedc_ba98_7654_3210, [-1, 9007199254740993]]
    ^^Item @shared blank = ^^Item : []
    Item[2] @shared items = [[1, -5000000000, $ffff_ffff_ffff_ffff, [-1, 1]],
                             [2, 9223372036854775807, 3, [-3, 9007199254740993]]]
    uword @shared probe = $1234
    bool bigendian

    sub start() {
        bigendian = peek(&probe) == $12
        sys.exit(check())
    }

    ; the offset of byte n of a quad, counted from the least significant
    sub qb(ubyte n) -> ubyte {
        if bigendian
            return 7 - n
        return n
    }

    sub check() -> ubyte {
        ; the subtractions would expose values above 2^53 that went through a double
        if qvals[0] != -9223372036854775808 or qvals[5] != 9223372036854775807 or qvals[2] - 9007199254740000 != 993 or qvals[4] + 9007199254740000 != -995
            return 1
        if uvals[0] != $ffff_ffff_ffff_ffff or uvals[2] - $8000_0000_0000_0000 != 1 or uvals[3] != 7
            return 2
        if qvals[i0] != -9223372036854775808 or qvals[i5] != 9223372036854775807 or qvals[i1] != -1 or qvals[i3] != 5000000000
            return 3
        if uvals[i0] != $ffff_ffff_ffff_ffff or uvals[i1] != ($1_0000_0005 as uquad) or uvals[i3] != 7
            return 4
        if qzero[0] != 0 or qzero[4] != 0 or qzero[i3] != 0 or len(qzero) != 5 or sizeof(qzero) != 40
            return 5
        if uzero[0] != 0 or uzero[i1] != 0 or uzero[2] != 0 or len(uvals) != 4 or sizeof(qvals) != 48
            return 6

        qzero[0] = -9223372036854775808
        qzero[i3] = q5e9
        uzero[2] = $ffff_ffff_ffff_fffe
        uzero[i0] = ulow
        if qzero[0] != -9223372036854775808 or qzero[3] != 5000000000 or qzero[1] != 0 or qzero[2] != 0 or qzero[4] != 0
            return 7
        if uzero[2] != $ffff_ffff_ffff_fffe or uzero[0] != 5 or uzero[1] != 0
            return 8
        qzero[1] = qvals[2]
        qzero[i3+1] = qvals[i5]
        qzero[2] = qzero[i3]
        uzero[i1] = uvals[2]
        if qzero[1] != 9007199254740993 or qzero[4] != 9223372036854775807 or qzero[2] != 5000000000 or uzero[1] != $8000_0000_0000_0001
            return 9
        swap(qzero[0], qzero[i3])
        swap(uzero[i0], uzero[2])
        if qzero[0] != 5000000000 or qzero[3] != -9223372036854775808 or uzero[0] != $ffff_ffff_ffff_fffe or uzero[2] != 5
            return 10

        qops[0] += 1
        qops[i1] -= q5e9
        qops[2] *= q5e9
        if qops[0] != $1_0000_0000 or qops[1] != -10000000000 or qops[2] != 6553255926290448384
            return 11
        qops[i3] /= 1000
        qops[4] %= 10
        qops[i5] &= $00ff_00ff_00ff_00ff
        if qops[3] != -9000000000000000 or qops[4] != -7 or qops[5] != $0034_0078_00bc_00f0
            return 12
        qops[6] |= -9223372036854775808
        qops[i7] ^= $0_ffff_ffff
        qops[8] <<= 62
        qops[i9] >>= 60
        if qops[6] != -9223372036854775807 or qops[7] != -4294967296 or qops[8] != -4611686018427387904 or qops[9] != -8
            return 13
        uops[0] -= 1
        uops[i1] += 1
        uops[2] /= 2
        uops[i3] *= ($0_ffff_ffff as uquad)
        if uops[0] != ($0_ffff_ffff as uquad) or uops[1] != 0 or uops[2] != ($7fff_ffff_ffff_ffff as uquad) or uops[3] != $ffff_fffe_0000_0001
            return 14
        uops[4] &= $ff00_0000_0000_00ff
        uops[i5] %= 10
        uops[6] ^= $ffff_ffff_ffff_ffff
        if uops[4] != ($0100_0000_0000_00ef as uquad) or uops[5] != 5 or uops[6] != $fedc_ba98_7654_3210
            return 15
        uops[i7] |= 1
        uops[8] >>= 63
        uops[i9] <<= 32
        if uops[7] != $8000_0000_0000_0001 or uops[8] != 1 or uops[9] != $ffff_ffff_0000_0000
            return 16

        ubyte i
        uquad usum = 0
        ubyte ubest = 0
        for i in 0 to len(uvals)-1 {
            usum += uvals[i]
            if uvals[i] > uvals[ubest]
                ubest = i
        }
        if usum != $8000_0001_0000_000c or ubest != 0
            return 17
        ubyte qbest = 0
        ubyte found = 255
        for i in 0 to len(qvals)-1 {
            if qvals[i] > qvals[qbest]
                qbest = i
            if qvals[i] == q5e9
                found = i
        }
        if qbest != 5 or found != 3
            return 18
        if q5e9 not in qvals or uvals[i1] not in uvals or (q5e9 + 1) in qvals or (uvals[i3] + 1) in uvals
            return 19
        ; each of these equals an element in its low 32 bits only
        if low32 in qvals or qnull in qvals or ulow in uvals
            return 20
        if q5e9 not in [-1, 5000000000, 9223372036854775807] or low32 in [5000000000, -9223372036854775808]
            return 21
        if uvals[2] not in [7, $8000_0000_0000_0001] or ulow in [($1_0000_0005 as uquad), 7]
            return 22

        if sumq(qvals, len(qvals)) != 4999999996 or sumq(&&qvals[1], 3) != 9007204254740992
            return 23
        reverseu(uvals, len(uvals))
        if uvals[0] != 7 or uvals[i1] != $8000_0000_0000_0001 or uvals[2] != ($1_0000_0005 as uquad) or uvals[i3] != $ffff_ffff_ffff_ffff
            return 24
        fillq(qzero, len(qzero), -5000000000)
        if qzero[0] != -5000000000 or qzero[i3] != 40000000000 or qzero[4] != -80000000000 or sumq(qzero, 5) != -55000000000
            return 25

        quad[3] lq = [-9007199254740993, $7fff_ffff_0000_0000, -2]
        uquad[4] lu
        if lu[0] != 0 or lu[i3] != 0 or lq[0] + 9007199254740000 != -993 or lq[i1] != $7fff_ffff_0000_0000 or lq[2] != -2
            return 26
        for i in 0 to 2 {
            lu[i] = (lq[i] as uquad)
        }
        lu[i3] = lu[0] + lu[2]
        if lu[0] != $ffdf_ffff_ffff_ffff or lu[1] != ($7fff_ffff_0000_0000 as uquad) or lu[3] != $ffdf_ffff_ffff_fffd
            return 27

        if sizeof(Item) != 33 or offsetof(Item.u) != 9 or offsetof(Item.hist) != 17 or stat.tag != 7 or stat.q != -5000000000
            return 28
        if stat.u != $fedc_ba98_7654_3210 or stat.hist[0] != -1 or stat.hist[i1] - 9007199254740000 != 993
            return 29
        if blank.tag != 0 or blank.q != 0 or blank.u != 0 or blank.hist[i1] != 0
            return 30
        stat.q -= q5e9
        stat.u >>= 4
        stat.hist[i1] = stat.q
        stat.hist[0] *= q5e9
        if stat.q != -10000000000 or stat.u != ($0fed_cba9_8765_4321 as uquad) or stat.hist[1] != -10000000000 or stat.hist[0] != -5000000000
            return 31
        ^^Item owned = &itembuf
        owned.tag = $a5
        owned.q = -2
        owned.u = $0123_4567_89ab_cdef
        owned.hist[i1] = -9223372036854775808
        if itembuf[0] != $a5 or itembuf[1 + qb(0)] != $fe or itembuf[1 + qb(7)] != $ff or itembuf[9 + qb(0)] != $ef or itembuf[9 + qb(7)] != $01 or itembuf[25 + qb(0)] != 0
            return 32
        if itembuf[25 + qb(7)] != $80 or itembuf[33] != 0 or peekq(&itembuf + 25) != -9223372036854775808 or peekq(&itembuf + 1) != -2
            return 33
        owned.q *= -3
        owned.q <<= 40
        owned.u ^= $ffff_ffff_ffff_ffff
        owned.u >>= 8
        if owned.q != 6597069766656 or owned.u != ($00fe_dcba_9876_5432 as uquad) or itembuf[9 + qb(6)] != $fe or itembuf[9 + qb(7)] != 0
            return 34
        owned^^ = stat^^
        if owned.q != -10000000000 or owned.hist[i1] != -10000000000 or itembuf[0] != 7 or itembuf[9 + qb(7)] != $0f
            return 35

        items[i1].q += 1
        items[0].u >>= 4
        items[i1].u = (items[0].q as uquad)
        if items[1].q != -9223372036854775808 or items[0].u != ($0fff_ffff_ffff_ffff as uquad) or items[i1].u != $ffff_fffe_d5fa_0e00
            return 36
        if peek(&items + 33) != 2 or peekq(&items + 34) != -9223372036854775808 or peekq(&items + 58) - 9007199254740000 != 993
            return 37

        pokeq(&membuf + 3, $0123_4567_89ab_cdef)
        if membuf[2] != 0 or membuf[3 + qb(0)] != $ef or membuf[3 + qb(1)] != $cd or membuf[3 + qb(7)] != $01 or membuf[11] != 0
            return 38
        for i in 0 to 7 {
            membuf[16 + qb(i)] = i * $11
        }
        if peekq(&membuf + 16) != $7766_5544_3322_1100
            return 39
        membuf[16 + qb(7)] = $f7
        if (peekq(&membuf + 16) as uquad) != $f766_5544_3322_1100 or peekq(&membuf + 16) != -619714147312856832
            return 40
        if peekq(&qvals + 16) != 9007199254740993 or peek(&uvals + 8 + qb(7)) != $80 or peek(&uvals + 16 + qb(0)) != 5 or peek(&uvals + 16 + qb(4)) != 1
            return 41
        ^^uquad up = &&uvals[1]
        up++
        if up^^ != ($1_0000_0005 as uquad) or up[1] != $ffff_ffff_ffff_ffff or up - &&uvals[0] != 2 or peek((up as pointer) + qb(0)) != 5
            return 42
        pokeq(&uzero + 8, -2)
        if uzero[1] != $ffff_ffff_ffff_fffe or uzero[0] != $ffff_ffff_ffff_fffe or uzero[2] != 5
            return 43
        return 0
    }

    sub sumq(^^quad p, ubyte n) -> quad {
        quad total = 0
        ubyte i
        for i in 0 to n-1 {
            total += p[i]
        }
        return total
    }

    sub reverseu(^^uquad p, ubyte n) {
        ubyte i = 0
        ubyte j = n - 1
        while i < j {
            uquad tmp = p[i]
            p[i] = p[j]
            p[j] = tmp
            i++
            j--
        }
    }

    sub fillq(^^quad p, ubyte n, quad value) {
        ubyte i
        for i in 0 to n-1 {
            p[i] = value
            value *= -2
        }
    }
}""",
    "command line arguments when there are none" to """
main {
    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        if sys.argc() != 1
            return 1
        if sys.argv(0) == ""
            return 2
        if sys.argv(1) != "" or sys.argv(65535) != ""
            return 3
        return 0
    }
}""",
    "memcopy, memset and memsetw of more than 65535 bytes, and overlapping copies in both directions" to $$"""
main {
    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        pointer source = memory("source", 100002, 0)
        pointer target = memory("target", 100002, 0)
        long @shared size = 100000
        long i
        for i in 0 to size-1
            @(source + i) = lsb(i) ^ msb(i)
        sys.memset(target, size+2, $ee)
        sys.memcopy(source, target, size)
        for i in 0 to size-1
            if @(target + i) != lsb(i) ^ msb(i)
                return 1
        if @(target + size) != $ee or @(target + size + 1) != $ee
            return 2
        ; a gap buffer's moves: up by 2 bytes, then back down
        sys.memcopy(target, target + 2, size)
        for i in 0 to size-1
            if @(target + i + 2) != lsb(i) ^ msb(i)
                return 3
        sys.memcopy(target + 2, target, size)
        for i in 0 to size-1
            if @(target + i) != lsb(i) ^ msb(i)
                return 4
        sys.memset(source, size, $5a)
        if @(source) != $5a or @(source + size - 1) != $5a or @(source + size) == $5a
            return 5
        sys.memsetw(target, size / 2, $1234)
        if peekw(target) != $1234 or peekw(target + size - 2) != $1234 or @(target + size) == $34
            return 6
        return 0
    }
}
""",

    "pointer element updates and offsets beyond 64 KiB" to $$"""
main {
    struct Node {
        uword a
        uword b
        long c
        quad d
    }
    quad[4] @shared values = [10, 20, 30, 40]
    uquad[3] @shared uvalues = [1, $1_0000_0000, 3]
    uquad @shared expected = $1_0000_0001
    quad[10000] @shared big
    ubyte[65535] @shared slab
    long @shared longvalue = $1234_5678

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ^^quad pq = &&values
        ^^quad original = pq
        ubyte @shared i = 3
        pq[i] += 5
        pq[0] += 5
        if pq != original or values[3] != 45 or values[0] != 15
            return 1
        ^^uquad pu = &&uvalues
        pu[1] += 1
        if uvalues[1] != expected
            return 2
        ^^quad qp = &&big
        uword @shared index = 8500
        qp[index] = 77
        if big[8500] != 77 or big[308] == 77
            return 3
        ^^Node np = &big
        index = 4500
        np[index].a = $1234
        if big[9000] != $1234 or big[808] == $1234
            return 4
        ^^ubyte @shared typed
        typed = $1_2345
        if typed != $1_2345
            return 5
        long @shared allbits = -1 & longvalue
        if allbits != $1234_5678
            return 6
        ^^ubyte nothing = 0
        if nothing != 0
            return 7
        ; a pointer whose lowest 16 bits are 0
        uword low = &&slab as uword
        ^^ubyte aligned = &&slab + (~low + 1)
        if aligned == 0 or not (aligned as bool)
            return 8
        return 0
    }
}""",
    "a goto through a uquad address variable ends a subroutine that returns a value" to """
main {
    uquad @shared global

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        if viaLocal() != 42
            return 1
        if viaGlobal() != 42
            return 2
        return 0
    }

    sub answer() -> uword {
        return 42
    }

    sub viaLocal() -> uword {
        uquad @shared address = &answer
        goto address
    }

    sub viaGlobal() -> uword {
        global = &answer
        goto global
    }
}""",

    "64-bit addresses" to $$"""
main {
    ubyte[8] @shared buffer = [1, 2, 3, 4, 5, 6, 7, 8]
    ubyte[8] @shared slot
    uquad @shared nearvalue = $1234_5678

    struct Node {
        ubyte value
        ^^Node next
    }

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        uquad holder = &buffer
        ubyte @shared i = 3
        if holder[i] != 4
            return 1
        holder[i] = 40
        if buffer[3] != 40
            return 2
        ^^ubyte p = &&buffer
        if (p as uquad) != holder
            return 3
        uquad @shared offset = $1_0000_0000
        ^^ubyte far = p + offset
        if (far as uquad) - holder != offset
            return 4
        pokep(&&slot, p)
        if peekp(&&slot) != p
            return 5
        pointer @shared q
        q = $1234_5678
        if (q as uquad) != nearvalue
            return 6
        far = p + $1_0000_0000
        if (far as uquad) - holder != offset
            return 7
        far -= $1_0000_0000
        if far != p or (distant() as uquad) != offset
            return 11
        ^^Node second = ^^Node : [2, 0]
        ^^Node first = ^^Node : [1, 0]
        first.next = second
        pointer anything = first
        if (anything as ^^Node).next != second
            return 8
        (anything as ^^Node).value = 5
        if first.value != 5
            return 9
        long truncated = p as long
        if truncated != (holder as long)
            return 10
        long @shared longoffset = 3
        long @shared minus = -2
        holder = &buffer
        holder += longoffset
        if @(holder) != 40
            return 12
        holder -= minus
        if @(holder) != 6 or @(&buffer + minus + 3) != 2
            return 13
        if msb(p) != (((p as uquad) >> 56) as ubyte) or msw(p) != (((p as uquad) >> 48) as uword)
            return 14
        if msb(&buffer) != msb(p) or msw(&buffer) != msw(p) or msb(buffer) != msb(p) or msw(buffer) != msw(p)
            return 15
        return 0
    }

    sub distant() -> ^^ubyte {
        return $1_0000_0000
    }
}""",
    "lsb, msb, lsw and msw of quads and addresses, and signed offsets to addresses" to $$"""
main {
    ubyte[8] @shared buffer = [1, 2, 3, 4, 5, 6, 7, 8]

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        uquad @shared uq = $1234_5678_9abc_def0
        quad @shared q = -2
        if lsb(uq) != $f0 or msb(uq) != $12
            return 1
        if lsw(uq) != $def0 or msw(uq) != $1234
            return 2
        if lsb(q) != $fe or msb(q) != $ff or lsw(q) != $fffe or msw(q) != $ffff
            return 3
        if lsb($1234_5678_9abc_def0) != $f0 or msb($1234_5678_9abc_def0) != $12
            return 4
        if lsw($1234_5678_9abc_def0) != $def0 or msw($1234_5678_9abc_def0) != $1234
            return 5
        if msb(uq + $0100_0000_0000_0000) != $13 or msw(uq >> 8) != $0012
            return 6
        ubyte @shared b = msb(uq)
        uword @shared w = msw(uq)
        if b != $12 or w != $1234 or uq != $1234_5678_9abc_def0
            return 7
        ^^ubyte p = &&buffer
        if lsb(&buffer) != lsb(&buffer as uword) or lsw(&buffer) != (&buffer as uword)
            return 8
        if lsb(p) != lsb(p as uword) or lsw(p + 2) != (p as uword) + 2
            return 9
        if lsb(&&buffer[2] - &&buffer) != 2 or lsb(buffer) != lsb(&buffer as uword) or lsw(buffer) != (&buffer as uword)
            return 10
        long @shared longoffset = 3
        long @shared minus = -2
        word @shared wordoffset = 4
        byte @shared byteoffset = -1
        if @(&buffer + longoffset) != 4 or @(longoffset + &buffer) != 4 or @(&buffer - minus) != 3
            return 11
        if @(&buffer + longoffset + minus) != 2 or @(&buffer + wordoffset + byteoffset) != 4
            return 12
        if @(&buffer + 100000 - 99999) != 2 or @(&buffer + -1 + longoffset) != 3
            return 13
        return 0
    }
}""",
    "arithmetic on the elements of a pointer to untyped pointers" to """
main {
    ubyte[16] @shared buf
    pointer[4] @shared slots

    struct Holder {
        ubyte tag
        ^^pointer items
    }

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ^^pointer pp = &slots
        ubyte @shared i = 1
        ubyte @shared k = 2
        pp[i] = &buf
        pp[i] += 2
        if pp[i] != &buf + 2
            return 1
        pp[0] = &buf
        pp[0] += 2
        pp[0] = pp[0] + 2
        if pp[0] != &buf + 4
            return 2
        pp[i] -= 1
        pp[i]++
        pp[i] += k
        if pp[i] != &buf + 4
            return 3
        pp^^ += 1
        if pp^^ != &buf + 5
            return 4
        pp++
        if pp != &slots + sizeof(pointer) or pp^^ != &buf + 4
            return 5
        ^^Holder holder = ^^Holder : [7, &slots]
        holder.items[1] += 2
        if pp^^ != &buf + 6
            return 6
        return 0
    }
}""",
    "pushq, popq, pushp, popp, pokep and peekp, and defer with quad, long and pointer return values" to $$"""
main {
    ubyte[16] @shared buf
    ubyte[8] @shared slot
    ubyte @shared counter
    uquad @shared pattern = $1234_5678_9abc_def0
    quad @shared negative = -5000000000
    long @shared longvalue = -123456789

    struct Node {
        ubyte value
        ^^Node next
    }

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        pushq(pattern)
        pushq(negative)
        pushq(-2)
        push(7)
        if pop() != 7
            return 1
        if popq() != -2
            return 2
        if popq() != negative
            return 3
        uquad unsigned = popq() as uquad
        if unsigned != pattern
            return 4
        pushq($1_0000_0001)
        if (popq() as uquad) != $1_0000_0001
            return 5
        ^^ubyte p = &&buf[3]
        ^^Node node = ^^Node : [5, 0]
        pushp(p)
        pushp(node)
        ^^Node node2 = popp()
        ^^ubyte p2 = popp()
        if p2 != p or node2 != node or node2.value != 5
            return 6
        pokep(&&slot, p)
        if peekp(&&slot) != p
            return 7
        if bigger(1) != pattern + 1 or counter != 1
            return 8
        if smaller(2) != negative - 2 or counter != 2
            return 9
        if longer(3) != longvalue + 3 or counter != 3
            return 10
        if address(4) != &&buf[4] + 1 or counter != 4
            return 11
        return 0
    }

    sub bigger(ubyte i) -> uquad {
        defer counter++
        return pattern + i
    }

    sub smaller(ubyte i) -> quad {
        defer counter++
        return negative - i
    }

    sub longer(ubyte i) -> long {
        defer counter++
        return longvalue + i
    }

    sub address(ubyte i) -> ^^ubyte {
        defer counter++
        return &&buf[i] + 1
    }
}""",
    "64-bit addresses beyond 4 GiB through pushp, popp, pokep and peekp, and defer with computed untyped addresses" to $$"""
main {
    ubyte[16] @shared buf
    ubyte[8] @shared slot
    ubyte @shared counter

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ^^ubyte p = &&buf
        uquad @shared offset = $1_0000_0000
        ^^ubyte far = p + offset
        pushp(far)
        ^^ubyte back = popp()
        if back != far
            return 1
        pushp(far)
        uquad address = popp()
        if address != (far as uquad) or address - (p as uquad) != offset
            return 2
        pokep(&&slot, far)
        uquad peeked = peekp(&&slot)
        if peeked != address
            return 3
        ^^ubyte peekedpointer = peekp(&&slot)
        if peekedpointer != far
            return 4
        uquad @shared q = $1234_5678_9abc_def0
        pushp(q)
        uquad r = popp()
        if r != q
            return 5
        pushp(&buf + 3)
        if popp() != &buf + 3
            return 6
        ^^ubyte fromstr = untypedstr(2)
        if fromstr != &&buf[2] or counter != 1
            return 7
        ^^ubyte frompointer = untypedpointer(5)
        if frompointer != &&buf[5] or counter != 2
            return 8
        if fromarray(1) != &buf or fromarray(2) != &slot or counter != 4
            return 9
        return 0
    }

    sub untypedstr(ubyte i) -> str {
        defer counter++
        return &buf + i
    }

    sub untypedpointer(ubyte i) -> ^^ubyte {
        defer counter++
        return &buf + i
    }

    sub fromarray(ubyte i) -> uquad {
        defer counter++
        return if i==1 buf else slot
    }
}""",
    "uquad addresses with signed operands, long values, strings and typed address initializers" to $$"""
main {
    ubyte[8] @shared buffer = [1, 2, 3, 4, 5, 6, 7, 8]
    str text1 = "abc"
    str text2 = "abd"
    ubyte @shared first = 11
    ubyte @shared second = 22
    long @shared minus = -2
    long @shared positive = 123456
    word @shared wminus = -300
    byte @shared bminus = -5
    quad @shared qminus = -7
    quad @shared qbig = $1_0000_0000
    uquad[3] @shared typed = [&&first, &&second, 0]
    uquad[3] @shared mixed = [&first, &&second, 0]

    struct Holder {
        ubyte tag
        uquad addr
    }

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ; a signed operand is sign extended to a uquad, so a negative one is above every address
        uquad @shared u = &buffer
        if u == minus or minus == u or u > minus or not (minus > u)
            return 1
        if u >= wminus or bminus <= u or u >= qminus or u == minus + 1
            return 2
        if u < 70000 or 100000 >= u or u == $ff0000 or u >= -5000000000
            return 3
        uquad @shared all = $ffff_ffff_ffff_ffff
        if all != -1 or -1 != all or all != minus + 1 or all - 1 != minus or all < qminus
            return 4
        uquad @shared small = 123456
        if small != positive or positive != small or small < positive or all == bminus
            return 5
        ; quad operands keep the address arithmetic in uquads
        uquad far = u + $1_0000_0000
        if far - u != $1_0000_0000 or far - qbig != u
            return 6
        far -= qbig
        if far != u
            return 7
        far = qbig + u
        far = far - qbig
        far += $1_0000_0000
        far -= $1_0000_0000
        if far != u or @(u + 7 + qminus) != 1 or @(qminus + u + 9) != 3
            return 8
        ; a long converts to a uquad, sign extended
        uquad fromlong = minus
        if fromlong != $ffff_ffff_ffff_fffe
            return 9
        fromlong = positive
        if fromlong != 123456 or widened(minus) != $ffff_ffff_ffff_fffe or identity(minus) != $ffff_ffff_ffff_fffe
            return 10
        ; a uquad holds the address of a string, which it is compared with
        uquad text = text1
        if text != "abc" or "abc" != text or text == "abd" or text >= "abd" or text != text1 or text == text2 or text2 <= text
            return 11
        if typed[0] != &first or @(typed[1]) != 22 or typed[2] != 0 or mixed[0] != &first or mixed[1] != &second
            return 12
        ^^Holder holder = ^^Holder : [5, &&second]
        if holder.addr != &second or @(holder.addr) != 22
            return 13
        ; arrays, strings and subroutines are passed to a uquad as their address, also when the call is inlined
        if identity(buffer) != &buffer or identity(text1) != &text1 or identity(widened) != &widened
            return 14
        if identity("abc") != "abc" or identity("abc") == 0
            return 15
        return 0
    }

    sub identity(uquad a) -> uquad {
        return a
    }

    sub widened(long l) -> uquad {
        return l
    }
}""",
    "quad and uquad loop variables over quad and uquad arrays" to $$"""
main {
    uquad[3] @shared uarr = [1, $ffff_ffff_ffff_ff00, $1_0000_0000]
    quad[4] @shared qarr = [-1, 5, -5000000000, 9223372036854775807]
    uquad[1] @shared usingle = [$1234_5678_9abc_def0]
    quad[1] @shared qsingle = [-5000000000]
    quad looper

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ; every element once and in order: the elements are 8 bytes apart
        uquad e
        uquad usum = 0
        ubyte count = 0
        for e in uarr {
            usum += e
            count++
            if count == 2 and e != $ffff_ffff_ffff_ff00
                return 1
        }
        if usum != $0_ffff_ff01 or count != 3 or e != $1_0000_0000
            return 2
        quad qsum = 0
        count = 0
        for looper in qarr {
            qsum += looper
            count++
        }
        if qsum != 9223372031854775811 or count != 4 or looper != 9223372036854775807
            return 3
        uquad[4] localu = [10, 20, $10_0000_0000, 40]
        quad[2] localq = [-7, -8]
        usum = 0
        for e in localu
            usum += e
        quad q
        qsum = 0
        for q in localq
            qsum += q
        if usum != $10_0000_0046 or qsum != -15 or q != -8
            return 4
        ; a single element is assigned without a loop, with all of its 64 bits
        usum = 0
        for e in usingle
            usum += e
        qsum = 0
        for q in qsingle
            qsum += q
        if usum != $1234_5678_9abc_def0 or qsum != -5000000000
            return 5
        usum = 0
        for x in uarr
            usum ^= x
        if usum != $ffff_fffe_ffff_ff01
            return 6
        count = 0
        for e in uarr {
            if e == 1
                continue
            count++
            if e == $ffff_ffff_ffff_ff00
                break
        }
        if count != 1
            return 7
        count = 0
        for q in qarr step -1 {
            if (count == 0 and q != 9223372036854775807) or (count == 3 and q != -1)
                return 8
            count++
        }
        if count != 4
            return 9
        count = 0
        for e in uarr {
            for q in localq
                count++
        }
        if count != 6
            return 10
        return 0
    }
}""",
    "uquad and typed pointer loop variables over uquad address arrays" to $$"""
main {
    ubyte @shared a = 11
    ubyte @shared b = 22
    ubyte @shared c = 33
    uquad[3] @shared addrs = [&a, &b, &c]
    uquad[2] @shared nodes

    struct Node {
        ubyte kind
        uquad data
    }

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ; the address array has native ptr elements, which a uquad loop variable gets as integers
        uquad u
        ubyte count = 0
        for u in addrs {
            if (count == 0 and u != &a) or (count == 1 and u != &b) or (count == 2 and u != &c)
                return 1
            count++
        }
        if count != 3 or u != &c
            return 2
        ; a uquad converts to a pointer, so a typed pointer loop variable can take the addresses
        ^^ubyte p
        ubyte sum = 0
        for p in addrs
            sum += p^^
        if sum != 66 or p != &&c
            return 3
        ^^Node n1 = ^^Node : [1, 100]
        ^^Node n2 = ^^Node : [2, $1_0000_0000]
        nodes[0] = n1
        nodes[1] = n2
        ^^Node n
        ubyte kinds = 0
        uquad datas = 0
        for n in nodes {
            kinds = kinds * 10 + n.kind
            datas += n.data
        }
        if kinds != 12 or datas != $1_0000_0064 or n != n2
            return 4
        uquad[2] localaddrs = [&b, &c]
        sum = 0
        for ^^ubyte lp in localaddrs
            sum += lp^^
        if sum != 55
            return 5
        uquad[2] localnodes
        localnodes[0] = n2
        localnodes[1] = n1
        kinds = 0
        for ^^Node ln in localnodes
            kinds = kinds * 10 + ln.kind
        if kinds != 21
            return 6
        return 0
    }
}""",
    "uquad struct fields indexed like the address they hold" to $$"""
main {
    ubyte[8] @shared buf = [1, 2, 3, 4, 5, 6, 7, 8]
    ubyte[8] @shared buf2 = [10, 20, 30, 40, 50, 60, 70, 80]

    struct Node {
        ubyte kind
        uquad data
        uquad[2] items
    }

    struct Wrapper {
        bool flag
        ^^Node node
    }

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ^^Node node = ^^Node : [1, &buf, [5, $1_0000_0000]]
        ^^Wrapper w = ^^Wrapper : [false, 0]
        w.node = node
        ubyte @shared i = 2
        uword @shared wi = 3
        ; a uquad field holds an address whose bytes it indexes, like a uquad variable
        ubyte v = node.data[1]
        if v != 2 or node.data[i] != 3 or node.data[wi] != 4
            return 1
        node.data[1] = 9
        if buf[1] != 9
            return 2
        node.data[i] += 10
        node.data[i]++
        if buf[2] != 14
            return 3
        node.data[0] |= $80
        if buf[0] != $81
            return 4
        node.data[5] = node.data[6] + node.data[7]
        if buf[5] != 15
            return 5
        if w.node.data[3] != 4
            return 6
        w.node.data[4] = 77
        if buf[4] != 77
            return 7
        node.data += 1
        if node.data[0] != 9 or node.data != &buf + 1
            return 8
        node.data = &buf2
        if node.data[i] != 30 or w.node.data[i + 1] != 40
            return 9
        ; an array field still indexes its uquad elements
        if node.items[1] != $1_0000_0000 or node.items[0] != 5
            return 10
        node.items[i - 1] = 99
        if node.items[1] != 99 or node.items[0] != 5
            return 11
        return 0
    }
}""",
    "never written quad and uquad variables become constants of their own type" to $$"""
main {
    uquad gu = 70000
    quad gq = -70000

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ; never written, so these become constants, of their own type and with their exact value
        uquad u1 = 70000
        uquad u2 = 1234567
        uquad u3 = $12345
        uquad u4 = $ff0000
        uquad u5 = $1_0000_0000
        uquad u6 = 255
        quad q1 = -5
        quad q2 = 70000
        quad q3 = -70000
        if gu != 70000 or u1 != 70000 or u2 != 1234567 or u3 != 74565 or u4 != 16711680 or u5 != 4294967296 or u6 != 255
            return 1
        if gq != -70000 or q1 != -5 or q2 != 70000 or q3 != -70000
            return 2
        uquad @shared ubig = 100000
        quad @shared qbig = 100000
        if u1 * ubig != 7000000000 or gu * ubig != 7000000000 or u2 << 32 != $12_d687_0000_0000 or u4 + u5 != $1_00ff_0000
            return 3
        if q2 * qbig != 7000000000 or q3 * qbig != -7000000000 or gq * qbig != -7000000000 or q1 * qbig * qbig != -50000000000
            return 4
        if q2 * q2 != 4900000000 or q3 * q2 != -4900000000 or u1 * u1 != 4900000000
            return 5
        return 0
    }
}""",
    "uquad constants folded with signed operands as at runtime, and typed pointers compared with negative numbers" to $$"""
main {
    const uquad ALL = $ffff_ffff_ffff_ffff
    const uquad FIVE = 5
    const quad QMINUS = -7
    const long LMINUS = -2
    uquad @shared all = $ffff_ffff_ffff_ffff
    uquad @shared five = 5
    ubyte[4] @shared buf

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ; a signed operand is sign extended to 64 bits and compared unsigned, when folded as at runtime
        if ALL != -1 or -1 != ALL or not (ALL == -1) or all != -1
            return 1
        if not (FIVE < -1) or FIVE >= -1 or -1 <= FIVE or not (five < -1)
            return 2
        if not (ALL > -2) or ALL < -2 or not (all > -2)
            return 3
        if ALL != QMINUS + 6 or not (ALL == LMINUS + 1) or ALL < QMINUS or not (FIVE < QMINUS)
            return 4
        ; and added or subtracted with 64-bit wraparound, giving a uquad
        uquad x = ALL + -1
        if x != $ffff_ffff_ffff_fffe or x != all + -1
            return 5
        uquad y = ALL - -1
        if y != 0 or y != all - -1
            return 6
        uquad z = -1 + FIVE
        if z != 4 or z != -1 + five
            return 7
        uquad w = FIVE + QMINUS
        if w != $ffff_ffff_ffff_fffe or w != five + QMINUS or FIVE + LMINUS != 3 or FIVE - LMINUS != 7
            return 8
        const uquad SUM = ALL + -1
        uquad[2] folded = [ALL + -2, FIVE + LMINUS]
        if SUM != $ffff_ffff_ffff_fffe or folded[0] != $ffff_ffff_ffff_fffd or folded[1] != 3
            return 9
        ; a typed pointer compares with the 64-bit two's complement of a negative number
        ^^ubyte p = &&buf
        if p == -1 or -1 == p or p > -1 or -2 < p or not (p < -1)
            return 10
        p = all
        if p != -1 or -1 != p or p == -2 or p != -5000000000 + 4999999999
            return 11
        ^^uword wp = all - 1
        if wp != -2 or wp == -1 or wp >= -1 or not (wp > -3)
            return 12
        return 0
    }
}""",
    "a uquad address dereferenced with ^^ reads and writes the byte at that address" to """
main {
    ubyte[4] @shared buf = [1, 2, 3, 4]

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        uquad @shared p = &buf + 1
        ubyte @shared i = 1
        if p^^ != 2
            return 1
        p^^ = 20
        if buf[1] != 20
            return 2
        p^^ += 5
        p^^++
        if buf[1] != 26 or p^^ != 26
            return 3
        p++
        p^^ -= i
        if buf[2] != 2
            return 4
        ^^ubyte @shared bp = &&buf
        bp^^ = 9
        bp^^ += 1
        bp^^++
        if buf[0] != 11 or bp^^ != 11
            return 5
        return 0
    }
}""",
    "inlined subroutines compute with pointer arguments as their integer parameters, and with integer arguments as their pointer parameters" to """
main {
    uword[4] @shared wordarray = [1, 2, 3, 4]

    struct Node {
        ubyte a
        uword b
        ^^Node next
    }

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        ^^Node np = ^^Node : [1, 2, 0]
        uquad @shared address = np
        if ident(np) + 1 - (np as uquad) != 1
            return 1
        if plus1(np) - (np as uquad) != 1
            return 2
        if ident(&&wordarray) + 1 - &wordarray != 1
            return 3
        if plus1(&&wordarray) - &wordarray != 1
            return 4
        if ident(wordarray) + 1 - &wordarray != 1
            return 5
        if (nextnode(address) as uquad) - address != sizeof(Node)
            return 6
        return 0
    }

    sub ident(uquad a) -> uquad {
        return a
    }

    sub plus1(uquad a) -> uquad {
        return a + 1
    }

    sub nextnode(^^Node n) -> ^^Node {
        return n + 1
    }
}""",
    "the untyped pointer is a uquad in variables, constants, parameters, return values, struct fields and arrays" to $$"""
main {
    ubyte[16] @shared buffer = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15]
    uword[2] @shared @nosplit words = [1111, 2222]
    long @shared minus = -2
    pointer @shared far = $1_0000_1234
    uquad @shared expected = $1_0000_1234
    pointer[3] @shared table = [&buffer, &&words, 0]
    pointer[2] @shared @nosplit unsplit = [&buffer, 0]
    pointer[3] @shared later

    struct Node {
        ubyte kind
        pointer data
        ^^Node next
    }

    struct Slots {
        ubyte tag
        pointer[2] slots
    }

    ^^Node @shared first = ^^Node : [1, &buffer, 0]

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        if sizeof(pointer) != 8 or sizeof(far) != 8 or far != expected or far >> 32 != 1
            return 1
        pointer big = $1234_5678_9abc_def0
        if big >> 32 != $1234_5678 or lsw(big) != $def0
            return 2
        pointer p = &buffer + 5
        uquad u = p
        if u != p or @(p) != 5 or p[2] != 7 or p^^ != 5
            return 3
        if p & $ff != lsb(p) or p >> 4 != u / 16 or (p >> 4) << 4 != p & $ffff_ffff_ffff_fff0 or p ^ p != 0 or p | 0 != p
            return 4
        if table[0] != &buffer or table[1] != &words or table[2] != 0 or peekw(table[1] + 2) != 2222
            return 5
        if unsplit[0] != &buffer or @(unsplit[0] + 3) != 3
            return 6
        unsplit[1] = &words
        if peekw(unsplit[1]) != 1111
            return 7
        later[1] = &buffer + 2
        later[2] = first
        if @(later[1]) != 2 or later[2] != first or later[0] != 0
            return 8
        if first.data != &buffer or @(first.data + 9) != 9
            return 9
        first.data = &words
        ^^uword wp = first.data
        if wp^^ != 1111 or wp[1] != 2222
            return 10
        pointer anything = first
        ^^Node back = anything
        if back != first or back.kind != 1
            return 11
        if identity(p) != p or identity(first) != first or nodeof(anything).kind != 1
            return 12
        pointer signext = minus
        if signext != $ffff_ffff_ffff_fffe or identity(minus) != $ffff_ffff_ffff_fffe or @(&buffer + 4 + minus) != 2
            return 13
        pushp(p)
        pushp(far)
        pointer popped = popp()
        if popped != expected or popp() != p
            return 14
        pointer routine = &answer
        ^^ubyte code = routine
        if call(routine) != 4242 or call(code as pointer) != 4242
            return 15
        ^^Slots holder = ^^Slots : [7, [&buffer, 0]]
        holder.slots[1] = &words
        if @(holder.slots[0] + 1) != 1 or peekw(holder.slots[1]) != 1111
            return 16
        return 0
    }

    sub identity(pointer address) -> pointer {
        return address
    }

    sub nodeof(pointer address) -> ^^Node {
        return address
    }

    sub answer() -> uword {
        return 4242
    }
}""",
    "when with goto choices to routines and with return choices" to """
main {
    ubyte @shared total

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        total = 0
        ubyte @shared sel
        for sel in 0 to 5 {
            dispatch(sel)
        }
        dispatch(9)
        if total != 115
            return 1
        if weekday(1) + weekday(3) + weekday(5) != 90 or weekday(9) != 99
            return 2
        return 0
    }

    sub dispatch(ubyte s) {
        when s {
            0 -> goto r0
            1 -> goto r1
            2 -> goto r2
            3 -> goto r3
            4 -> goto r4
            5 -> goto r5
            else -> total += 100
        }
    }

    sub r0() { total += 0 }
    sub r1() { total += 1 }
    sub r2() { total += 2 }
    sub r3() { total += 3 }
    sub r4() { total += 4 }
    sub r5() { total += 5 }

    sub weekday(ubyte day) -> ubyte {
        when day {
            1 -> return 10
            2, 3 -> return day * 10
            4 to 5 -> return 50
            else -> return 99
        }
    }
}""",
    "extsubs call C library functions with long, quad, uquad, float, string and pointer types" to """
%option enable_floats

main {
    extsub llabs(quad value) -> quad
    extsub labs(quad value) -> quad
    extsub fabs(float x) -> float
    extsub atoi(str s) -> long
    extsub atol(str s) -> quad
    extsub strlen(str s) -> uquad
    extsub toupper(ubyte c) -> ubyte
    extsub isdigit(ubyte c) -> long
    extsub cbrt(float x) -> float
    extsub srand(uword seed)

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        quad @shared q = -5000000000
        if llabs(q) != 5000000000
            return 1
        if labs(-7) != 7
            return 2
        float @shared f = -2.5
        if fabs(f) != 2.5
            return 3
        if atoi("1234") + 1 != 1235
            return 4
        if atol("-5000000000") != -5000000000
            return 5
        if strlen("hello") != 5
            return 6
        str @shared text = "abcdef"
        if strlen(text) != 6
            return 7
        if toupper('a') != 'A'
            return 8
        ubyte @shared digit = '7'
        ; isdigit returns a C int, which is only nonzero for a digit: glibc gives 2048
        if isdigit(digit) == 0
            return 9
        if isdigit('x') != 0
            return 10
        ; glibc's cbrt isn't correctly rounded for every value: cbrt(27.0) is 3.0000000000000004 there
        if cbrt(8.0) != 2.0
            return 11
        ^^ubyte @shared chars = text
        if strlen(chars) != 6
            return 12
        srand(5)
        return 0
    }
}""",
    "in-place updates of uquad and pointer address array elements with a variable index" to """
main {
    ubyte[10] buf
    ubyte[10] buf2

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        uquad[3] arr = [&buf, 0, &buf2]
        pointer[3] parr = [&buf, 0, &buf2]
        ubyte @shared i = 2
        arr[i] += 2
        arr[i] -= 1
        parr[i] += 3
        if arr[2] != (&buf2 as uquad) + 1
            return 1
        if parr[2] != &buf2 + 3
            return 2
        if arr[0] != (&buf as uquad) or arr[1] != 0
            return 3
        return 0
    }
}""",
    "negative and signed indexes on a uquad address" to """
main {
    ubyte[10] buf

    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        uquad @shared p = &buf[5]
        byte @shared bi = -3
        word @shared wi = -4
        ubyte @shared ui = 2
        buf[3] = 7
        buf[2] = 8
        buf[1] = 9
        buf[7] = 6
        if p[-2] != 7
            return 1
        if p[bi] != 8
            return 2
        if p[wi] != 9
            return 3
        if p[ui] != 6
            return 4
        p[-1] = 42
        if buf[4] != 42
            return 5
        return 0
    }
}""",
    "abs, min, max, clamp, sgn and sqrt with quads and uquads, and sgn of unsigned values" to $$"""
main {
    sub start() {
        sys.exit(check())
    }

    sub check() -> ubyte {
        quad @shared q = -5000000000
        quad @shared r = 3
        quad @shared z = 0
        uquad @shared uq = $9000_0000_0000_0000
        uquad @shared ur = 4
        long @shared l = -7
        uword @shared uw = 40000
        ubyte @shared ub = 200
        if abs(q) != 5000000000 or abs(uq) != $9000_0000_0000_0000
            return 1
        if min(q, r) != q or max(q, r) != r or min(q, l) != q
            return 2
        if min(uq, ur) != ur or max(uq, ur) != uq
            return 3
        if clamp(q, r, 10) != r or clamp(r * 5, 0, 10) != 10 or clamp(r, 0, 10) != r or clamp(uq, ur, 100) != 100
            return 4
        if sgn(q) != -1 or sgn(r) != 1 or sgn(z) != 0 or sgn(uq) != 1
            return 5
        if sgn(uw) != 1 or sgn(ub) != 1
            return 6
        uquad @shared big = $ffff_ffff_ffff_ffff
        uquad @shared square = $ffff_fffe_0000_0001
        if sqrt(big) != 4294967295 or sqrt(square) != 4294967295 or sqrt(square - 1) != 4294967294 or sqrt(ur) != 2
            return 7
        return 0
    }
}""",
    "the buffers, compression and wavfile modules, and consecutive pointer increments" to $$"""
%import buffers
%import compression
%import wavfile
main {
    ubyte[100] data
    ubyte[200] packed
    ubyte[100] unpacked
    ubyte[44] wav = [iso:'R', iso:'I', iso:'F', iso:'F', 0, 0, 0, 0, iso:'W', iso:'A', iso:'V', iso:'E',
                     iso:'f', iso:'m', iso:'t', iso:' ', 16, 0, 0, 0, 1, 0, 2, 0, $44, $ac, 0, 0, 0, 0, 0, 0, 4, 0, 16, 0,
                     iso:'d', iso:'a', iso:'t', iso:'a', $10, $20, $30, 0]

    sub start() {
        sys.exit(check())
    }

    sub words_advanced(^^uword target) -> uword {
        ^^uword orig = target
        target++
        target++
        target += 3
        return (target-orig) as uword
    }

    sub check() -> ubyte {
        stack.init()
        stack.push_b(7)
        stack.push_w(4660)
        if stack.size() != 3 or stack.pop_w() != 4660 or stack.pop_b() != 7
            return 1
        ringbuffer.init()
        ringbuffer.put(9)
        ringbuffer.putw(54321)
        if ringbuffer.get() != 9 or ringbuffer.getw() != 54321
            return 2
        ubyte i
        for i in 0 to 99
            data[i] = if i<40 then 5 else i
        if compression.encode_rle(&data, 100, &packed, true) != 64
            return 3
        if compression.decode_rle(&packed, &unpacked, 100) != 100
            return 4
        for i in 0 to 99
            if data[i] != unpacked[i]
                return 5
        if not wavfile.parse_header(&wav)
            return 6
        if wavfile.sample_rate != 44100 or wavfile.nchannels != 2 or wavfile.bits_per_sample != 16
            return 7
        if wavfile.data_offset != 44 or wavfile.data_size != $302010
            return 8
        if words_advanced(&data) != 5
            return 9
        return 0
    }
}"""
)


/**
 * A complete program that uses the llvm64 library, with the exit code and the console output that it should give
 * for the [input] and the command line [args]. It runs in an empty directory named run, which it has to leave empty.
 * [z88dkConsoleOutput] is the output with the z88dk textio when it differs, as trs80gp's printer copy shows it (see trs80gp-output.c),
 * and [trs80m4ConsoleOutput] the one with the trs80m4 textio. [llvm16Output] is the output on llvm16 when it differs, as its floats
 * are 32 bits, through z88dk's math32 on the z80.
 */
private class OutputProgram(val source: String, val output: String, val exitCode: Int = 0, val input: String = "", val args: List<String> = emptyList(),
                            val z88dkConsoleOutput: String? = null, val trs80m4ConsoleOutput: String? = null, val llvm16Output: String? = null)

/** Programs with extsubs that call the C library: they can't import textio, which uses the runtime's own declarations of putchar and getchar. */
private val externalPrograms = mapOf(
    "putchar and puts" to OutputProgram("""
%zeropage basicsafe
%option no_sysinit

main {
    extsub putchar(ubyte char) -> ubyte
    extsub puts(str msg) -> uword

    sub start() {
        putchar('A')
        putchar('B')
        putchar('\n')
        void puts("Hello world")
        ubyte @shared echoed = putchar('Z')
        putchar('\n')
        sys.exit(echoed - 'Z' + 3)
    }
}""", "AB\nHello world\nZ\n", exitCode = 3),

    "getchar in an expression, until the end of the input" to OutputProgram("""
%zeropage basicsafe
%option no_sysinit

main {
    extsub putchar(ubyte char) -> ubyte
    extsub getchar() -> ubyte

    sub start() {
        ubyte @shared next = getchar() + 1
        putchar(next)
        next = getchar()
        putchar(next)
        putchar('\n')
        next = getchar()
        sys.exit(next)
    }
}""", "bb\n", exitCode = 255, input = "ab"),

    "the same C function in several scopes with the same types" to OutputProgram("""
%zeropage basicsafe
%option no_sysinit

main {
    extsub putchar(ubyte char) -> ubyte

    sub start() {
        extsub puts(str msg) -> uword
        putchar('M')
        other.hello()
        putchar('\n')
        void puts("done")
        sys.exit(other.counter)
    }
}

other {
    extsub putchar(ubyte c) -> ubyte
    ubyte @shared counter = 5

    sub hello() {
        void putchar('O')
        counter++
    }
}""", "MO\ndone\n", exitCode = 6)
)

// call() takes the result that a subroutine's indirect entry leaves; jump() returns what the routine it goes to returns
private val indirectCalls32 = OutputProgram("""
%import textio
%zeropage basicsafe

main {
    uword @shared counter = 0

    sub start() {
        long @shared target = &bump
        long @shared target2 = &answer
        void call(target)
        void call(target)
        txt.print_uw(counter)
        txt.nl()
        txt.print_uw(call(target2))
        txt.nl()
        txt.print_uw(jump(target2))
        txt.nl()
        sys.exit(lsb(counter))
    }

    sub bump() {
        counter++
    }

    sub answer() -> uword {
        counter++
        return 42
    }

    sub jump(long address) -> uword {
        goto address
        return 0
    }
}""", "2\n42\n42\n", exitCode = 4)

private val nativeHello = OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        txt.print("Hello from a native executable\n")
        sys.exit(42)
    }
}""", "Hello from a native executable\n", exitCode = 42)

/**
 * Programs for the z88dk textio, which has getchr() and setclr(): the output is trs80gp's printer copy (see trs80gp-output.c),
 * of a TRS-80 screen of 64 columns, and the exit status the number of the first screen read-back check that fails.
 */
// the llvm16 programs for its 32-bit floats, which the profiles with floats run (the z80 ones, through z88dk's math32 and
// the exact text conversions of z80-float.c): the counterpart of the 64-bit float printing program
private val float32Programs = mapOf(
    "floats printing, conversion to and from strings, and random numbers, with 32-bit floats" to OutputProgram("""
%import textio
%import floats
%zeropage basicsafe

main {
    sub start() {
        float[] values = [0.0, -0.0, 1.0, -1.5, 0.1, 3.1415927, 100.0, 1234567.0, 9999999.0, 10000000.0, 0.001, 0.0009999, 1.0e-5,
                          12345678000.0, 1.0e23, 2.0e-3, 3.4028234e38, 1.1754944e-38, 0.3, 2.0/3.0, 1.0e30, -123.456e-10]
        ubyte i
        for i in 0 to len(values)-1 {
            txt.print_f(values[i])
            txt.chrout(' ')
            txt.print_bool(floats.parse(floats.tostr(values[i])) == values[i])
            txt.nl()
        }
        txt.print(floats.tostr(floats.parse(" 1 2.5e1xyz")))
        txt.nl()
        txt.print_f(floats.parse("1e"))
        txt.nl()
        txt.print_f(floats.parse(""))
        txt.nl()
        txt.print_f(floats.parse("-.5"))
        txt.nl()
        floats.rndseed(1.234)
        float r1 = floats.rnd()
        float r2 = floats.rnd()
        txt.print_bool(r1 >= 0.0 and r1 < 1.0 and r2 >= 0.0 and r2 < 1.0 and r2 != r1)
        txt.nl()
    }
}""", "0.0 true\n-0.0 true\n1.0 true\n-1.5 true\n0.1 true\n3.1415927 true\n100.0 true\n1234567.0 true\n9999999.0 true\n1.0E7 true\n" +
        "0.001 true\n9.999E-4 true\n1.0E-5 true\n1.2345678E10 true\n1.0E23 true\n0.002 true\n3.4028235E38 true\n1.1754944E-38 true\n" +
        "0.3 true\n0.6666667 true\n1.0E30 true\n-1.23456E-8 true\n125.0\n0.0\n0.0\n-0.5\ntrue\n")
)

// sys.outp and sys.inp on trs80gp's emulator extension port, which reads 1 after function 255 is written to it
private val trs80gpPortProgram = "sys.inp and sys.outp on trs80gp's extension port" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        sys.outp($47, 255)
        txt.print_ub(sys.inp($47))
        txt.nl()
    }
}""", "1\n")

// diskio.last_drive() in trs80gp, whose test runs have a writable disk in drive 1: the DOS searches the drives for a name
// without one, and creates a file on the first drive it can write to
private val trs80gpLastDriveProgram = "diskio.last_drive gives the drive that the DOS found or created the file on" to OutputProgram("""
%import textio
%import diskio
%zeropage basicsafe

main {
    sub start() {
        print_drive()
        void diskio.f_open_w("lastdrv/txt:1")
        void diskio.f_write("drive", 5)
        diskio.f_close_w()
        print_drive()
        void diskio.f_open("lastdrv/txt")
        diskio.f_close()
        print_drive()
        void diskio.f_open_w("lastdrv0/txt")
        diskio.f_close_w()
        print_drive()
        void diskio.f_open("missing/txt")
        print_drive()
        void diskio.f_open("lastdrv/txt:1")
        diskio.f_close()
        print_drive()
        txt.nl()
        diskio.delete("lastdrv/txt:1")
        diskio.delete("lastdrv0/txt")
    }

    sub print_drive() {
        txt.print_ub(diskio.last_drive())
        txt.spc()
    }
}""", "255 1 1 0 255 1 \n")

// sys.ticks() in trs80gp, measured against the DOS's own 30 Hz counter: 002CH under TRSDOS 6 and LS-DOS 6, the
// countdown at 4216H under LDOS on the Model III
private val trs80gpTicksProgram = "sys.ticks counts two for each tick of the DOS's 30 Hz clock" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        uword changes = 0
        ubyte last = @($4216)
        uword t0 = sys.ticks()
        while changes < 150 {
            if @($4216) != last {
                last = @($4216)
                changes++
            }
        }
        uword elapsed = sys.ticks() - t0
        if elapsed >= 296 and elapsed <= 304
            txt.print("ok")
        else
            txt.print_uw(elapsed)
        txt.nl()
    }
}""", "ok\n")
private val trs80gpM4TicksProgram = "sys.ticks counts two for each tick of the DOS's 30 Hz clock" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        uword changes = 0
        ubyte last = @($002c)
        uword t0 = sys.ticks()
        while changes < 150 {
            if @($002c) != last {
                last = @($002c)
                changes++
            }
        }
        uword elapsed = sys.ticks() - t0
        if elapsed >= 296 and elapsed <= 304
            txt.print("ok")
        else
            txt.print_uw(elapsed)
        txt.nl()
    }
}""", "ok\n")

// sys.wait() under LDOS on the Model III, which counts the ticks of sys.ticks()
private val trs80gpWaitProgram = "sys.wait waits by the clock of sys.ticks" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        uword t0 = sys.ticks()
        sys.wait(60)
        uword elapsed = sys.ticks() - t0
        if elapsed >= 60 and elapsed <= 63
            txt.print("ok")
        else
            txt.print_uw(elapsed)
        txt.nl()
    }
}""", "ok\n")

private val z88dkTextioPrograms = mapOf(
    trs80gpPortProgram,
    trs80gpTicksProgram,
    trs80gpWaitProgram,
    trs80gpLastDriveProgram,
    "the z88dk textio routines" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        txt.cls()
        txt.print("HELLO")
        txt.nl()
        txt.chrout('A')
        txt.spc()
        txt.print_ub(200)
        txt.spc()
        txt.print_uw(54321)
        txt.nl()
        txt.plot(10, 5)
        txt.print("AT")
        txt.rvs_on()
        txt.print("R")
        txt.rvs_off()
        txt.setchr(0, 8, 'X')
        txt.setchr(txt.width() - 1, 8, 'Y')
        txt.color(2)
        txt.print("C")
        txt.setclr(10, 5, 3)
        txt.plot(0, 10)
        txt.print("READ ")
        txt.chrout(txt.getchr(0, 0))
        txt.chrout(txt.getchr(4, 1))
        txt.chrout(txt.getchr(10, 5))
        txt.chrout(txt.getchr(12, 5))
        txt.chrout(txt.getchr(13, 5))
        txt.chrout(txt.getchr(0, 8))
        txt.nl()
        sys.exit(check())
    }

    sub check() -> ubyte {
        if txt.getchr(0, 0) != 'H'
            return 1
        if txt.getchr(4, 0) != 'O'
            return 2
        if txt.getchr(0, 1) != 'A'
            return 3
        if txt.getchr(2, 1) != '2'
            return 4
        if txt.getchr(10, 1) != '1'
            return 5
        if txt.getchr(10, 5) != 'A' or txt.getchr(11, 5) != 'T'
            return 6
        if txt.getchr(12, 5) != 'R'
            return 7
        ; setchr() put the cursor back
        if txt.getchr(13, 5) != 'C'
            return 8
        if txt.getchr(0, 8) != 'X'
            return 9
        if txt.getchr(txt.width() - 1, 8) != 'Y'
            return 10
        if txt.getchr(5, 10) != 'H' or txt.getchr(10, 10) != 'X'
            return 11
        if txt.width() < 32 or txt.width() > 80 or txt.height() < 16 or txt.height() > 25
            return 12
        return 0
    }
}""", "{12}HELLO\nA 200 54321\n{22,37,42}AT{27,112}R{27,113}{22,40,32}X{22,37,45}{22,40,95}Y{22,37,45}{16,34}C{22,37,42}{16,35}A{16,34}" +
        "{22,37,46}{22,42,32}READ H0ARCX\n")
)

/**
 * Programs for the trs80m4 textio of the Model 4: the expected output is the console output that trs80gp's printer copy
 * shows (plot() and setchr() go to the screen directly, so they aren't in it), and the exit status the number of the
 * first screen read-back check that fails.
 */
private val trs80m4TextioPrograms = mapOf(
    trs80gpLastDriveProgram,
    trs80gpM4TicksProgram,
    trs80gpPortProgram,
    "the trs80m4 textio routines" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        txt.cls()
        txt.print("HELLO")
        txt.nl()
        txt.chrout('A')
        txt.spc()
        txt.print_ub(200)
        txt.nl()
        txt.plot(10, 5)
        txt.print("AT")
        txt.rvs_on()
        txt.print("R")
        txt.rvs_off()
        txt.print("N")
        txt.setchr(0, 8, 'X')
        txt.setchr(txt.width() - 1, 23, 'Y')
        txt.plot(0, 10)
        txt.column(4)
        txt.print("COL")
        col, row = txt.get_cursor()
        txt.cursor_off()
        txt.cursor_on()
        txt.nl()
        sys.exit(check())
    }

    ubyte col
    ubyte row

    sub check() -> ubyte {
        if txt.getchr(0, 0) != 'H' or txt.getchr(4, 0) != 'O'
            return 1
        if txt.getchr(0, 1) != 'A' or txt.getchr(2, 1) != '2'
            return 2
        if txt.getchr(10, 5) != 'A' or txt.getchr(11, 5) != 'T'
            return 3
        ; reverse video sets bit 7
        if txt.getchr(12, 5) != ('R' | $80) or txt.getchr(13, 5) != 'N'
            return 4
        if txt.getchr(0, 8) != 'X' or txt.getchr(79, 23) != 'Y'
            return 5
        if txt.getchr(4, 10) != 'C' or txt.getchr(0, 10) != ' '
            return 6
        if txt.width() != 80 or txt.height() != 24 or txt.getchr(80, 0) != 255
            return 7
        ; no key is waiting
        if txt.getkey() != 0
            return 8
        if col != 7 or row != 10
            return 9
        return 0
    }
}""", "{12}HELLO\nA 200\nAT{16}R{17}NCOL{15}{14}\n"),

    // the full listing depends on the files of trs80gp's boot disk; directory_dirs() reads it all and prints nothing
    "diskio.chdir makes a drive current, for the directory and file names without a drive" to OutputProgram("""
%import textio
%import diskio
%zeropage basicsafe

main {
    sub start() {
        show()
        diskio.chdir(":1")
        show()
        txt.print_bool(diskio.save("zzcd.bin", $3000, 10))
        txt.spc()
        txt.print_ub(diskio.last_drive())
        txt.nl()
        diskio.chdir(":0")
        show()
        txt.print_bool(diskio.exists("zzcd.bin"))
        txt.nl()
        diskio.chdir("")
        show()
        txt.print_bool(diskio.exists("zzcd.bin"))
        txt.nl()
        diskio.chdir(":5")
        show()
        diskio.chdir(":1")
        diskio.delete("zzcd.bin")
        txt.print_ub(diskio.status_code())
        txt.spc()
        txt.print_bool(diskio.exists("zzcd.bin:1"))
        txt.nl()
    }

    sub show() {
        txt.print_ub(diskio.status_code())
        txt.print(" [")
        txt.print(diskio.curdir())
        txt.print("]\n")
    }
}""", "0 []\n0 [:1]\ntrue 1\n0 [:0]\nfalse\n0 []\ntrue\n1 []\n0 false\n"),

    "diskio directory_dirs of a drive, which has no subdirectories" to OutputProgram("""
%import textio
%import diskio
%zeropage basicsafe

main {
    sub start() {
        txt.print_bool(diskio.save("zzlist.bin", $3000, 300))
        txt.spc()
        txt.print_bool(diskio.directory_dirs())
        txt.nl()
        diskio.delete("zzlist.bin")
    }
}""", "true true\n")
)

/**
 * Programs for the coco textio, which has getchr(), setclr() and inverse_mode: the exit status is the number of the first
 * screen read-back check that fails, and they are only linked (they were checked by hand in XRoar).
 */
// the c64 textio, only built here: x64sc, which runs mos-c64 programs, opens a window
private val c64TextioPrograms = mapOf(
    "the c64 textio routines" to """
%import textio
%zeropage basicsafe

main {
    sub start() {
        txt.fill_screen('.', 11)
        txt.clear_screen()
        txt.color(1)
        txt.print("Hello, C64!")
        txt.nl()
        txt.rvs_on()
        txt.print("reverse")
        txt.rvs_off()
        txt.plot(10, 5)
        txt.column(30)
        txt.setcc(0, 10, 'X', 2)
        txt.setclr(1, 10, 5)
        txt.print_ub(txt.getchr(0, 10))
        txt.print_ub(txt.width())
        txt.print_ub(txt.height())
        txt.home()
        txt.bell()
        sys.set_irqd()
        sys.wait(1)
        sys.clear_irqd()
        sys.waitvsync()
        void txt.getkey()
    }
}"""
)

private val cocoTextioPrograms = mapOf(
    "the coco textio routines" to """
%import textio
%zeropage basicsafe

main {
    sub start() {
        txt.cls()
        txt.print("HELLO")
        txt.nl()
        txt.chrout('A')
        txt.spc()
        txt.print_ub(200)
        txt.spc()
        txt.print_uw(54321)
        txt.nl()
        txt.plot(10, 5)
        txt.print("AT")
        txt.rvs_on()
        txt.print("R1")
        txt.rvs_off()
        txt.setchr(0, 8, 'X')
        txt.setchr(txt.width() - 1, 8, 'y')
        txt.color(2)
        txt.print("C")
        txt.setclr(10, 5, 3)
        txt.plot(0, 10)
        txt.print("READ ")
        txt.chrout(txt.getchr(0, 0))
        txt.chrout(txt.getchr(4, 1))
        txt.chrout(txt.getchr(10, 5))
        txt.chrout(txt.getchr(12, 5))
        txt.chrout(txt.getchr(14, 5))
        txt.chrout(txt.getchr(0, 8))
        txt.nl()
        txt.print("lower ")
        txt.print_ub(txt.width())
        txt.chrout('x')
        txt.print_ub(txt.height())
        txt.nl()
        ubyte result = check()
        if result == 0 {
            txt.plot(31, 15)
            txt.rvs_on()
            txt.print("Z")
            txt.rvs_off()
            result = scrolled()
        }
        txt.print("RESULT ")
        txt.print_ub(result)
        txt.nl()
        sys.exit(result)
    }

    sub check() -> ubyte {
        if txt.getchr(0, 0) != 'H'
            return 1
        if txt.getchr(4, 0) != 'O'
            return 2
        if txt.getchr(0, 1) != 'A'
            return 3
        if txt.getchr(2, 1) != '2'
            return 4
        if txt.getchr(10, 1) != '1'
            return 5
        if txt.getchr(10, 5) != 'A' or txt.getchr(11, 5) != 'T'
            return 6
        ; inverse R reads back as r, an inverse digit as the digit
        if txt.getchr(12, 5) != 'r' or txt.getchr(13, 5) != '1'
            return 7
        if @(txt.SCREEN + 5*32 + 12) != $12 or @(txt.SCREEN + 5*32 + 13) != $31
            return 8
        ; setchr() put the cursor back
        if txt.getchr(14, 5) != 'C'
            return 9
        if txt.getchr(0, 8) != 'X'
            return 10
        if txt.getchr(txt.width() - 1, 8) != 'y' or @(txt.SCREEN + 8*32 + 31) != $19
            return 11
        if txt.getchr(5, 10) != 'H' or txt.getchr(10, 10) != 'X'
            return 12
        if txt.width() != 32 or txt.height() != 16
            return 13
        return 0
    }

    sub scrolled() -> ubyte {
        ; the inverse Z at the last cell scrolled the screen up by one line
        if txt.getchr(0, 10) != 'l' or txt.getchr(5, 9) != 'H' or txt.getchr(31, 14) != 'z' or @(txt.SCREEN + 14*32 + 31) != $1a
            return 14
        if peekw(txt.CURPOS) != txt.SCREEN + 15*32
            return 15
        return 0
    }
}"""
)

/**
 * Programs for txt.getkey() and txt.waitkey(), which only the llvm16 textios have: they read [keyboardInput] where the
 * console is stdin, and are only linked for the other profiles.
 */
private val keyboardPrograms = mapOf(
    "getkey, waitkey and line input" to """
%import textio
%zeropage basicsafe

main {
    ubyte[11] buffer

    sub start() {
        txt.print_ub(txt.getkey())
        txt.nl()
        txt.print_ub(txt.waitkey())
        txt.chrout(' ')
        txt.print_ub(txt.waitkey())
        txt.nl()
        txt.print_ub(txt.input_line(buffer, 10))
        txt.chrout(':')
        txt.print(buffer)
        txt.nl()
        txt.print_ub(txt.waitkey())
        txt.chrout(' ')
        txt.print_ub(txt.waitkey())
        txt.nl()
    }
}"""
)

private const val keyboardInput = "ABhello world!\nZ"

// getkey can't poll stdin, so it gives 0; at the end of the input waitkey gives 0
private const val keyboardOutput = "0\n65 66\n10:hello worl\n90 0\n"

// on CP/M getkey polls with BDOS function 6, so it gets the first key of the input; at its end tnylpo gives ^Z (26)
private const val cpmKeyboardOutput = "65\n66 104\n10:ello world\n90 26\n"

private val outputPrograms = mapOf(
    "direct struct variables: initializers, fields, copies, address-of in initializer data and a local struct type" to OutputProgram("""
%import textio
%zeropage basicsafe
%option no_sysinit
main {
    struct Point { ubyte x  uword y }
    struct Node { ^^Node next  uword value }
    struct Big { long l  float f  ^^Point pp }
    Point global_point = [7, 1000]
    Point g2 = Point:[2, 200]
    Point target
    Node first
    Node second
    Point p1 = [1, 11]
    Point p2 = [2, 22]
    ^^Point[] ptrs = [&&p1, &&p2]
    Big big = [123456, 1.5, &&p2]
    sub start() {
        Point local_point = [3, 3000]
        local_point.x = 9
        global_point.y = 66
        txt.print_ub(local_point.x) txt.spc() txt.print_uw(local_point.y) txt.spc() txt.print_uw(global_point.y) txt.spc() txt.print_uw(g2.y) txt.nl()
        target = global_point
        target.x = 99
        txt.print_ub(global_point.x + target.x) txt.spc() txt.print_uw(target.y) txt.nl()
        first.next = &second
        second.value = 42
        txt.print_uw(first.next.value) txt.spc()
        first.next.value = 77
        txt.print_uw(second.value) txt.nl()
        txt.print_uw(ptrs[0].y) txt.spc() txt.print_uw(ptrs[1].y) txt.spc()
        ^^Point pp = &p1
        pp.y = 555
        txt.print_uw(p1.y) txt.nl()
        txt.print_l(big.l) txt.spc() txt.print_uw(big.pp.y) txt.spc()
        big.l += 1
        txt.print_l(big.l) txt.nl()
        struct Inner { uword a  ubyte b }
        Inner ii = [100, 20]
        ii.a = 300
        ii.b++
        txt.print_uw(ii.a) txt.spc() txt.print_ub(ii.b) txt.nl()
    }
}""", "9 3000 66 200\n106 66\n42 77\n11 22 555\n123456 22 123457\n300 21\n"),

    "fields of direct struct variables: zero, in-place changes, values pointer fields point to, swaps in nested scopes" to OutputProgram("""
%import textio
%zeropage basicsafe
%option no_sysinit
main {
    struct Node { ubyte val  word w  ^^Node next  ^^ubyte bp  ^^uword wp  bool flag  long l  ubyte[4] arr }
    struct Pair { ubyte x  word y  long z }
    Node p
    Node q
    Pair a = [1, -2, 100000]
    Pair b = [3, -4, 200000]
    ubyte[2] bytes = [11, 22]
    uword[3] @nosplit words = [1000, 2000, 3000]
    sub show(^^Pair pair) {
        txt.print_ub(pair.x) txt.spc() txt.print_w(pair.y) txt.spc() txt.print_l(pair.z) txt.nl()
    }
    sub start() {
        p.val = 250
        p.w = -300
        p.next = &&q
        p.bp = &bytes
        p.wp = &words
        p.flag = true
        p.l = 123456
        q.val = 77
        p.bp^^ = 55
        p.bp^^ ++
        p.wp^^ = 1234
        p.wp^^ -= 5
        txt.print_ub(bytes[0]) txt.spc() txt.print_uw(words[0]) txt.spc() txt.print_bool(p.bp == &bytes) txt.nl()
        p.bp++
        p.wp += 2
        p.wp--
        txt.print_ub(@(p.bp)) txt.spc() txt.print_uw(peekw(p.wp)) txt.nl()
        p.val++
        p.w -= 2
        p.l += 2
        p.l <<= 1
        p.next.val++
        p.arr[1] = 6
        p.arr[1] += 3
        p.flag = not p.flag
        txt.print_ub(p.val) txt.spc() txt.print_w(p.w) txt.spc() txt.print_l(p.l) txt.spc() txt.print_ub(q.val) txt.spc()
        txt.print_ub(p.arr[1]) txt.spc() txt.print_bool(p.flag) txt.nl()
        p.val = 0
        p.w = 0
        p.l = 0
        p.next = 0
        txt.print_ub(p.val) txt.spc() txt.print_w(p.w) txt.spc() txt.print_l(p.l) txt.spc() txt.print_bool(p.next == 0) txt.nl()
        repeat 3 {
            swap(a, b)
        }
        show(&&a)
        if p.val == 0
            swap(b, a)
        show(&&a)
    }
}""", "56 1229 true\n22 2000\n251 -302 246916 78 9 false\n0 0 0 true\n3 -4 200000\n1 -2 100000\n"),

    "the address of an element of an array field through a struct pointer" to OutputProgram("""
%import textio
%zeropage basicsafe
%option no_sysinit

main {
    struct Map {
        uword rows
        ubyte[4] flags
        uword[3] words
    }
    ubyte[16] storage

    sub start() {
        ^^Map m = &storage
        ubyte i
        for i in 0 to 3
            m.flags[i] = i + 1
        m.words[2] = 1234
        ubyte @shared two = 2
        ^^ubyte p = &m.flags[2]
        ^^ubyte q = &m.flags[two]
        ^^uword w = &m.words[two]
        txt.print_ub(p[0])
        txt.spc()
        txt.print_ub(p[1])
        txt.spc()
        txt.print_ub(q[1])
        txt.spc()
        txt.print_uw(w^^)
        txt.nl()
    }
}""", "3 4 4 1234\n"),

    "for loops over a str parameter, with a local and a qualified loop variable" to OutputProgram("""
%import textio
%zeropage basicsafe
%option no_sysinit

main {
    sub start() {
        count("hello, world")
        count("")
        ^^ubyte p = "pointer"
        count(p)
        qualified("abc")
    }
    sub count(str s) {
        ubyte n = 0
        ubyte sum = 0
        ubyte c
        for c in s {
            n++
            sum += c
        }
        txt.print_ub(n)
        txt.spc()
        txt.print_ub(sum)
        txt.nl()
    }
    sub qualified(str s) {
        uword sum = 0
        for cx16.r0L in s
            sum += cx16.r0L
        txt.print_uw(sum)
        txt.nl()
    }
}""", "12 136\n0 0\n7 1\n294\n"),

    "byte data with 0 before a digit (z88dk-z80asm reads \\0001 as one byte)" to OutputProgram("""
%import textio
%zeropage basicsafe
%option no_sysinit

main {
    ubyte[] data = [$11, $00, $31, $01, $00, $37, $02, $00, $38, $03, $00, $00, $30, $04]
    sub start() {
        ubyte i
        for i in 0 to len(data) - 1 {
            txt.print_ubhex(data[i], false)
            txt.spc()
        }
        txt.nl()
    }
}""", "11 00 31 01 00 37 02 00 38 03 00 00 30 04 \n"),

    "text output" to OutputProgram("""
%import textio
%import syslib
%zeropage basicsafe

main {
    sub start() {
        txt.print("Hello from Prog8 LLVM!\n")
        txt.chrout('X')
        txt.spc()
        txt.chrout('Y')
        txt.nl()
        txt.print("")
        txt.print("multi")
        txt.print("ple\n")
        txt.rvs_on()
        txt.print("reverse")
        txt.rvs_off()
        txt.color(2)
        txt.home()
        txt.plot(4, 2)
        txt.bell()
        txt.nl()
    }
}""", "Hello from Prog8 LLVM!\nX Y\nmultiple\n\u001b[7mreverse\u001b[0m\u001b[32m\u001b[H\u001b[2;4H\u0007\n",
        z88dkConsoleOutput = "Hello from Prog8 LLVM!\nX Y\nmultiple\n{27,112}reverse{27,113}{16,34}{22,32,32}{22,34,36}\n",
        trs80m4ConsoleOutput = "Hello from Prog8 LLVM!\nX Y\nmultiple\n{16}reverse{17}{28}\n"),

    "number formatting" to OutputProgram($$"""
%import textio
%zeropage basicsafe

main {
    long @shared minimum = -2147483648

    sub start() {
        txt.print_ub(255)
        txt.spc()
        txt.print_uw(65535)
        txt.spc()
        txt.print_i32(-123456)
        txt.spc()
        txt.print_ubhex($fa, true)
        txt.spc()
        txt.print_ubbin(%10101010, true)
        txt.nl()
        txt.print_ub0(7)
        txt.spc()
        txt.print_uw0(42)
        txt.spc()
        txt.print_b(-128)
        txt.spc()
        txt.print_w(-32768)
        txt.spc()
        txt.print_l(minimum)
        txt.spc()
        txt.print_u32(-1)
        txt.nl()
        txt.print_uwhex($beef, false)
        txt.spc()
        txt.print_uwbin($8001, false)
        txt.spc()
        txt.print_ulhex($12345678, true)
        txt.spc()
        txt.print_bool(true)
        txt.spc()
        txt.print_bool(false)
        txt.spc()
        txt.print(conv.str_uw(1000))
        txt.nl()
    }
}""", $$"255 65535 -123456 $fa %10101010\n007 00042 -128 -32768 -2147483648 4294967295\nbeef 1000000000000001 $12345678 true false 1000\n"),

    "quad number formatting" to OutputProgram($$"""
%import textio
%zeropage basicsafe

main {
    uquad @shared uzero = 0
    uquad @shared uone = 1
    uquad @shared unines = 9999999999999999999 as uquad
    uquad @shared uten19 = 10000000000000000000
    uquad @shared umax = sys.MAX_UQUAD
    quad @shared qzero = 0
    quad @shared qminus1 = -1
    quad @shared qbig = -5000000000
    quad @shared qmin = sys.MIN_QUAD
    quad @shared qmax = sys.MAX_QUAD
    uquad @shared pattern = $fedc_ba98_7654_3210
    uquad @shared topbit = $8000_0000_0000_0001

    sub start() {
        txt.print_u64(uzero)
        txt.spc()
        txt.print_u64(uone)
        txt.spc()
        txt.print_uq(unines)
        txt.spc()
        txt.print_uq(uten19)
        txt.spc()
        txt.print_u64(umax)
        txt.nl()
        txt.print_i64(qzero)
        txt.spc()
        txt.print_i64(qminus1)
        txt.spc()
        txt.print_q(qbig)
        txt.spc()
        txt.print_q(qmin)
        txt.spc()
        txt.print_i64(qmax)
        txt.nl()
        txt.print_uqhex(uone)
        txt.spc()
        txt.print_uqhex(pattern)
        txt.spc()
        txt.print_uqhex(umax)
        txt.nl()
        txt.print_uqbin(uone)
        txt.nl()
        txt.print_uqbin(topbit)
        txt.nl()
        txt.print_uqbin(umax)
        txt.nl()
        txt.print(conv.str_u64(umax))
        txt.spc()
        txt.print(conv.str_uq(uten19))
        txt.spc()
        txt.print(conv.str_i64(qmin))
        txt.spc()
        txt.print(conv.str_q(qbig))
        txt.spc()
        txt.print(conv.str_uqhex(topbit))
        txt.spc()
        txt.print(conv.str_uqbin(pattern))
        txt.nl()
        txt.print_ub(sys.SIZEOF_QUAD)
        txt.spc()
        txt.print_ub(sys.SIZEOF_UQUAD)
        txt.spc()
        txt.print_u64(sys.MIN_UQUAD)
        txt.nl()
    }
}""", "0 1 9999999999999999999 10000000000000000000 18446744073709551615\n" +
        "0 -1 -5000000000 -9223372036854775808 9223372036854775807\n" +
        "0000000000000001 fedcba9876543210 ffffffffffffffff\n" +
        "0".repeat(63) + "1\n" + "1" + "0".repeat(62) + "1\n" + "1".repeat(64) + "\n" +
        "18446744073709551615 10000000000000000000 -9223372036854775808 -5000000000 8000000000000001 " +
        "1111111011011100101110101001100001110110010101000011001000010000\n" +
        "8 8 0\n"),

    "quad values computed and printed with textio, syslib and conv" to OutputProgram($$"""
%import textio
%import syslib
%import conv
%zeropage basicsafe

main {
    ubyte @shared firstfib = 90
    uquad @shared one = 1
    uquad @shared umax = sys.MAX_UQUAD
    uquad @shared pattern = $1234_5678_9abc_def0
    quad @shared seven = 7
    quad @shared factor = -1000
    quad @shared small = 1234567
    quad @shared big = 5001234567
    quad @shared step = 2000000000
    quad @shared qmin = sys.MIN_QUAD
    quad @shared qmax = sys.MAX_QUAD
    ubyte @shared ubig = 200
    uword @shared wbig = 65000
    byte @shared bneg = -56
    long @shared lmin = -2147483648
    ubyte @shared halfbits = 32
    ubyte[7] @shared exponents = [0, 1, 31, 32, 33, 62, 63]

    sub start() {
        factorials()
        fibonacci()
        signed_values()
        mixed_types()
        powers_of_two()
        bit_patterns()
        conversions()
    }

    sub factorials() {
        uquad product = one
        ubyte n = 0
        repeat {
            txt.print_ub(n)
            txt.print("! = ")
            txt.print_u64(product)
            txt.nl()
            n++
            if product > umax / n
                break
            product *= n
        }
    }

    sub fibonacci() {
        uquad previous = 0
        uquad current = one
        uquad following
        ubyte n = 1
        while previous <= umax - current {
            following = previous + current
            previous = current
            current = following
            n++
            if n >= firstfib {
                txt.print("F(")
                txt.print_ub(n)
                txt.print(") = ")
                txt.print_uq(current)
                txt.nl()
            }
        }
        txt.print_q((current as quad))
        txt.spc()
        txt.print_u64(previous + current)
        txt.nl()
    }

    sub signed_values() {
        quad value = seven
        txt.print_q(value)
        repeat 6 {
            value *= factor
            txt.spc()
            txt.print_q(value)
        }
        txt.nl()

        value = big
        repeat {
            txt.print_i64(value)
            if value < -step
                break
            txt.spc()
            value -= step
        }
        txt.nl()

        value = small - big
        txt.print_i64(value)
        txt.spc()
        txt.print_i64(value / seven)
        txt.spc()
        txt.print_i64(value % seven)
        txt.spc()
        txt.print_i64(-value)
        txt.nl()

        txt.print_q(qmin)
        txt.spc()
        txt.print_q(qmax)
        txt.spc()
        txt.print_q(qmin + 1)
        txt.spc()
        txt.print_q(qmin + qmax)
        txt.spc()
        txt.print_q(qmin + qmax + 1)
        txt.nl()

        txt.print_i64(qmax + 1)
        txt.spc()
        txt.print_i64(qmin - 1)
        txt.spc()
        txt.print_i64(-qmin)
        txt.spc()
        txt.print_i64(qmin >> 1)
        txt.spc()
        txt.print_i64(qmin >> 63)
        txt.nl()
    }

    sub mixed_types() {
        uquad unsignedwide = ubig
        quad signedwide = bneg
        txt.print_u64(unsignedwide)
        txt.spc()
        txt.print_u64(wbig)
        txt.spc()
        txt.print_q(signedwide)
        txt.spc()
        txt.print_q(lmin)
        txt.spc()
        txt.print_l((big as long))
        txt.spc()
        txt.print_q(big + lmin)
        txt.spc()
        txt.print_q(big * bneg)
        txt.nl()
    }

    sub powers_of_two() {
        ubyte exponent
        uquad power
        for exponent in exponents {
            power = one << exponent
            txt.print("2^")
            txt.print_ub(exponent)
            txt.print(" = ")
            txt.print_u64(power)
            txt.spc()
            txt.print_uqhex(power)
            txt.spc()
            txt.print_uqhex(power - 1)
            txt.nl()
        }
    }

    sub bit_patterns() {
        uquad highmask = umax << halfbits
        show(highmask)
        show(pattern)
        show(~pattern)
        show(one << (sys.SIZEOF_UQUAD * 8 - 1))
        show(umax + 1)
        show(umax)
        txt.print_uqhex(pattern & highmask)
        txt.spc()
        txt.print_uqhex(pattern | ~highmask)
        txt.spc()
        txt.print_uqhex(pattern ^ highmask)
        txt.spc()
        txt.print_uqhex(pattern >> 4)
        txt.spc()
        txt.print_uqhex((pattern << halfbits) | (pattern >> halfbits))
        txt.nl()
    }

    sub show(uquad value) {
        txt.print_uqhex(value)
        txt.spc()
        txt.print_uqbin(value)
        txt.nl()
    }

    sub conversions() {
        uquad lowhalf = pattern & (umax >> halfbits)
        uquad highhalf = pattern >> halfbits
        txt.print(conv.str_u64(umax / 10))
        txt.spc()
        txt.print(conv.str_uq(umax % 10))
        txt.spc()
        txt.print(conv.str_i64(qmin / 10))
        txt.spc()
        txt.print(conv.str_q(qmin % 10))
        txt.nl()
        txt.print(conv.str_uqhex(highhalf * lowhalf))
        txt.spc()
        txt.print(conv.str_u64(highhalf * lowhalf))
        txt.nl()
        txt.print(conv.str_uqbin(pattern + pattern))
        txt.nl()
        txt.print_ub(length(conv.str_u64(umax)))
        txt.spc()
        txt.print_ub(length(conv.str_i64(qmin)))
        txt.spc()
        txt.print_ub(length(conv.str_uqhex(one)))
        txt.spc()
        txt.print_ub(length(conv.str_uqbin(one)))
        txt.nl()
    }

    sub length(str text) -> ubyte {
        ubyte count = 0
        while text[count] != 0
            count++
        return count
    }
}""", """0! = 1
1! = 1
2! = 2
3! = 6
4! = 24
5! = 120
6! = 720
7! = 5040
8! = 40320
9! = 362880
10! = 3628800
11! = 39916800
12! = 479001600
13! = 6227020800
14! = 87178291200
15! = 1307674368000
16! = 20922789888000
17! = 355687428096000
18! = 6402373705728000
19! = 121645100408832000
20! = 2432902008176640000
F(90) = 2880067194370816120
F(91) = 4660046610375530309
F(92) = 7540113804746346429
F(93) = 12200160415121876738
-6246583658587674878 1293530146158671551
7 -7000 7000000 -7000000000 7000000000000 -7000000000000000 7000000000000000000
5001234567 3001234567 1001234567 -998765433 -2998765433
-5000000000 -714285714 -2 5000000000
-9223372036854775808 9223372036854775807 -9223372036854775807 -1 0
-9223372036854775808 9223372036854775807 -9223372036854775808 -4611686018427387904 -1
200 65000 -56 -2147483648 706267271 2853750919 -280069135752
2^0 = 1 0000000000000001 0000000000000000
2^1 = 2 0000000000000002 0000000000000001
2^31 = 2147483648 0000000080000000 000000007fffffff
2^32 = 4294967296 0000000100000000 00000000ffffffff
2^33 = 8589934592 0000000200000000 00000001ffffffff
2^62 = 4611686018427387904 4000000000000000 3fffffffffffffff
2^63 = 9223372036854775808 8000000000000000 7fffffffffffffff
ffffffff00000000 1111111111111111111111111111111100000000000000000000000000000000
123456789abcdef0 0001001000110100010101100111100010011010101111001101111011110000
edcba9876543210f 1110110111001011101010011000011101100101010000110010000100001111
8000000000000000 1000000000000000000000000000000000000000000000000000000000000000
0000000000000000 0000000000000000000000000000000000000000000000000000000000000000
ffffffffffffffff 1111111111111111111111111111111111111111111111111111111111111111
1234567800000000 12345678ffffffff edcba9879abcdef0 0123456789abcdef 9abcdef012345678
1844674407370955161 5 -922337203685477580 -8
0b00ea4e242d2080 792891155752493184
0010010001101000101011001111000100110101011110011011110111100000
20 20 16 64
"""),

    "memory routines and sys.exit" to OutputProgram($$"""
%import textio
%import syslib
%zeropage basicsafe

main {
    ubyte[8] source = [1, 2, 3, 4, 5, 6, 7, 8]
    ubyte[8] target
    uword[3] words

    sub start() {
        sys.memset(&target, len(target), $ee)
        print_target()
        sys.memcopy(&source, &target, 5)
        print_target()
        txt.print_b(sys.memcmp(&source, &target, 5))
        txt.spc()
        txt.print_b(sys.memcmp(&source, &target, 6))
        txt.spc()
        txt.print_b(sys.memcmp(&target, &source, 6))
        txt.nl()
        sys.memsetw(&words, len(words), $1234)
        txt.print_uwhex(words[0], false)
        txt.spc()
        txt.print_uwhex(words[2], false)
        txt.nl()
        sys.exit(0)
        txt.print("not reached\n")
    }

    sub print_target() {
        ubyte value
        for value in target {
            txt.print_ubhex(value, false)
            txt.spc()
        }
        txt.nl()
    }
}""", "ee ee ee ee ee ee ee ee \n01 02 03 04 05 ee ee ee \n0 -1 1\n1234 1234\n"),

    "sys.die" to OutputProgram("""
%import textio
%import syslib
%zeropage basicsafe

main {
    sub start() {
        txt.print("about to fail")
        sys.die(1, "error message")
        txt.print("not reached\n")
    }
}""", "about to fail\n\nPROGRAM DIED: error message\n", exitCode = 1),

    "console input" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    ubyte[81] buffer

    sub start() {
        txt.print_ub(txt.chrin())
        txt.nl()
        ^^ubyte name = txt.prompt("name? ")
        txt.print("hello ")
        txt.print(name)
        txt.print("!\n")
        txt.print_ub(txt.input_chars(buffer))
        txt.chrout(':')
        txt.print(buffer)
        txt.nl()
        txt.print(txt.readln())
        txt.nl()
        txt.print_ub(txt.input_chars(buffer))
        txt.nl()
        txt.print_ub(txt.chrin())
        txt.nl()
    }
}""", "65\nname? hello bc!\n5:World\nline two\n80\n0\n", input = "Abc\nWorld\r\nline two\n" + "x".repeat(90) + "\n"),

    "line input ends the program at the end of the input" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    ubyte[81] buffer

    sub start() {
        repeat {
            txt.print_ub(txt.input_chars(buffer))
            txt.nl()
        }
    }
}""", "3\n0\n4\n", input = "abc\n\nlast", exitCode = 1),

    "line input reports the end of the input with eof_exit false" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    ubyte[81] buffer

    sub start() {
        txt.eof_exit = false
        repeat {
            ubyte length = txt.input_chars(buffer)
            if txt.eof()
                break
            txt.print_ub(length)
            txt.nl()
        }
        txt.print_ub(txt.input_chars(buffer))
        txt.print_bool(txt.eof())
        txt.nl()
    }
}""", "3\n0\n4\n0true\n", input = "abc\n\nlast"),

    "on..goto and on..call with labels and routines, also with a computed index in a loop" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        ubyte @shared i
        for i in 0 to 4 {
            on i call (alpha, beta, alpha)
            on i+1 call (alpha, beta, gamma) else {
                txt.print("else ")
            }
            on i goto (zero, one)
            txt.print("past ")
            continue
zero:
            txt.print("zero ")
            continue
one:
            txt.print("one ")
        }
        txt.nl()
    }

    sub alpha() { txt.print("a ") }
    sub beta() { txt.print("b ") }
    sub gamma() { txt.print("g ") }
}""", "a b zero b g one a else past else past else past \n"),

    "a signed right shift of an array element at a constant index, and repeat 1" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    byte[3] barray
    word[3] warray
    word[3] @nosplit narray

    sub start() {
        byte @shared b = -128
        word @shared w = -32766
        barray[1] = b
        barray[1] >>= 1
        barray[2] = b
        barray[2] >>= 3
        warray[1] = w
        warray[1] >>= 1
        narray[1] = w
        narray[1] >>= 2
        txt.print_b(barray[1])
        txt.spc()
        txt.print_b(barray[2])
        txt.spc()
        txt.print_w(warray[1])
        txt.spc()
        txt.print_w(narray[1])
        txt.nl()
        ubyte @shared count = 0
        repeat 1 {
            count++
        }
        txt.print_ub(count)
        txt.nl()
    }
}""", "-64 -16 -16383 -8192\n1\n"),

    "recursive subroutines with only scalar locals and parameters" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        txt.print_uw(fib(20))
        txt.nl()
        txt.print_uw(ackermann(2, 3))
        txt.nl()
    }

    sub fib(ubyte n) -> uword {
        if n < 2
            return n
        uword a = fib(n - 1)
        uword b = fib(n - 2)
        return a + b
    }

    sub ackermann(uword m, uword n) -> uword {
        if m == 0
            return n + 1
        if n == 0
            return ackermann(m - 1, 1)
        return ackermann(m - 1, ackermann(m, n - 1))
    }
}""", "6765\n9\n"),

    "when with case bodies and an else body" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        ubyte @shared i
        for i in 0 to 9 {
            txt.print_ub(classify(i))
            txt.chrout(' ')
        }
        txt.nl()
    }

    sub classify(ubyte v) -> ubyte {
        ubyte r = 0
        when v {
            1 -> r = 11
            2 -> r = 23
            3 -> r = 37
            4 -> { r = 41  txt.chrout('!') }
            5 -> r = 59
            6 -> r = 61
            7 -> r = 73
            8 -> r = 89
            else -> r = 99
        }
        return r
    }
}""", "99 11 23 37 !41 59 61 73 89 99 \n"),

    "command line arguments" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    sub start() {
        uword count = sys.argc()
        txt.print_uw(count)
        txt.print(" arguments\n")
        uword index
        for index in 1 to count-1 {
            txt.print_uw(index)
            txt.print(": [")
            txt.print(sys.argv(index))
            txt.print("]\n")
        }
        if sys.argv(0) != ""
            txt.print("0: the program\n")
        txt.print("past the last one: [")
        txt.print(sys.argv(count))
        txt.print(sys.argv(65535))
        txt.print("]\n")
        sys.exit(lsb(count))
    }
}""", "4 arguments\n1: [--level=3]\n2: [two words]\n3: []\n0: the program\npast the last one: []\n", exitCode = 4,
        args = listOf("--level=3", "two words", "")),

    "sys.argc and sys.argv with a single argument" to OutputProgram("""
%import textio
%import syslib
%zeropage basicsafe

main {
    sub start() {
        uword count = sys.argc()
        if count < 1 {
            txt.print("no program name\n")
            sys.exit(1)
        }
        if sys.argv(0) == "" {
            txt.print("empty program name\n")
            sys.exit(2)
        }
        txt.print("argc=")
        txt.print_uw(count)
        ; the last two indices are past the arguments
        uword index
        for index in 1 to count + 1 {
            txt.print(" [")
            txt.print(sys.argv(index))
            txt.chrout(']')
        }
        txt.nl()
        if sys.argv(65535) != "" {
            txt.print("an argument past the end\n")
            sys.exit(3)
        }
    }
}""", "argc=2 [single] [] []\n", args = listOf("single")),

    "diskio writing, reading lines, seeking in and deleting a text file" to OutputProgram("""
%import textio
%import diskio
%import strings
%zeropage basicsafe

main {
    str filename = "lines.txt"
    ubyte[256] line
    ubyte[301] long_line

    sub start() {
        if not diskio.f_open_w(filename)
            sys.exit(1)
        write_line("first line")
        write_line("")
        write_line("third, after an empty one")
        if not diskio.f_write("no line end", 11)
            sys.exit(2)
        diskio.f_close_w()

        if not diskio.f_open(filename)
            sys.exit(3)
        ubyte length, status
        repeat {
            length, status = diskio.f_readline(&line)
            txt.print_ub(length)
            txt.spc()
            txt.print_ubhex(status, true)
            txt.print(" [")
            txt.print(&line)
            txt.print("]\n")
            if status != 0
                break
        }
        show_position()

        txt.print_bool(diskio.f_seek(12))
        txt.spc()
        length, status = diskio.f_readline(&line)
        txt.print(&line)
        txt.nl()
        show_position()
        txt.print_bool(diskio.f_seek(-1))
        txt.spc()
        show_position()
        txt.print_bool(diskio.f_seek(38))
        read_part(5)
        read_part(100)
        read_part(100)
        txt.spc()
        void diskio.f_seek(0)
        txt.print_l(diskio.f_read_all(&line) as long)
        txt.nl()
        diskio.f_close()

        ; a line of more than 255 characters continues in the next call
        sys.memset(&long_line, 300, 'x')
        long_line[300] = '\n'
        if not diskio.f_open_w("long.txt") or not diskio.f_write(&long_line, len(long_line))
            sys.exit(5)
        diskio.f_close_w()
        if not diskio.f_open("long.txt")
            sys.exit(6)
        txt.print("long line:")
        repeat 3 {
            length, status = diskio.f_readline(&line)
            txt.spc()
            txt.print_ub(length)
            txt.spc()
            txt.print_ubhex(status, true)
        }
        txt.nl()
        diskio.f_close()

        diskio.delete("long.txt")
        diskio.delete(filename)
        txt.print_bool(diskio.exists(filename))
        txt.spc()
        txt.print_bool(diskio.f_open(filename))
        txt.nl()
    }

    sub write_line(str text) {
        if not diskio.f_write(text, strings.length(text)) or not diskio.f_write("\n", 1)
            sys.exit(4)
    }

    sub read_part(uword size) {
        pointer count = diskio.f_read(&line, size)
        line[lsb(count)] = 0
        txt.spc()
        txt.print_l(count as long)
        txt.print(" [")
        txt.print(&line)
        txt.chrout(']')
    }

    sub show_position() {
        long position, size
        position, size = diskio.f_tell()
        txt.print_l(position)
        txt.chrout('/')
        txt.print_l(size)
        txt.nl()
    }
}""", $$"""10 $00 [first line]
0 $00 []
25 $00 [third, after an empty one]
11 $40 [no line end]
49/49
true third, after an empty one
38/49
false 38/49
true 5 [no li] 6 [ne end] 0 [] 49
long line: 255 $00 45 $00 0 $40
false false
"""),

    "diskio directories, renaming and deleting" to OutputProgram("""
%import textio
%import diskio
%zeropage basicsafe

main {
    sub start() {
        txt.print(last_name(diskio.curdir()))
        txt.spc()
        diskio.mkdir("subdir")
        diskio.chdir("subdir")
        txt.print(last_name(diskio.curdir()))
        txt.nl()
        void diskio.save_raw("first.txt", "data", 4)
        diskio.rename("first.txt", "second.txt")
        txt.print_bool(diskio.exists("first.txt"))
        txt.spc()
        txt.print_bool(diskio.exists("second.txt"))
        txt.nl()
        diskio.chdir("..")
        txt.print(last_name(diskio.curdir()))
        txt.spc()
        txt.print_bool(diskio.exists("subdir/second.txt"))
        txt.spc()
        ; a directory that isn't empty stays
        diskio.rmdir("subdir")
        txt.print_bool(diskio.exists("subdir/second.txt"))
        txt.spc()
        diskio.delete("subdir/second.txt")
        diskio.rmdir("subdir")
        txt.print_bool(diskio.exists("subdir/second.txt"))
        txt.spc()
        txt.print_bool(diskio.exists("subdir"))
        txt.nl()
    }

    sub last_name(pointer path) -> pointer {
        ; the part of the path after its last '/' (or '\\' on Windows)
        pointer name = path
        while @(path) != 0 {
            if @(path) == '/' or @(path) == '\\'
                name = path + 1
            path++
        }
        return name
    }
}""", "run subdir\nfalse true\nrun true true false false\n"),

    "diskio directory listings of the files and subdirectories, sorted by name" to OutputProgram("""
%import textio
%import diskio
%zeropage basicsafe

main {
    sub start() {
        diskio.mkdir("listing")
        diskio.chdir("listing")
        txt.print_bool(diskio.directory())
        txt.nl()
        void diskio.save_raw("zeta.txt", "hello", 5)
        void diskio.save_raw("alpha", "", 0)
        diskio.mkdir("beta")
        diskio.mkdir("Gamma")
        txt.print_bool(diskio.directory())
        txt.nl()
        void diskio.directory_dirs()
        txt.print("--\n")
        void diskio.directory_files()
        diskio.delete("zeta.txt")
        diskio.delete("alpha")
        diskio.rmdir("beta")
        diskio.rmdir("Gamma")
        diskio.chdir("..")
        diskio.rmdir("listing")
    }
}""", "true\ndir\tGamma\n0\talpha\ndir\tbeta\n5\tzeta.txt\ntrue\ndir\tGamma\ndir\tbeta\n--\n0\talpha\n5\tzeta.txt\n"),

    "fileio copying between two open files, seeking and the end of the file" to OutputProgram("""
%import textio
%import fileio
%import diskio
%zeropage basicsafe

main {
    ubyte[50] data
    ubyte[16] chunk
    ubyte[60] copied

    sub start() {
        ubyte i
        for i in 0 to len(data)-1
            data[i] = i * 3
        pointer output = fileio.open("input.bin", "wb")
        txt.print_uw(fileio.write(output, &data, len(data)))
        txt.spc()
        txt.print_bool(fileio.close(output))
        txt.nl()

        pointer input = fileio.open("input.bin", "rb")
        output = fileio.open("copy.bin", "wb")
        if input == 0 or output == 0
            sys.exit(1)
        uword count
        repeat {
            count = fileio.read(input, &chunk, len(chunk))
            txt.print_uw(count)
            txt.spc()
            if fileio.write(output, &chunk, count) != count
                sys.exit(2)
            if fileio.eof(input)
                break
        }
        txt.print_i64(fileio.tell(input))
        txt.spc()
        txt.print_i64(fileio.tell(output))
        txt.spc()
        txt.print_bool(fileio.flush(output))
        txt.spc()
        txt.print_bool(fileio.close(input))
        txt.spc()
        txt.print_bool(fileio.close(output))
        txt.nl()

        input = fileio.open("copy.bin", "rb")
        txt.print_uw(fileio.read(input, &copied, len(copied)))
        txt.spc()
        txt.print_bool(fileio.eof(input))
        txt.spc()
        txt.print_b(sys.memcmp(&data, &copied, len(data)))
        txt.nl()
        txt.print_bool(fileio.seek(input, -10, fileio.SEEK_END))
        show(input)
        txt.print_bool(fileio.seek(input, 5, fileio.SEEK_CUR))
        show(input)
        txt.print_bool(fileio.seek(input, 3, fileio.SEEK_SET))
        show(input)
        txt.print_bool(fileio.seek(input, -1, fileio.SEEK_SET))
        show(input)
        txt.print_bool(fileio.close(input))
        txt.nl()

        ; a file that can't be opened gives handle 0, which the routines accept
        pointer missing = fileio.open("missing.bin", "rb")
        txt.print_bool(missing == 0)
        txt.spc()
        txt.print_uw(fileio.read(missing, &chunk, 1))
        txt.spc()
        txt.print_uw(fileio.write(missing, &chunk, 1))
        txt.spc()
        txt.print_bool(fileio.seek(missing, 0, fileio.SEEK_SET))
        txt.spc()
        txt.print_i64(fileio.tell(missing))
        txt.spc()
        txt.print_bool(fileio.eof(missing))
        txt.spc()
        txt.print_bool(fileio.close(missing))
        txt.nl()
        diskio.delete("input.bin")
        diskio.delete("copy.bin")
    }

    sub show(pointer file) {
        ; prints the position, whether a read went past the end, and the byte that is read there
        txt.spc()
        txt.print_i64(fileio.tell(file))
        txt.spc()
        txt.print_bool(fileio.eof(file))
        txt.spc()
        ubyte value
        txt.print_uw(fileio.read(file, &value, 1))
        txt.chrout(':')
        txt.print_ub(value)
        txt.nl()
    }
}""", """50 true
16 16 16 2 50 50 true true true
50 true 0
true 40 false 1:120
true 46 false 1:138
true 3 false 1:9
false 4 false 1:12
true
true 0 0 false -1 true false
"""),

    "diskio saving and loading memory" to OutputProgram("""
%import textio
%import diskio
%zeropage basicsafe

main {
    ubyte[1000] original
    ubyte[1000] loaded
    ubyte[1002] withheader

    sub start() {
        uword i
        for i in 0 to len(original)-1
            original[i] = lsb(i * 7 + msb(i))
        txt.print_bool(diskio.save("memory.prg", &original, len(original)))
        txt.spc()
        txt.print_bool(diskio.save_raw("memory.bin", &original, len(original)))
        txt.nl()

        pointer end = diskio.load("memory.prg", &loaded)
        txt.print_bool(end == &loaded + len(loaded))
        txt.spc()
        txt.print_b(sys.memcmp(&original, &loaded, len(loaded)))
        txt.nl()
        sys.memset(&loaded, len(loaded), 0)
        end = diskio.load_raw("memory.bin", &loaded)
        txt.print_bool(end == &loaded + len(loaded))
        txt.spc()
        txt.print_b(sys.memcmp(&original, &loaded, len(loaded)))
        txt.nl()

        ; the header that save() writes holds the lower 16 bits of the address
        end = diskio.load_raw("memory.prg", &withheader)
        txt.print_bool(end == &withheader + len(withheader))
        txt.spc()
        uword address = &original as uword
        txt.print_bool(withheader[0] == lsb(address) and withheader[1] == msb(address))
        txt.spc()
        txt.print_bool(diskio.get_loadaddress("memory.prg") == address)
        txt.spc()
        txt.print_b(sys.memcmp(&original, &withheader + 2, len(original)))
        txt.nl()
        ; the first two bytes of any file, here 0 and 7
        txt.print_uw(diskio.get_loadaddress("memory.bin"))
        txt.spc()
        txt.print_uw(diskio.get_loadaddress("missing.prg"))
        txt.nl()

        txt.print_bool(diskio.load("missing.prg", &loaded) == 0)
        txt.spc()
        txt.print_bool(diskio.load("memory.prg", 0) == 0)
        txt.nl()
        diskio.delete("memory.prg")
        diskio.delete("memory.bin")
    }
}""", "true true\ntrue 0\ntrue 0\ntrue true true 0\n1792 0\ntrue true\n"),

    "fileio appending to a file" to OutputProgram("""
%import textio
%import fileio
%import diskio
%zeropage basicsafe

main {
    ubyte[300] data
    ubyte[700] back

    sub start() {
        uword i
        for i in 0 to len(data)-1
            data[i] = lsb(i * 7 + msb(i))
        pointer f = fileio.open("append.bin", "wb")
        txt.print_uw(fileio.write(f, &data, len(data)))
        txt.spc()
        txt.print_bool(fileio.close(f))
        txt.nl()
        ; the second part crosses sector and record boundaries
        f = fileio.open("append.bin", "ab")
        txt.print_uw(fileio.write(f, &data, len(data)))
        txt.spc()
        txt.print_i64(fileio.tell(f))
        txt.spc()
        txt.print_bool(fileio.close(f))
        txt.nl()
        f = fileio.open("append.bin", "rb")
        txt.print_uw(fileio.read(f, &back, len(back)))
        txt.spc()
        txt.print_bool(fileio.eof(f))
        txt.spc()
        txt.print_b(sys.memcmp(&data, &back, len(data)))
        txt.spc()
        txt.print_b(sys.memcmp(&data, &back + len(data), len(data)))
        txt.spc()
        txt.print_bool(fileio.close(f))
        txt.nl()

        ; appending to a file that doesn't exist creates it
        f = fileio.open("fresh.bin", "ab")
        txt.print_uw(fileio.write(f, "fresh", 5))
        txt.spc()
        txt.print_bool(fileio.close(f))
        txt.spc()
        f = fileio.open("fresh.bin", "rb")
        txt.print_uw(fileio.read(f, &back, len(back)))
        txt.spc()
        txt.print_bool(fileio.close(f))
        txt.nl()
        diskio.delete("append.bin")
        diskio.delete("fresh.bin")
    }
}""", "300 true\n300 600 true\n600 true 0 0 true\n5 true 5 true\n"),

    "diskio renaming and deleting files" to OutputProgram("""
%import textio
%import fileio
%import diskio
%zeropage basicsafe

main {
    ubyte[600] data
    ubyte[600] back

    sub start() {
        uword i
        for i in 0 to len(data)-1
            data[i] = lsb(i * 7 + msb(i))
        pointer f = fileio.open("old.bin", "wb")
        void fileio.write(f, &data, len(data))
        void fileio.close(f)
        diskio.rename("old.bin", "new.bin")
        txt.print_bool(diskio.exists("old.bin"))
        txt.spc()
        txt.print_bool(diskio.exists("new.bin"))
        txt.spc()
        f = fileio.open("new.bin", "rb")
        txt.print_uw(fileio.read(f, &back, len(back)))
        txt.spc()
        txt.print_b(sys.memcmp(&data, &back, len(data)))
        txt.spc()
        txt.print_bool(fileio.close(f))
        txt.nl()
        diskio.rename("missing.bin", "gone.bin")
        txt.print_bool(diskio.exists("gone.bin"))
        txt.nl()
        diskio.delete("new.bin")
        diskio.delete("missing.bin")
        txt.print_bool(diskio.exists("new.bin"))
        txt.nl()
    }
}""", "false true 600 0 true\nfalse\nfalse\n"),

    "diskio status of the last disk operation" to OutputProgram("""
%import textio
%import diskio
%zeropage basicsafe

main {
    ubyte[10] data = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10]

    sub start() {
        txt.print_ub(diskio.status_code())
        txt.spc()
        diskio.delete("missing.bin")
        txt.print_ub(diskio.status_code())
        txt.spc()
        txt.print(diskio.status())
        txt.nl()
        void diskio.save("status.bin", &data, len(data))
        txt.print_ub(diskio.status_code())
        txt.spc()
        diskio.rename("status.bin", "status2.bin")
        txt.print_ub(diskio.status_code())
        txt.spc()
        diskio.rename("missing.bin", "gone.bin")
        txt.print_ub(diskio.status_code())
        txt.spc()
        void diskio.load("missing.bin", &data)
        txt.print_ub(diskio.status_code())
        txt.spc()
        void diskio.load("status2.bin", &data)
        txt.print_ub(diskio.status_code())
        txt.spc()
        txt.print(diskio.status())
        txt.nl()
        void diskio.f_open("missing.bin")
        txt.print_ub(diskio.status_code())
        txt.spc()
        diskio.delete("status2.bin")
        txt.print_ub(diskio.status_code())
        txt.nl()
    }
}""", "0 1 01,error\n0 0 1 1 0 00,ok\n1 0\n"),

    "strings library" to OutputProgram("""
%import textio
%import strings
%zeropage basicsafe

main {
    str hello = "Hello, World"
    str buffer = "?" * 40
    str spaced = "  \t padded text \n "
    str words = "  the quick  brown\tfox "
    str csv = "a,b;c"
    pointer[6] parts

    sub start() {
        txt.print_ub(strings.length(hello))
        txt.spc()
        txt.print_ub(strings.strlen(""))
        txt.nl()
        strings.left(hello, 5, buffer)
        show(buffer)
        strings.right(hello, 5, buffer)
        show(buffer)
        strings.slice(hello, 7, 3, buffer)
        show(buffer)
        strings.substr(hello, 2, 0, buffer)
        show(buffer)
        txt.nl()

        ubyte idx
        bool found
        idx, found = strings.find(hello, 'o')
        txt.print_ub(idx)
        txt.print_bool(found)
        idx, found = strings.find(hello, 'z')
        txt.print_ub(idx)
        txt.print_bool(found)
        idx, found = strings.rfind(hello, 'o')
        txt.print_ub(idx)
        txt.print_bool(found)
        idx, found = strings.find_eol(spaced)
        txt.print_ub(idx)
        txt.print_bool(found)
        txt.print_bool(strings.contains(hello, 'W'))
        txt.print_bool(strings.strcontains(hello, 'w'))
        txt.nl()

        txt.print_ub(strings.copy(hello, buffer))
        show(buffer)
        txt.print_ub(strings.strcpy("abc", buffer))
        show(buffer)
        txt.print_ub(strings.ncopy(hello, buffer, 4))
        show(buffer)
        txt.print_ub(strings.append(buffer, "-tail"))
        show(buffer)
        txt.print_ub(strings.strcat(buffer, "!"))
        show(buffer)
        txt.print_ub(strings.nappend(buffer, "123456", 13))
        show(buffer)
        txt.nl()

        txt.print_b(strings.compare("abc", "abd"))
        txt.print_b(strings.compare("abc", "abc"))
        txt.print_b(strings.compare("abcd", "abc"))
        txt.print_b(strings.strcmp("", "a"))
        txt.print_b(strings.compare("\xff", "a"))
        txt.print_b(strings.compare_nocase("HeLLo", "hello"))
        txt.print_b(strings.compare_nocase("abc", "ABD"))
        txt.nl()

        void strings.copy(hello, buffer)
        txt.print_ub(strings.lower(buffer))
        show(buffer)
        txt.print_ub(strings.strupper(buffer))
        show(buffer)
        void strings.strlower(buffer)
        show(buffer)
        txt.chrout(strings.upperchar('q'))
        txt.chrout(strings.lowerchar('Q'))
        txt.chrout(strings.lowerchar('1'))
        txt.spc()
        txt.print_ub(strings.hash(hello))
        txt.spc()
        txt.print_ub(strings.hash("prog8"))
        txt.nl()

        txt.print_bool(strings.isdigit('5'))
        txt.print_bool(strings.isdigit('a'))
        txt.print_bool(strings.isxdigit('F'))
        txt.print_bool(strings.isxdigit('g'))
        txt.print_bool(strings.isupper('A'))
        txt.print_bool(strings.islower('A'))
        txt.print_bool(strings.isletter('z'))
        txt.print_bool(strings.isspace('\t'))
        txt.print_bool(strings.isprint(7))
        txt.nl()

        void strings.copy(spaced, buffer)
        strings.trim(buffer)
        show(buffer)
        void strings.copy(spaced, buffer)
        strings.strtrim(buffer)
        show(buffer)
        void strings.copy(spaced, buffer)
        strings.strip(buffer)
        show(buffer)
        void strings.copy(spaced, buffer)
        strings.rtrim(buffer)
        show(buffer)
        void strings.copy(spaced, buffer)
        strings.ltrim(buffer)
        show(buffer)
        void strings.copy("   ", buffer)
        strings.rtrim(buffer)
        show(buffer)
        show(strings.ltrimmed("   x "))
        show(strings.lstripped("\x01 y "))
        txt.nl()

        txt.print_bool(strings.startswith(hello, "Hell"))
        txt.print_bool(strings.startswith(hello, "hell"))
        txt.print_bool(strings.endswith(hello, "World"))
        txt.print_bool(strings.endswith("ld", "World"))
        txt.spc()
        txt.print_ub(strings.findstr(hello, "World"))
        txt.spc()
        txt.print_ub(strings.findstr(hello, "world"))
        txt.nl()

        ubyte count = strings.split(words, &parts, len(parts))
        txt.print_ub(count)
        ubyte i
        for i in 0 to count-1
            show(parts[i])
        txt.nl()
        ^^ubyte token = strings.next_token(csv, ",;")
        while token != 0 {
            show(token)
            token = strings.next_token(0, ",;")
        }
        txt.nl()
    }

    sub show(str s) {
        txt.chrout('[')
        txt.print(s)
        txt.chrout(']')
    }
}""", "12 0\n[Hello][World][Wor][]\n4true255false8true16truetruefalse\n12[Hello, World]3[abc]4[Hell]9[Hell-tail]10[Hell-tail!]13[Hell-tail!123]\n-101-110-1\n12[hello, world]12[HELLO, WORLD][hello, world]Qq1 3 165\ntruefalsetruefalsetruefalsetruetruefalse\n[padded text][padded text][padded text][  \t padded text][padded text \n ][][x ][y ]\ntruefalsetruefalse 7 255\n4[the][quick][brown][fox]\n[a][b][c]\n"),

    "math library" to OutputProgram($$"""
%import textio
%import math
%zeropage basicsafe

main {
    str text = "123456789"
    word @shared negative = -1234
    long @shared big = -100000

    sub start() {
        txt.print_ub(math.sin8u(0))
        txt.spc()
        txt.print_ub(math.cos8u(192))
        txt.spc()
        txt.print_b(math.sin8(64))
        txt.spc()
        txt.print_b(math.cos8(128))
        txt.spc()
        txt.print_ub(math.sinr8u(45))
        txt.spc()
        txt.print_b(math.cosr8(90))
        txt.nl()

        repeat 5 {
            txt.print_uw(math.rndw())
            txt.spc()
        }
        txt.nl()
        math.rndseed($1234, $5678)
        repeat 5 {
            txt.print_ub(math.rnd())
            txt.spc()
        }
        repeat 5 {
            txt.print_ub(math.randrange(10))
            txt.spc()
        }
        repeat 5 {
            txt.print_uw(math.randrangew(1000))
            txt.spc()
        }
        txt.nl()
        math.rndseed($c200, $3711)
        txt.print_uw(math.rndw())
        txt.nl()

        txt.print_ub(math.log2(1))
        txt.spc()
        txt.print_ub(math.log2(200))
        txt.spc()
        txt.print_ub(math.log2w(1000))
        txt.spc()
        txt.print_ub(math.log2l(100000))
        txt.spc()
        txt.print_l(math.mul32(60000, 50000))
        txt.spc()
        txt.print_ub(math.diff(3, 10))
        txt.spc()
        txt.print_uw(math.diffw(60000, 100))
        txt.spc()
        txt.print_l(math.diffl(-5, 100000))
        txt.nl()

        txt.print_uwhex(math.crc16(text, 9, 0, 0), true)
        txt.spc()
        txt.print_uwhex(math.crc16(text, 9, $ffff, 0), true)
        txt.spc()
        txt.print_ulhex(math.crc32(text, 9), true)
        txt.spc()
        txt.print_uwhex(math.crc16(text, 0, $ffff, $ffff), true)
        txt.nl()

        txt.print_ub(math.lerp(10, 200, 0))
        txt.spc()
        txt.print_ub(math.lerp(10, 200, 128))
        txt.spc()
        txt.print_ub(math.lerp(200, 10, 255))
        txt.spc()
        txt.print_uw(math.lerpw(1000, 60000, 32768))
        txt.spc()
        txt.print_uw(math.lerpw(60000, 1000, 65535))
        txt.spc()
        txt.print_ub(math.interpolate(50, 0, 100, 0, 200))
        txt.spc()
        txt.print_uw(math.interpolatew(500, 0, 1000, 1000, 3000))
        txt.nl()

        txt.print_uw(math.gcd(48, 180))
        txt.spc()
        txt.print_uw(math.gcd(0, 7))
        txt.spc()
        txt.print_uw(math.gcd(17, 5))
        txt.spc()
        txt.print_uw(math.lcm(4, 6))
        txt.spc()
        txt.print_uw(math.lcm(0, 6))
        txt.spc()
        txt.print_uw(math.lcm(21, 6))
        txt.spc()
        txt.print_uw(math.lcm(1000, 999))
        txt.nl()

        txt.print_uw(abs(negative))
        txt.spc()
        txt.print_w(min(negative, 5))
        txt.spc()
        txt.print_w(max(negative, 5))
        txt.spc()
        txt.print_w(clamp(negative, -1000, 1000))
        txt.spc()
        txt.print_b(sgn(negative))
        txt.spc()
        txt.print_b(sgn(big))
        txt.spc()
        txt.print_l(abs(big))
        txt.nl()
    }
}""", $$"128 127 127 -127 255 -127\n2457 21241 1451 8632 49784 \n24 122 135 121 16 6 7 6 0 3 88 713 31 129 416 \n2457\n0 7 9 16 -1294967296 7 59900 100005\n$31c3 $29b1 $cbf43926 $0000\n10 105 10 30500 1000 100 2000\n12 7 1 12 0 42 15960\n1234 -1234 5 -1000 -1 -1 100000\n"),

    "floats library" to OutputProgram("""
%import textio
%import floats
%import math
%zeropage basicsafe

main {
    float @shared half = 0.5
    float @shared two = 2.0
    float @shared minus = -2.5

    sub start() {
        show(floats.sin(floats.PI / 6))
        show(floats.cos(floats.PI / 3))
        show(floats.tan(floats.PI / 4))
        show(floats.asin(half))
        show(floats.asin(1.0))
        show(floats.asin(-1.0))
        show(floats.asin(7.0))
        show(floats.acos(half))
        show(floats.acos(-1.0))
        show(floats.atan(1.0))
        show(floats.atan2(1.0, 1.0))
        show(floats.atan2(1.0, -1.0))
        show(floats.atan2(-1.0, -1.0))
        show(floats.atan2(-1.0, 1.0))
        show(floats.atan2(1.0, 0.0))
        show(floats.atan2(-1.0, 0.0))
        show(floats.atan2(0.0, 0.0))
        txt.nl()
        show(sqrt(2.25))
        show(sqrt(two))
        show(floats.pow(two, 10.0))
        show(floats.exp(1.0))
        show(floats.exp(0.0))
        show(floats.log(floats.E))
        show(floats.ln(100.0))
        show(floats.log2(1024.0))
        txt.nl()
        show(floats.floor(minus))
        show(floats.ceil(minus))
        show(floats.round(minus))
        show(floats.round(2.5))
        show(floats.round(3.5))
        show(floats.round(2.4))
        show(floats.floor(2.7))
        show(floats.ceil(2.1))
        txt.nl()
        show(floats.rad(180.0))
        show(floats.deg(floats.PI))
        show(floats.secant(0.0))
        show(floats.csc(floats.PI / 2))
        show(floats.cot(floats.PI / 4))
        show(floats.minf(minus, two))
        show(floats.maxf(minus, two))
        show(floats.clampf(minus, -1.0, 1.0))
        show(floats.mod(7.5, 2.0))
        show(floats.lerp(10.0, 20.0, 0.25))
        show(math.lerpf_fast(10.0, 20.0, 0.75))
        show(math.interpolatef(5.0, 0.0, 10.0, 100.0, 200.0))
        show(floats.TWOPI)
        txt.nl()
        txt.print_bool(sys.MAX_FLOAT > 1.0e308)
        txt.print_bool(sys.MIN_FLOAT < -1.0e308)
        txt.print_bool(floats.EPSILON > 0.0)
        txt.nl()
    }

    sub show(float value) {
        ; prints the value in millionths, rounded
        txt.print_l(floats.round(value * 1000000.0) as long)
        txt.spc()
    }
}""", "500000 500000 1000000 523599 1570796 -1570796 1570796 1047198 3141593 785398 785398 2356194 3926991 5497787 1570796 4712389 0 \n1500000 1414214 1024000000 2718282 1000000 1000000 4605170 10000000 \n-3000000 -2000000 -2000000 2000000 4000000 2000000 2000000 3000000 \n3141593 180000000 1000000 1000000 1000000 -2500000 2000000 -1000000 1500000 12500000 17500000 150000000 6283185 \ntruetruetrue\n",
        // 32-bit floats: z88dk's math32 functions are accurate to about 6 digits, and MAX_FLOAT is 3.4E38
        llvm16Output = "500000 500000 1000000 523599 1570798 -1570798 1570798 1047198 3141594 785398 785399 2356194 3926992 5497786 1570796 4712389 0 \n" +
            "1500000 1414214 1024000000 2718282 1000000 1000000 4605170 10000000 \n-3000000 -2000000 -2000000 2000000 4000000 2000000 2000000 3000000 \n" +
            "3141593 180000000 1000000 1000000 1000000 -2500000 2000000 -1000000 1500000 12500000 17500000 150000000 6283186 \nfalsefalsetrue\n"),

    "floats printing, conversion to and from strings, and random numbers" to OutputProgram("""
%import textio
%import floats
%zeropage basicsafe

main {
    sub start() {
        float[] values = [0.0, -0.0, 1.0, -1.5, 0.1, 3.141592653589793, 100.0, 1234567.0, 9999999.0, 10000000.0, 0.001, 0.0009999, 1.0e-5,
                          123456789012.0, 1.0e23, 2.0e-3, 1.7976931348623157e308, 4.9e-324, 2.2250738585072014E-308, 0.3, 2.0/3.0, 1.0e100, -123.456e-10]
        ubyte i
        for i in 0 to len(values)-1 {
            txt.print_f(values[i])
            txt.chrout(' ')
            txt.print_bool(floats.parse(floats.tostr(values[i])) == values[i])
            txt.nl()
        }
        txt.print(floats.tostr(floats.parse(" 1 2.5e1xyz")))
        txt.nl()
        floats.print(floats.parse("1e999"))
        txt.nl()
        txt.print_f(floats.parse("1e"))
        txt.nl()
        txt.print_f(floats.parse(""))
        txt.nl()
        txt.print_f(floats.parse("-.5"))
        txt.nl()
        floats.rndseed(1.234)
        float r1 = floats.rnd()
        float r2 = floats.rnd()
        txt.print_bool(r1 >= 0.0 and r1 < 1.0 and r2 >= 0.0 and r2 < 1.0 and r2 != r1)
        txt.nl()
    }
}""", "0.0 true\n-0.0 true\n1.0 true\n-1.5 true\n0.1 true\n3.141592653589793 true\n100.0 true\n1234567.0 true\n9999999.0 true\n1.0E7 true\n" +
        "0.001 true\n9.999E-4 true\n1.0E-5 true\n1.23456789012E11 true\n1.0E23 true\n0.002 true\n1.7976931348623157E308 true\n4.9E-324 true\n" +
        "2.2250738585072014E-308 true\n0.3 true\n0.6666666666666666 true\n1.0E100 true\n-1.23456E-8 true\n125.0\nInfinity\n0.0\n0.0\n-0.5\ntrue\n"),

    "math atan2, direction, mul16_last_upper, sorting and lineclip" to OutputProgram("""
%import textio
%import math
%import sorting
%import lineclip
%zeropage basicsafe

main {
    sub start() {
        txt.print_ub(math.atan2(0, 0, 10, 0))
        txt.spc()
        txt.print_ub(math.atan2(0, 0, 10, 10))
        txt.spc()
        txt.print_ub(math.atan2(0, 0, 0, 10))
        txt.spc()
        txt.print_ub(math.atan2(10, 0, 0, 0))
        txt.spc()
        txt.print_ub(math.atan2(0, 10, 0, 0))
        txt.spc()
        txt.print_ub(math.atan2(200, 100, 30, 250))
        txt.spc()
        txt.print_ub(math.atan2(5, 5, 5, 5))
        txt.nl()
        ubyte i
        for i in 0 to 23 {
            txt.print_ub(math.direction(128, 128, 128 + lsb(math.cos8(i * 11) as byte as word / 2), 128 + lsb(math.sin8(i * 11) as byte as word / 2)))
            txt.spc()
        }
        txt.nl()
        txt.print_ub(math.direction_qd(0, 10, 3))
        txt.spc()
        txt.print_ub(math.direction_qd(1, 10, 3))
        txt.spc()
        txt.print_ub(math.direction_qd(2, 10, 3))
        txt.spc()
        txt.print_ub(math.direction_qd(3, 10, 3))
        txt.spc()
        txt.print_ub(math.direction_sc(-10, -10, 20, 30))
        txt.spc()
        txt.print_ub(math.direction_sc(5, 5, 1, 1))
        txt.nl()
        uword @shared a = 50000
        uword @shared b = 3000
        uword @shared low = a * b
        uword upper = math.mul16_last_upper()
        txt.print_uw(low)
        txt.spc()
        txt.print_uw(upper)
        txt.spc()
        word @shared sa = -1234
        word @shared sb = 567
        word @shared slow = sa * sb
        txt.print_uw(math.mul16_last_upper())
        txt.spc()
        a *= 7
        txt.print_uw(math.mul16_last_upper())
        txt.nl()

        ubyte[] ub = [9, 3, 200, 0, 7, 7, 255, 1]
        sorting.shellsort_ub(ub, len(ub))
        for i in ub { txt.print_ub(i) txt.spc() }
        txt.nl()
        uword[] uw = [9000, 3, 65535, 0, 700, 7, 1]
        sorting.shellsort_uw(uw, len(uw))
        for cx16.r0 in uw { txt.print_uw(cx16.r0) txt.spc() }
        txt.nl()
        ubyte[] keys = [3, 1, 2]
        uword[] vals = [300, 100, 200]
        sorting.shellsort_by_ub(keys, vals, len(keys))
        for cx16.r0 in vals { txt.print_uw(cx16.r0) txt.spc() }
        txt.nl()
        uword[] wkeys = [3000, 1000, 2000]
        uword[] wvals = [3, 1, 2]
        sorting.shellsort_by_uw(wkeys, wvals, len(wkeys))
        for cx16.r0 in wvals { txt.print_uw(cx16.r0) txt.spc() }
        txt.nl()

        lineclip.set_cliprect(10, 10, 100, 80)
        word x1, y1, x2, y2
        bool visible
        visible, x1, y1, x2, y2 = lineclip.clip(0, 0, 150, 120)
        txt.print_bool(visible)
        txt.spc()
        txt.print_w(x1)
        txt.spc()
        txt.print_w(y1)
        txt.spc()
        txt.print_w(x2)
        txt.spc()
        txt.print_w(y2)
        txt.spc()
        txt.print_bool(lineclip.inside(50, 50))
        txt.print_bool(lineclip.inside(5, 50))
        txt.nl()
    }
}""", "0 32 64 128 192 98 0\n" +
        "0 23 22 21 20 19 18 17 16 15 14 13 12 11 10 8 7 6 5 4 3 2 1 0 \n" +
        "11 1 13 23 20 9\n" +
        "53632 2288 65525 5\n" +
        "0 1 3 7 7 9 200 255 \n" +
        "0 1 3 7 700 9000 65535 \n" +
        "100 200 300 \n" +
        "1 2 3 \n" +
        "true 12 10 100 80 truefalse\n"),

    "arena allocations aligned to 8 bytes, and sys.wait and sys.waitvsync" to OutputProgram("""
%import textio
%import arena
%zeropage basicsafe

main {
    arena.Arena a
    arena.Arena b

    sub start() {
        arena.init(&&a, memory("slab", 100, 0) + 1, 99)
        arena.init(&&b, memory("slab2", 40, 0), 40)
        pointer p1 = arena.alloc(&&a, 3)
        pointer p2 = arena.alloc(&&a, 8)
        pointer p3 = arena.alloc(&&a, 1)
        txt.print_bool((p1 & 7) == 0 and (p2 & 7) == 0 and (p3 & 7) == 0)
        txt.spc()
        txt.print_l((p2 - p1) as long)
        txt.spc()
        txt.print_l((p3 - p2) as long)
        txt.spc()
        txt.print_bool(arena.alloc(&&a, 200) == 0)
        txt.spc()
        txt.print_bool(arena.alloc(&&a, 0) == 0)
        pointer q1 = arena.alloc(&&b, 5)
        arena.reset(&&a)
        txt.spc()
        txt.print_bool(arena.alloc(&&a, 3) == p1)
        txt.spc()
        txt.print_bool(arena.alloc(&&b, 5) == q1 + 8)
        txt.nl()
        sys.wait(3)
        repeat 3
            sys.waitvsync()
        txt.print("waited\n")
    }
}""", "true 8 8 true true true true\nwaited\n"),

    "byte and word values loaded from memory and widened, signed and unsigned" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    ubyte[4] @shared ub = [200, 5, 255, 128]
    byte[4] @shared sb = [-100, 5, -1, -128]
    uword[3] @shared uw = [40000, 7, 65535]
    word[3] @shared sw = [-30000, 7, -1]

    sub start() {
        ubyte @shared i = 2
        ^^ubyte pu = &ub
        ^^byte ps = &sb
        ^^uword pw = &uw
        ^^word psw = &sw
        uword w1 = ub[i]
        word w2 = sb[i]
        long l1 = ub[i]
        long l2 = sb[i]
        long l3 = uw[i]
        long l4 = sw[i]
        txt.print_uw(w1) txt.spc() txt.print_w(w2) txt.spc() txt.print_l(l1) txt.spc() txt.print_l(l2) txt.spc() txt.print_l(l3) txt.spc() txt.print_l(l4) txt.nl()
        w1 = pu[i] as uword
        w2 = ps[i] as word
        l1 = pu[3] as long
        l2 = ps[3] as long
        l3 = pw[0] as long
        l4 = psw[0] as long
        txt.print_uw(w1) txt.spc() txt.print_w(w2) txt.spc() txt.print_l(l1) txt.spc() txt.print_l(l2) txt.spc() txt.print_l(l3) txt.spc() txt.print_l(l4) txt.nl()
        ubyte @shared b = ub[0]
        byte @shared c = sb[0]
        uword @shared x = uw[0]
        word @shared y = sw[0]
        l1 = b
        l2 = c
        l3 = x
        l4 = y
        w1 = b
        w2 = c
        txt.print_uw(w1) txt.spc() txt.print_w(w2) txt.spc() txt.print_l(l1) txt.spc() txt.print_l(l2) txt.spc() txt.print_l(l3) txt.spc() txt.print_l(l4) txt.nl()
    }
}""", "255 -1 255 -1 65535 -1\n255 -1 128 -128 40000 -30000\n200 -100 200 -100 40000 -30000\n"),

    "a pointer variable read twice before its increment" to OutputProgram($$"""
%import textio
%zeropage basicsafe

main {
    sub start() {
        scan("abc")
    }

    sub scan(^^ubyte stext) {
        uword c
        while stext^^ != 0 {
            txt.chrout(stext^^)
            c = stext^^ & $ff
            txt.chrout(lsb(c))
            txt.spc()
            stext++
        }
        txt.nl()
    }
}""", "aa bb cc \n"),

    "x*y + x with a call as x" to OutputProgram("""
%import textio
%zeropage basicsafe

main {
    ubyte counter

    sub next() -> ubyte {
        counter++
        return counter
    }

    sub start() {
        ubyte r
        counter = 0
        r = next() * 10 + next()
        txt.print_ub(r)
        txt.spc()
        counter = 0
        r = next() + next() * 10
        txt.print_ub(r)
        txt.spc()
        counter = 0
        r = next() * 10 - next()
        txt.print_ub(r)
        txt.nl()
    }
}""", "12 21 8\n")
)
