# Merging master into the llvm branch

How `origin/master` (upstream Prog8) is merged into `llvm`, and the log of those merges. The log tells another
Prog8 compiler that follows the language of `master` what changed in each merge, so it can keep in step without
reading every upstream commit.

## The process

1. **Start clean.** No uncommitted changes in tracked files, `llvm` level with `origin/llvm`. `git fetch origin`,
   then list what comes in: `git log --oneline --reverse llvm..origin/master`. The range of the entry is
   `git merge-base llvm origin/master` .. `origin/master`.

2. **Read the commits before merging.** Go through them with `git show --stat` and sort each one under a heading of
   the entry (see the format below). Where to look:
   - language and grammar: `parser/src/main/antlr/Prog8ANTLR.g4`, `compilerAst`, `compiler/astprocessing`;
   - builtin functions: `compiler/src/prog8/compiler/BuiltinFunctions.kt`;
   - library: `compiler/res/prog8lib/**`, and routines the code generators call by name;
   - IR: `intermediate/` (`IRInstructions.kt`, `IRFileReader.kt`, `IRFileWriter.kt`);
   - errors and warnings: `AstChecker.kt` and the other checkers;
   - command line: `compiler/src/prog8/CompilerMain.kt`;
   - 6502 conventions: `codeGenCpu6502`, zeropage and variable layout.

3. **Merge without committing:** `git merge --no-ff --no-commit origin/master`, so that the conflict resolution,
   the follow-up changes and the log entry go in the merge commit together.

4. **Resolve conflicts.** The aim is everything from both sides:
   - keep upstream's change, and keep the branch's feature next to it; neither side wins by default;
   - when upstream fixed a bug that the branch had already fixed (a U-item), take upstream's fix unless it fails a
     branch test, and say which was kept;
   - lists that both sides extend (`-target` values, module lists, docs tables) get the entries of both;
   - generated files (the symbol dumps in `docs/source/_static/symboldumps/`) are regenerated, not merged by hand;
   - files that upstream renamed or deleted: check that nothing in the branch still refers to them.

5. **Keep the branch's features working.** Changes upstream that compile but don't reach the llvm targets:
   - a new or changed IR instruction needs its lowering in `codeGenLlvm`;
   - a new builtin function needs its llvm lowering, and a new VM syscall the matching one in
     `codeGenLlvm/.../InstrSyscall.kt` (llvm-only syscalls start at 200);
   - a new or changed library routine needs the same in `compiler/res/prog8lib/llvm16`, `llvm32` and `llvm64`
     where those targets have their own module, and in the llvm16 textio variants;
   - quads: new code for long arithmetic or types may need the quad case too.

6. **Check the upstream issues.** Build `origin/master` in a detached worktree
   (`git worktree add --detach <dir> origin/master`) and run the repro of every item in
   `docs/UPSTREAM-ISSUES.md` with that compiler. An item whose repro passes is fixed upstream: remove it there,
   decide between upstream's fix and the branch's (step 4), and list it under "Bugs fixed". Update the commit that
   the header of `UPSTREAM-ISSUES.md` names as checked. Remove the worktree afterwards. When no incoming commit
   changes code that an item names (only docs, examples, or libraries and targets no item is about), say so in the
   entry instead of running the repros.

7. **Test.** The full `gradle build` (not `-Plight`), then `scripts/llvm-opt-check.py`; the Windows suite and
   `scripts/llvm-remote-check.py` before the push when the merge touched code generation.

8. **Write the log entry**, at the top of the entries below, and commit the merge:
   `Merge origin/master into llvm`, with a short list of the conflicts and how each was resolved.

9. **After the commit**, rebuild and install so that `prog8c -version` names the merge commit; push when asked.

## The format of an entry

One entry for each merge, newest first. The headings are fixed and all of them are there every time: "nothing"
under a heading says that it was looked at. One line for each change, with the commit.

```
## master <from commit> .. <to commit>, merged <date>

### Language and grammar
(new syntax, changed meaning of existing syntax, new directives or tags)

### Builtin functions
(added, removed, changed arguments or result types)

### Library
(new modules, changed signatures, routines the code generator calls by name)

### IR
(new or changed instructions, the file format)

### Errors and warnings
(new checks, checks that went, changed wording)

### Command line
(new options, changed defaults)

### Conventions of 6502 programs
(calling conventions, symbol prefixes, how variables are laid out, zero page)

### Bugs fixed
(especially ones that p8p8 reported or works around)

### LLVM branch only
(what the merge changed in the branch's own code, and conflicts worth knowing)

### Nothing for p8p8
(one line: what the rest of the commits were about)
```

## Entries

## master 660915201 .. ee87dea64, merged 2026-12-30

### Language and grammar
nothing

### Builtin functions
- `lsb`, `msb`, `lsw` and `msw` take a pointer argument without a cast; `msw` and `lsw` of a pointer are no longer
  folded to 0 and to the argument on targets with pointers wider than 2 bytes (f2d0c8fb8, bed26ccbf)
- `pushw` no longer takes a pointer (f2d0c8fb8)

### Library
- every target: new `sys.bswap16`, `sys.bswap32`, `sys.read_le_uword`, `sys.read_be_uword`, `sys.read_le_long`,
  `sys.read_be_long`, `sys.bswap16_array`, `sys.bswap32_array` in `shared_endian_helpers.p8` (fd7116f3e, d46babfc7)
- c64, cx16: new module `sysargs`, for the arguments of a BASIC `SYS` line (e05b6cee0)
- `strings.split` takes `^^pointer parts` instead of `^^uword parts` (bed26ccbf)
- virtual: the crc routines of `math` and the string conversions of `textio` walk a `^^ubyte` instead of `cx16.r0`
  and `cx16.r12`-`cx16.r14`; the crc routines clobber only R14 and R15 now (bed26ccbf)
- m68k: `conv.str2word` and `conv.str2byte` fixed for negative numbers (69ad459bf); Amiga sound streaming handles
  the first audio interrupt request (ef896044f)

### IR
- format 9: the indexed indirect memory reference `[rPtr.p+disp+rIdx.w*scale]`, used by `loadi`, `storei` and
  `storezi`; only on targets where `supportsIndirectIndexedMemory` is set, which is every target but 6502
  (f2d0c8fb8)
- new instructions `loadp_dec` and `storep_dec` (types `b`, `w`, `l`): pre-decrement the pointer variable, then
  access (53f9829b5)
- the peephole optimizer has a local common subexpression pass for integer arithmetic (217b65d6f) and removes
  repeated loads from the same memory (a8ef73ad0); the pointer post-increment fusion no longer advances `p += 2` by
  3 (d46babfc7)
- m68k: the first two integer arguments of a normal call go in `D0`/`D1`, the first two pointers in `A0`/`A1`, the
  first two floats in `FP0`/`FP1`; a `.p8ir` file shows them as `call f(r2.w@s10,...)` and `loadhr` in the callee
  (2a35d7fdd, 5c5cee395)
- romable mode keeps initialized strings and arrays (ad3c0daa2); on 6502, numeric initializers stay code that runs
  at every program start (cb115195b)

### Errors and warnings
- on targets with pointers wider than 2 bytes (virtual, m68k, llvm32, llvm64) a pointer is not assigned to or
  compared with a `uword` without a cast: "cannot assign ... to uword on a 32-bit-pointer target; use an explicit
  typecast" and "cannot compare ..." (bed26ccbf, c97ffeb3f)
- "repeat count cannot be negative" (was a crash, U106), "invalid IR code in %ir block: ..." (U115), "cannot have
  more than 16 return values", "cannot have more than 8 float return values on this target", "too many return
  values for the 6502 target", "can only have a single float value in a multi-value result on 6502 targets", swap
  checks ("cannot swap string values", "swap operands must have the same type"), "for loop variable must be a
  variable, not a struct field", "value #N for float field ... must be a constant numeric value", "the romable option
  is not supported on the m68k targets", "When ROMable code is selected, floating point support is not available"
  (85e493ca1, e6623f1ac, 5ed126991, d26a35c65, 1ac63bd25)
- memory regions over 256 bytes on 6502 take a word index; "16-bit index on a memory-mapped array can only be
  assigned in a plain or augmented assignment", "swap() on a memory-mapped array element with a 16-bit index is not
  supported", "memory region with 16-bit index does not support element type ..." (adc7fe78a, 337fce78d, 1cde1879e)
- `@requirezp` on a target without a zero page is a warning, not an error (125b83d92); "repeat using a long counter
  could be very slow" is a warning; swapping struct instances gives an info message

### Command line
nothing

### Conventions of 6502 programs
- division and remainder by a constant use new routines in `math.asm`, word multiplications by a constant are
  shorter (36c08a5cf, f758b90ed, 92ce13aa9); compound `if` conditions become branch chains (1f28fb751); direct struct
  instance fields use absolute addressing (681d6c1fb)
- a memory region of more than 256 bytes is indexed with a word, a small one with the low byte (adc7fe78a,
  26121489a, 95bc75a1b, 337fce78d)

### Bugs fixed
- compiler crashes found in upstream's audits, among them `repeat` with a negative count, a numeric literal cast to
  a typed pointer, a `not` condition the optimizer introduced, long pointer-array stores that clobbered the source
  (85e493ca1, e6623f1ac, 5ed126991, 64526a65c, aa89e4f58, cea30dad9, ee87dea64)
- 6502: struct-array initializers and long field reads (a62dfb877, U110), address-of struct fields in initializers
  (7ac167341); new6502: BSS sizes, `@dirty` placement and alignment groups (92710a984, U67), scalar initializers and
  struct fields (b224fde7e), the pointer post-increment scratch address (fd7116f3e)
- m68k: global pointer variables (8707c6033), initialized data placement, float encoding and address tables
  (1ac63bd25, U85), index registers in zero-extending indexed loads (53777f84e)
- removed from `docs/UPSTREAM-ISSUES.md` as their repros pass on `master` at ee87dea64: U6, U25, U30, U56, U67, U85,
  U104, U106, U110, U112, U115. For each, the branch keeps whichever of the two fixes this merge's conflict
  resolution took (see below); the branch tests of all of them pass
- checked on `master` at ee87dea64: all repros of `bugs/check.py`. The repros that need an emulator give the same code
  in their own blocks as on `master` at 660915201, apart from U80, U85 and U87, run on qemu68k: U85 is fixed, U80 and
  U87 behave as before
- new: U139 (a literal cast to a typed pointer loses the pointer scaling, 64526a65c), U140 (two `swap` temporaries
  with one name), U141 (a negative index through a pointer reads the wrong address on virtual and m68k, f2d0c8fb8);
  the branch has fixes for all three

### LLVM branch only
- the indexed memory reference is lowered in `codeGenLlvm` (`InstrMemory.kt`), with the index zero-extended;
  `loadp_dec` and `storep_dec` too, through a pre-decrement of the pointer variable. A signed, long or quad index on
  targets with pointers wider than 2 bytes doesn't use the indexed form (`IRCodeGen.indexFitsWordRegister`), which
  keeps U55 fixed and avoids U141; the VM has the quad cases of the new instructions
- `quadArgument` in `BuiltinFuncGen` treats an 8-byte pointer as a quad, since `msb`/`msw` now get the pointer
  itself and not a `uquad` cast
- the peephole optimizer: upstream's rewrite of the pointer fusion is taken, with the branch's checks put back (the
  `loadm`/`incm` of a `pointer` or `long` only, and no fusion past another access to the variable)
- `shared_llvm_endian_helpers.p8`: the endian helpers for the llvm targets, which read the bytes one at a time
  because llvm16 has big-endian 6809 profiles
- `VariousCleanups`: upstream's fold of a numeric literal cast to a typed pointer is left out (U139); the branch's U6
  fix covers the crash it was for
- `CodeDesugarer`: upstream's swap temporaries with the branch's hoisted declaration and `prog8_swaptmp_` names,
  which skip a name the subroutine already has (U140); the 2D array index helper gets upstream's word index for
  big 6502 memory regions, with the element size only computed for those
- m68k: a `.p8ir` file keeps the allocation hints of promoted vregs in a new optional SUB attribute `VREGHINTS`
  (`r164:A`, `fr3:S`), the vregs are renumbered after the frame layout as well, which also remaps `VREGSLOTS`, and an
  all-zero integer array is `dcb.b` from source too, so building from a `.p8ir` gives the same assembly again;
  upstream's register arguments made this show
- `StackFrameLayout`: upstream's check of the reserved vreg range uses the branch's `RegisterNum.skipReserved`
- new6502 keeps the branch's loop counter in BSS (U62) instead of upstream's X/Y counters; its loop tests are
  changed to match
- branch tests changed for upstream: the VM rejects an implicit pointer to `uword`, m68k float parameters arrive by
  `loadhr`, the indexed form in the quad IR tests, the wording of the negative repeat count
- the example sizes are upstream's plus the same differences the branch had before the merge
- every symbol dump regenerated with `make symboldumps`

### Nothing for p8p8
- the prog8-coder skill and review prompt, todo and docs updates, a comparison with the freepascal m68k backend,
  example fixes (keyboardhandler, amiga trackloader) (47002cf95, 09a98af54, 0aff73e3c, a7604fa2b, e59e20a7a,
  98bc2655b)

## master ebb3cf8c5 .. 660915201, merged 2026-12-15

### Language and grammar
nothing (`union` is a keyword in the syntax files now, 8be5d7653)

### Builtin functions
- `divmod()` takes `byte` and `word` arguments on the 6502 targets too; the quotient truncates toward zero and the
  remainder has the sign of the dividend, as on the virtual and m68k targets (5ca92eb3f)

### Library
- c64, cx16, pet32: `floats.parse(str value) -> float` is written in Prog8 in `shared_floats_functions.p8`, no longer
  an asmsub with the string in AY and the result in FAC1; `floats.FREADSTR` (c64) and `floats.VAL_1` (cx16) are gone
  (5e855f35e)
- math.asm: new `remainder_b_asm` and `remainder_w_asm` (signed remainder), and the signed byte division now gives
  the remainder the sign of the dividend (5ca92eb3f)
- Amiga: new module `izx` (IZX images: `read_header`, `read_palette`, `load`, `load_palette`, `continue_load`, ...)
  (eb5d4c94b, 376765bd9)
- m68k: `math` gets `direction`, `direction_qd`, `direction_sc`, `atan2`; `strings` gets `isdigit`, `isupper`,
  `islower`, `isletter`, `isspace`, `isprint`, `lower`, `upper`, `find`, `rfind`, `contains`, `left`, `right`,
  `slice`, `append`, `compare_nocase`, `findstr`, `startswith`, `endswith`, `split`, `strip`, `trim`, `next_token`,
  `pattern_match` and their variants (c90a6a849, fab5388be)

### IR
- a code chunk can have the attribute `JUMPTABLE="true"` (a `%jmptable` stub list); the peephole optimizer, the
  chunk joining and the SSA split leave such a chunk alone (630eb3bd4)

### Errors and warnings
- `private` is checked for dotted, indexed and dereferenced access too: `other.table[1]` and `other.hidden.inner`
  are errors now (76aed9e11)
- signed `divmod()` and signed or long `%` are no longer refused on the 6502 targets (5ca92eb3f)
- m68k: warnings for an array of an odd-sized struct and a multi-byte struct field at an odd offset (ba0b5c364);
  the rule about `jsr`/`jmp` through `(a6)` in inline asm applies to the Amiga targets only (3c3637a9f)

### Command line
- `-noopt` still removes unused subroutines, variables, blocks and modules (d8f88198d)

### Conventions of 6502 programs
- C64 `floatsafe`: `$73-$8a` (CHRGET and TXTPTR) are no longer given to variables (d8f88198d)
- signed `%` and `divmod()` truncate toward zero, the remainder has the sign of the dividend; `%=` on a negative
  long gave the magnitude of the remainder (5ca92eb3f)

### Bugs fixed
- `when` rewritten to a jump table lost statements that the optimizer had inserted into a choice body; the rewrite
  is a separate pass, `WhenOptimizer`, now (11f4a358e, issue 261)
- the inliner didn't substitute parameters in a containment check or a range expression (4be6ce955), and gave a
  compound return of an inlined sub the wrong scope (3c3637a9f); `ContainmentCheck.linkParents` recursed (fab5388be)
- 6502: a signed word times a signed byte from `cos8`/`sin8` was taken as unsigned (85d309f33)
- `&ptr^^.field[index]` crashed the IR code generator (85d309f33)
- new6502: asmsub addresses in static initializers were removed as unused, and jump table stubs were optimized
  (630eb3bd4)
- two compile time problems, in `AstChecker` and the m68k `AsmOptimizer` (660915201)
- U94 passes on `master` now (76aed9e11) and is removed from `docs/UPSTREAM-ISSUES.md`
- U79: its repro passes on `master` (85d309f33), but a `ubyte` variable index into a byte array field still crashes
  the compiler; the item stays, with the new repro `bugs/u79_address_of_array_field_byte_index.p8`
- U87: the repro prints the right values on `master` because the register numbers no longer meet; the numbering is
  unchanged, so the item stays. U136 is narrowed to the cells other than `$73-$8a`
- checked on `master` at 660915201: all repros of `bugs/check.py`; only U79 (the old repro) and U94 pass. The repros that need an
  emulator (U31, U40, U49, U59, U62, U63, U66, U69, U71, U73, U74, U76, U80, U82-U87, U90, U92) give the same code
  in their own blocks as on `master` at ebb3cf8c5, apart from U87 (run on qemu68k, see above)

### LLVM branch only
- `C64Zeropage.kt`: upstream's removal of `$73-$8a` is taken, and the branch's U136 cells are added to it
- the `when` rewrite moved from `StatementOptimizer` to the new `WhenOptimizer`: the branch's two changes go with
  it, no jump table for the llvm targets (they make a switch) and no dangling end label when every choice body ends
  in a return or goto
- `SimplifiedAstMaker`: the branch keeps its U79 fix instead of upstream's rewrite of `&ptr^^.field[index]`, which
  fails the branch's tests with a `ubyte` index (an internal error on the IR targets, a wrong address on 6502)
- test files: the tests of both sides are kept; the test helpers take both `outputFile`/`loadAddress` and
  `ignoreFootguns`; the example sizes are upstream's, plus the differences the branch already had (its own fixes
  and zero page lists), which are the same as before the merge
- syntax files: the branch's keyword lists are kept (they have `union` and `enum` already)
- every symbol dump regenerated with `make symboldumps`

### Nothing for p8p8
- the prog8-coder skill and review prompt, design notes in `ideas/`, the cx16 `bullethell` example, the floatparse
  example and its tests (added, then removed), Amiga docs (41ba565b9, 5f9643930, f13fe6b60, 984a0b74a, 38ea1b769,
  e3e7ab57a, feb8faf43, 16c729c95, a7481874a)

## master 2a57b4d2a .. ebb3cf8c5, merged 2026-12-06

### Language and grammar
nothing

### Builtin functions
nothing

### Library
- Amiga: new modules `sockets` (bsdsocket.library) and `usergroup` (usergroup.library), with the library bases
  `sys.SocketBase` and `sys.UserGroupBase`, opened on demand and closed at exit (ebb3cf8c5)

### IR
nothing

### Errors and warnings
- `p.field` of a struct instance variable `p` is no longer "ambiguous symbol name, block name expected but found
  variable" (3ed627e5c)

### Command line
nothing

### Conventions of 6502 programs
nothing

### Bugs fixed
- `p.ptr^^` of a pointer field of a struct instance variable (read, written, or through an alias) used the pointer
  field itself (3ed627e5c); a `defer` that uses such a field is checked for subroutine-local state (3ed627e5c)
- `on x goto` with an array selector inside a loop body crashed; nested variable declarations are hoisted in a
  separate pass now, `NestedVarDeclHoisting`, which also runs after later rewrites (a932da220)
- comparing a constant-index element of a split word array with `<`, `<=`, `>` or `>=` on 6502 (ee91dc899)
- a module-level `%assert` that calls a builtin function crashed in `CallGraph` (e901a5a35)
- `b != false`, `b == false` and `b != true` of booleans are simplified like `b == true` (ba4353e0e)
- U34, U102 and U127 pass on `master` now (ee91dc899, e901a5a35, 3ed627e5c) and are removed from
  `docs/UPSTREAM-ISSUES.md`; the branch takes upstream's fixes (see below)
- U128: the swap of struct variables in a nested scope no longer crashes on `master` (a932da220); the NullPointerException
  for an element of a pointer field and the name clash of `swaptmp0` remain, so the item and its repro are narrowed
- checked on `master` at ebb3cf8c5: all repros of `bugs/check.py`; only U34, U102, U127 and U128 pass. The repros that
  need an emulator (U31, U40, U49, U59, U62, U63, U66, U69, U71, U73, U74, U76, U80, U82-U87, U90, U92) give the same
  code as on `master` at 2a57b4d2a

### LLVM branch only
- conflicts in `AssignmentGen.kt`, `ExpressionGen.kt` and `PointerAssignmentsGen.kt`: upstream's U127 fix taken, which
  has the same conditions as the branch's; the `startpointer is PtIdentifier` test is gone, as it is always true
- U34: the branch's `!e.splitWords` in `AsmGen.tryGetStaticAddress` removed, upstream returns null earlier for a split
  array. U102: the branch's change to `CallGraph.usedBlocks` reverted, upstream skips builtin placeholders
- U128: the branch keeps its `CodeDesugarer.after(Swap)` (`prog8_swaptmp_N` in the subroutine, an error for an element
  of a pointer field), next to upstream's hoisting
- Kotlin 2.5.0: its new warnings in branch-only code fixed (an unused `getOrPut` result, redundant `!!`, a cast and a
  safe call, and the deprecated `tasks.registering` of `installLocal`)
- conflicts in `TestStructInstances.kt` and `TestAssertDirective.kt`: the tests of both sides kept; in `AGENTS.md`: the
  branch's symbol dump list with upstream's Kotlin 2.5; in the language server's module list: `trs80` and `usergroup`
- the version is upstream's development version, `14.1-SNAPSHOT-llvm.1`

### Nothing for p8p8
- Kotlin 2.5.0, Gradle wrapper, clikt and CI updates, the agent skill and review prompt, the pamphlet and other docs
  (known parser limitations in `structpointers.rst`), Amiga examples (`iff`, `izxreader`, `nettest`), the IZX image
  format (EHB and HAM) and `scripts/amiga-export-izx.py`, `scripts/amigalibs2prog8.py`, and two notes in `ideas/`

## master a68b7138e .. 2a57b4d2a, merged 2026-11-29

### Language and grammar
nothing

### Builtin functions
nothing

### Library
- `compression.encode_rle` is in the new `shared_prog8_compression.p8`, in plain Prog8 and rewritten (same signature
  and output); m68k targets get it too. The virtual `decode_rle` tests `>= 128` instead of `if_neg` (3fb251fd2)

### IR
- a byte load or store at a pointer variable plus a constant offset loads the pointer with the normal identifier
  translation, at its full width (`loadm.p` for a pointer), and puts the offset in the displacement (3fb251fd2)

### Errors and warnings
nothing

### Command line
nothing

### Conventions of 6502 programs
nothing

### Bugs fixed
- on the 32-bit targets, `@(p + 1)` read the pointer variable as a word (3fb251fd2)
- U15 (virtual `compression` didn't compile, and `decode_rle` branched on flags a load doesn't set) passes on
  `master` now, fixed by 3fb251fd2; removed from `docs/UPSTREAM-ISSUES.md`. The branch keeps its own `decode_rle`
  (see below)
- checked on `master` at 2a57b4d2a: all repros of `bugs/check.py`; only U15 passes. The repros that need an emulator
  (U31, U40, U49, U59, U62, U63, U66, U69, U71, U73, U74, U76, U80, U82-U87, U90, U92) give the same .asm as on
  `master` at a68b7138e

### LLVM branch only
- conflicts in `AssignmentGen.kt` and `ExpressionGen.kt`: upstream's fix taken; the branch's `pointerBaseDt`, which
  did the same for these two cases and is used nowhere else, is removed
- with upstream's fix, `p[1]` of a pointer promoted to a constant (`^^ubyte p = &&regs`) becomes `load.p r,#p`, an
  immediate of the constant: `codeGenLlvm` lowered that as the address of the constant's global instead of its value,
  as the VM reads it. An immediate `#name` of a constant is its value now (`LlvmDataSymbols.constantValues`)
- conflict in `virtual/compression.p8`: the branch's version kept, which imports `shared_hosted_compression.p8` (also
  used by llvm16, llvm32 and llvm64). That keeps its `decode_rle` (pointer locals, so it works with 64-bit pointers);
  its `encode_rle` is replaced by upstream's through `%import shared_prog8_compression`
- conflict in `TestStackFrameLocals.kt`: both new tests kept
- conflict in the symbol dumps: regenerated; the version is 14.0 now (`14.0-llvm.1`)

### Nothing for p8p8
- `fileformats.rst` and other docs, the pamphlet, Amiga examples (`izx0reader` renamed `izxreader`, `3d`,
  `window3d`) and scripts (`amiga-export-izx0.py` renamed `amiga-export-izx.py`, `amigacc` removed, `cx16images.py`)

## master a3850d7fd .. a68b7138e, merged 2026-11-28

### Language and grammar
nothing

### Builtin functions
nothing

### Library
- `arena` on m68k and virtual: the state is a caller-owned `arena.Arena` struct; `init(^^Arena state, pointer
  base_addr, long size)`, `alloc(^^Arena state, long size)` and `reset(^^Arena state)` take it, so several arenas can
  be used at once. The 6502 arena keeps its one-slab API, so the `pointers` examples that use it (`animalgame`,
  `binarytree`, `hashtable`, `sortedlist`) build for 6502 targets only (8403bcda0)
- Amiga and qemu68k: `p8_sys_startup.terminate`, which `sys.exit` jumps to; on qemu68k it calls `cleanup_at_exit`
  before the halt (8403bcda0)
- Amiga `hwinfo`: `MemRegion` has a `priority` field, `MemHeader.Free` is a `long` (8403bcda0)
- Amiga `gfxtext`: `set_font(long font)` and `set_glyph(ubyte codepoint, long rows)` (5d555216f); `easygfx`:
  `active_screen()` (0b3aaa513)

### IR
- nothing in the instructions; `MemoryAddress.toHex()` pads an address to 2, 4, 6 or 8 hex digits, so
  `[$2]` is written `[$02]` (f305c28b8)

### Errors and warnings
- the warning "this store may rebuild a scratch pointer ..." for `@(base + index) = value` is now the info "slow
  store; use a zero-page base with a ubyte index if possible"; it also looks at a word base on the right of the `+`,
  and stays quiet for a base that may still end up in zero page (0b3aaa513)

### Command line
nothing

### Conventions of 6502 programs
nothing (`toHex()` of a number from $10000 to $ffffff has 6 digits instead of 8, which only m68k addresses use,
f305c28b8)

### Bugs fixed
- m68k: `andi`, `ori`, `eori` and `not` on a value in an address register go through d0 (65a020710); this is U41,
  which passes on `master` now and is removed from `docs/UPSTREAM-ISSUES.md`
- U126 (`p.x = 0` on a direct struct variable crashed the IR targets): fixed on `master` with the same `STOREZM` as
  the branch (8403bcda0); removed from `docs/UPSTREAM-ISSUES.md`
- `scripts/bmx.py` with 16 colors (8ae8cd096)
- checked on `master` at a68b7138e: all repros of `bugs/check.py`; only U41 and U126 pass. The repros that need an
  emulator (U31, U40, U49, U59, U62, U63, U66, U69, U71, U73, U74, U76, U80, U82-U87, U90, U92) give the same .asm
  as on `master` at a3850d7fd, apart from the m68k hex formatting and the qemu68k exit routine

### LLVM branch only
- the llvm32 and llvm64 `arena` (`shared_aligned_long_arena.p8`) takes an `arena.Arena` state like the m68k and
  virtual one, so a program written for virtual builds for them too; it still aligns allocations to 8 bytes. llvm16
  keeps the 6502 arena, so the llvm arena test program, which now uses two arenas, is not built for llvm16
- the four `pointers` examples on the 6502 arena are no longer in the virtual list of `TestCompilerOnExamples`, as
  upstream did; `scripts/llvm-opt-check.py` skips them, as they don't compile for llvm64 any more
- conflict in `InstrBitwise.kt` (U41): upstream's code taken for the immediate forms and `not`; the branch's handling
  of the register forms (`and`/`or`/`eor` with an address register destination), which upstream doesn't have, is kept
- conflict in `TestCompilerOnExamples.kt`: upstream's sizes for `fountain-virtual`, the branch's for `sorting`
  (470 instructions against 452 on `master`, a difference from before this merge) and `textelite`
- the error for an llvm16 load address beyond 16 bits shows it with 6 hex digits (`$012000`), from the new `toHex()`
- conflicts in `libraries.rst` (the arena, with the llvm alignment note) and `todo.rst` (both sides' items)
- conflict in the Amiga symbol dumps: regenerated

### Nothing for p8p8
- the Prog8 pamphlet (`whatisprog8.html`), `ideas/` documents (variadic subroutines, Amiga library), the `sysinfo` and
  `blitcop` Amiga examples, the agent prompts, `cx16images.py`, and `todo.rst`

## master 32f82e9e1 .. a3850d7fd, merged 2026-11-22

### Language and grammar
- `swap()` works on struct variables and on elements of struct arrays: the values are exchanged with three
  `sys.memcopy` through a temporary struct variable (48a826db0)
- a direct struct variable can have a struct type from another block or module; such a block or module is not removed
  as unused (5dcf746d9)

### Builtin functions
- `swap`: see above

### Library
- Amiga `custom`: interrupt handlers for bare-metal programs: `set_handler`/`restore_handler` for a level (1-7, a
  Prog8 sub without floats), `set_level3_handler`, `enable_irq`/`disable_irq`/`ack_irq` with the `INTF_*` constants,
  `set_ciaa_handler`/`set_ciab_handler` and their `_timer_` and `_tod_` names, `enable_`/`disable_` `ciaa`/`ciab`,
  `read_ciaa_icr`/`read_ciab_icr`, and `restore_system` restores the handlers (35de1c328)

### IR
- nothing in the format; a field of a direct struct variable is loaded and stored with a direct memory operand
  (`loadm`, `storem`, `[prog8_struct_instances.main_p+3]`, or the address plus the offset for a memory-mapped one)
  instead of a pointer register; array fields and chains still use one (5dcf746d9, f7529dbd2)

### Errors and warnings
- new info for `swap()` of struct variables: it "copies the whole struct value" (48a826db0)

### Command line
nothing

### Conventions of 6502 programs
- byte, word and float fields of a direct struct variable use absolute addressing instead of a zero page pointer
  (c9f874c55)

### Bugs fixed
- `-newcodegen` ignored the offset that comes with a fixed address (5dcf746d9)
- U1 (an unused `%import lists` crashed the compiler) passes on `master` now, fixed by 5dcf746d9; removed from
  `docs/UPSTREAM-ISSUES.md`
- checked on `master` at a3850d7fd: all repros of `bugs/check.py`; only U1 passes. The repros that need an emulator
  (U31, U40, U49, U59, U62, U63, U66, U69, U71, U73, U74, U76, U80, U82-U87, U90, U92) give the same .asm as on
  `master` at 32f82e9e1
- new bugs on `master`, fixed in the merge because they break programs that worked before or crash the compiler:
  U126 (`p.x = 0` on a direct struct variable crashes the IR targets), U127 (`p.ptr^^ = value` writes the pointer
  itself), U128 (`swap` of struct variables in an `if` or a loop crashes), U129 (`q.f -= 2.0` crashes the IR optimizer,
  an older bug)

### LLVM branch only
- the direct memory operands need no change in `codeGenLlvm`; the output programs of `TestLlvmCompiler` have a new
  program for fields of direct struct variables and swaps
- conflict in `IRUnusedCodeRemover.kt` (U1): upstream's fix taken
- conflict in `UnusedCodeRemover.kt`: the branch's `force_output` and upstream's struct declarations both keep a module
- conflict in the symbol dumps: regenerated

### Nothing for p8p8
- two Amiga examples (`vertb-demo`, `tod-alarm-demo`), the Amiga library docs, the `ideas/` plans and `todo.rst`
  (f8ff64ffd), and the version, 14.0-BETA4 (a3850d7fd)

## master df16719e7 .. 32f82e9e1, merged 2026-11-21

### Language and grammar
- direct struct variables, on every target: `Point p`, `Point p = [1, 2]`, `Point p = Point:[x=1, y=2]`, with
  field access `p.x`, whole-struct copy `q = p` (a byte copy, `sys.memcopy` on IR targets), `&p` and `&&p`, also
  in static initializer data (`^^Point[] ptrs = [&&p1, &&p2]`, a pointer field of another instance). They are
  always static storage, also inside a subroutine, where the initializer is load-time data applied once; they
  can't be subroutine parameters or return values, and `p = ptr^^` or `ptr^^ = p` is not supported
  (e954d8b70, c1afe4856, 074bc2ce9, 684223990)
- memory-mapped single struct instances: `&Point regs = $d000`, with no initializer (e92a79c88)
- a struct type declared inside a subroutine can be used for a direct struct variable there (32f82e9e1)
- an array literal of struct instances of one type infers as an array of that struct (e954d8b70)

### Builtin functions
- `sizeof` accepts a struct instance and returns `uword` instead of `ubyte` (e954d8b70, 1829191db)

### Library
- Amiga: new module `hwinfo` for bare-metal programs: `gather()` fills `ready`, `cpu` (enum `CPU`), `fpu`,
  `VBR`, `videomode` (enum `VIDEO`), `chipset`, `kickVersion`, `floppyCount`, and the `MemRegion` arrays
  `chipRegion`, `slowRegions`/`slowCount` and `fastRegions`/`fastCount` (bcb4feebf)
- Amiga `sprites`: the AGA routines no longer read the write-only `BPLCON3`/`BPLCON4`; they keep a shadow of the
  sprite resolution instead (c883b460a)

### IR
- nothing in the format; a direct struct variable is a struct instance named
  `prog8_struct_instances.<scope with _ for .>_<name>` (for example `prog8_struct_instances.main_start_p`), and code
  takes its address with `load` of that label, or of the fixed address for a memory-mapped one (e954d8b70,
  074bc2ce9, 684223990)

### Errors and warnings
- gone: "struct instances cannot be declared directly ..." and "struct instances cannot be declared as
  memory-mapped currently ..." (e954d8b70, c1afe4856, e92a79c88)
- the m68k asmsub clobbers message says "registers it changes (D2-D6/A2-A4/FP2-FP7, and D7 or A5 when it uses
  them)" (c883b460a)
- no frame-address escape warning for a direct struct variable (e954d8b70)

### Command line
nothing

### Conventions of 6502 programs
- direct struct variables are in a block `prog8_struct_instances` (or its BSS variant when uninitialized or a
  union); references use the `p8i_` prefix where the declaration has `p8v_` (c1afe4856)

### Bugs fixed
- the symbol prefixer crashed on a struct field access whose left side isn't an array element, in a block with
  `no_symbol_prefixing` (19a8d45a0)
- `&p` in static initializer data gave broken symbol references (074bc2ce9)
- U64 (`-newcodegen` called `prog8_lib.multiply_bytes`) passes on `master` now, fixed by e92a79c88 the same way as
  the branch; removed from `docs/UPSTREAM-ISSUES.md`
- checked on `master` at 32f82e9e1: all repros of `bugs/check.py`; only U64 passes. The repros that need an
  emulator (U31, U40, U49, U59, U62, U63, U66, U69, U71, U73, U74, U76, U80, U82-U87, U90, U92) give the same
  .asm as on `master` at df16719e7

### LLVM branch only
- direct struct variables work on the llvm targets with no change: a test program gives the VM's output on
  llvm64, llvm32 (wasm), llvm16 on mos-sim, Z80 and 6809, and is now in `TestLlvmCompiler`'s output programs
- the llvm warning for a recursive subroutine that keeps static storage names its direct struct variables too
  (their IR names carry no scope, so `StackLocals` matches the flattened subroutine name)
- `structpointers.rst` and `variables.rst`: the llvm targets in upstream's notes on the untyped `&` and on where
  locals live
- conflict in `ExpressionGen.kt`: upstream removed the dead struct instance deref branch that the branch had
  edited; upstream's version taken
- conflict in `ArrayLiteral.inferType`: upstream's struct instance case before the branch's null pointer rule
- conflict in the language server's module list: the branch's `fileio`, upstream's `hwinfo`
- conflict in the symbol dumps: regenerated
- conflict in `TestCompilerOnExamples.kt`: upstream's `fibonacci` sizes, the branch's `fractal-tree` (U76)

### Nothing for p8p8
- Amiga examples (beachballs, `rasters` removed), the m68k `D7` loop counter named and documented, the vasm/vlink
  mirror links, `README.md`, review prompts, `todo.rst` items about struct instances, and docs (c883b460a,
  1829191db, c7147fe3e)

## master 8f50c2ed1 .. df16719e7, merged 2026-11-18

### Language and grammar
nothing

### Builtin functions
nothing

### Library
- Amiga: new module `sprites` for hardware sprites: OCS (`enable`, `disable`, `hide`, `attach`, positions), ECS
  16-color attached sprites, and AGA 16/32/64 pixel wide sprites (`aga_init`, `aga_pos`, `aga_set_width`,
  `aga_set_colors16` and more), with the constants `AgaWidth`, `Priority`, `SPRITE_H_OFFSET` and `SPRITE_V_OFFSET`
  (eb0e28cc8, a59929fa9, f462a2287, 7ea43f659, 39fee2d0f)
- Amiga: the module `text` is renamed `gfxtext` (`init`, `char`, `print`); `%import text` no longer resolves
  (1cd473608)
- Amiga `copper`, `custom`, `mobs` and `playfield`: small changes for the sprites (eb0e28cc8)
- `petgfx` (c64, c128, pet32, and now cx16): drawing modes `Mode::Draw`/`Erase`/`Xor` with `draw_mode()`,
  `erase_mode()`, `xor_mode()` and the variable `mode`, `clear_screen()`, and `line` in any direction; it reads the
  screen with `txt.getchr()` instead of `cbm.Screen` (631579e75)

### IR
- nothing in the format; a constant assigned to a pointer is no longer cut to 16 bits on targets with wider
  pointers (a59929fa9)

### Errors and warnings
nothing

### Command line
nothing

### Conventions of 6502 programs
nothing

### Bugs fixed
- IR: a pointer constant above 65535 was cut to 16 bits in an assignment on the m68k and virtual targets (a59929fa9;
  the branch had the same fix)
- m68k: an explicit alignment (`@align64`, `@alignpage`, `@alignword`) of a variable or array was ignored
  (16c34f9fb)
- checked on `master` at df16719e7: all repros of `bugs/check.py`, and U85 in qemu, whose code this merge changed;
  none passes

### LLVM branch only
- conflict in `AssignmentGen.kt`: upstream's version of the same pointer constant fix taken
- the branch's new m68k data paths (U78: an all-zero array from a .p8ir file, U85: float arrays) respect an explicit
  alignment too, as upstream's do now
- conflict in `TestPointers.kt`: the branch's two tests kept next to upstream's new one
- conflict in the language server's module list: the branch's `fileio` and `trs80`, upstream's `gfxtext`
- conflict in the symbol dumps: regenerated
- conflict in `TestCompilerOnExamples.kt`: the pet32 sizes are upstream's plus the 55 bytes of the branch's U49 fix

### Nothing for p8p8
- Amiga sprite examples (`beachballs-sprites`, `-sprites16`, `-sprites64`), `scripts/amiga-bobspriteconv.py`, the
  `petswirl` example moved to `examples/petswirl.p8` for all CBM targets, docs, skills and `ideas/` notes
  (eb0e28cc8, 39fee2d0f, df16719e7)

## master de17e7953 .. 8f50c2ed1, merged 2026-11-16

Merge commit `431ce7eab`.

### Language and grammar
nothing

### Builtin functions
nothing

### Library
- `strings`, edge cases (b9fae1820): `split` stops at trailing whitespace instead of looping forever; `rstrip` and
  `rtrim` of a string of only whitespace give an empty string; `next_token` skips leading and repeated delimiters,
  so it no longer returns empty tokens; `findstr` with an empty needle gives 0, found; on the VM `left`, `right`
  and `slice` with length 0, and `find`, `find_eol` and `rfind` of an empty string, no longer run a loop of 256;
  6502 `nappend` with a maximum below the target's length returns that length, and `ncopy` with a maximum of 0
  gives an empty string. `libraries.rst` now documents `find_eol` and `findstr`
- Amiga `custom`: CIA timer and time-of-day routines `timer_start`, `timer_stop`, `timer_value`, `timer_flag`,
  `tod_read`, `tod_write`, `tod_alarm_set`, `tod_alarm_enable`, with the constants `CIA::A`/`B`, `TIMER::A`/`B` and
  `CIAICRF_ALRM` (93bab5be7)
- Amiga: new module `mobs` with the structs `Mob`, `Bob`, `Sprite` and position, distance and collision helpers
  (7f22c9167, 1c4238d18, 973e18010)
- Amiga `blitter`: new `draw_bob(^^mobs.Bob bob @A0, ^^pointer planes @A1, uword row_bytes @D0)`, and the last
  parameter of `copy_rect` is a `bool descending` instead of a `ubyte` (d9fe4718d); `playfield.flip_copper`
  (d9fe4718d); `waitvsync` fixed (8d89a41d6)

### IR
nothing

### Errors and warnings
- new 6502 warning "this store may rebuild a scratch pointer (many cpu cycles); consider a zero-page uword base
  with a byte index, or a fixed-address page array" for a memory write `@(base + offset)` that isn't one of the
  cheap forms, outside library modules; `-ignorefootguns` turns it off (5ae359154, b75793215)
- a struct field that is itself a struct instance gives "no support for nested structs at 'name'" instead of
  "invalid struct field type" (d9fe4718d)

### Command line
nothing

### Conventions of 6502 programs
- nothing new; 6502 code generation reuses a pointer over adjacent memory stores, keeps loads over indexed stores,
  and needs no stack saves for stores to a constant base plus a byte index (7f743cba1, 5feeadf4c, 80a055508,
  52bde28ed, with a 65C02 fix in b75793215)

### Bugs fixed
- inlining a subroutine that dereferences a pointer parameter (`p.field`) kept the parameter's name in the inlined
  expression, so two calls with different arguments were taken as the same value (656899ab6)
- m68k: the square of a long used `mulu.l`, which the 68000 doesn't have (7f22c9167)
- the `strings` edge cases above
- checked on `master` at 8f50c2ed1: all repros of `bugs/check.py`, and U66, U71, U74 and U76 in x16emu, whose code
  this merge changed; none passes

### LLVM branch only
- `next_token` of the llvm16, llvm32 and llvm64 `strings` modules (which don't use the shared one) gets upstream's
  fix; the other `strings` edge cases already worked there. A program with all of them prints the same on
  virtual, llvm64, llvm32 and llvm16 (mos-sim)
- `math.ctzl`, `reversel` and `popcount` of a long, which the reworded long docs point to, exist on virtual and
  m68k only; the llvm targets lack them, like the 6502 targets
- `variables.rst`, upstream's new note on `pointer` and `long`: llvm32 added to the 32-bit targets, and llvm64's
  8-byte pointer
- conflict in `AstChecker.kt`, struct fields: upstream's nested-struct message, with the branch's
  `checkQuadSupported`
- conflict in the `prog8-coder` skill: the branch's quad types and llvm pointer sizes, with upstream's text on
  long
- conflict in `TestExecution6502.kt` (an import) and in the symbol dumps (version header): dumps regenerated
- conflict in `TestCompilerOnExamples.kt`: the sizes the merged compiler builds; each differs from upstream's by
  the branch's own code, as the asm shows (U32, U76, the VM `txt.eof`, the branch's `memcmp`)

### Nothing for p8p8
- m68k struct sizes and offsets are `rs` blocks in the .asm instead of computed `equ` values (973e18010)
- the long docs and skills, `ideas/` notes, amiga examples (`beachballs`, `hwtimers`, `penrose-triangle-os`
  renamed to `penrose-triangle`), the vasm/vlink version note in `compiling.rst`, a stray binary `amiga2/3d`, and
  expected sizes (28a708996, 93bab5be7, 7f22c9167, d9fe4718d, b75793215, 8f50c2ed1)

## master e13ac65c7 .. de17e7953, merged 2026-11-14

Merge commit `f054e064e`.

### Language and grammar
nothing

### Builtin functions
nothing

### Library
- `lineclip`: the 6502 and generic `frac` (used by `lineclip.clip`) does its 32/16 division with one quotient
  register instead of two; the results are the same (0d0b565d2)
- m68k `lineclip`: `frac` is an inline asmsub with `muls.w`/`divs.w` (0d0b565d2)

### IR
- nothing in the file format; there is a new allocation hint `MUST_SPILL` for the m68k register allocator, which
  isn't written to `.p8ir` files (0d0b565d2)

### Errors and warnings
- the info "a large number of return values incurs a substantial value copying overhead" is no longer given for
  subroutines in library modules (70c4921a3)
- the m68k register allocation statistics and the "(N instructions in M chunks, R registers)" line of the IR writer
  are not printed when 64tass/vasm output is quiet (`asmQuiet`) (70c4921a3)

### Command line
nothing

### Conventions of 6502 programs
nothing

### Bugs fixed
- 6502: an if expression assigned to a byte or bool target whose type differs from the expression's, both of
  them byte or bool types, crashed the code generator (`Failed requirement` in `IfExpressionAsmGen`) (77ad14c13)
- m68k: multi-value returns were corrupted by the caller's moves and the callee's epilogue, and a multi-value
  return with floats crashed the compiler or clobbered fp0; int and float vregs could share a frame slot
  (0d0b565d2, fec84d50b)
- U57 (a subroutine that returns a float with other values crashes the IR code generator) passes on `master` now,
  fixed by fec84d50b; removed from `docs/UPSTREAM-ISSUES.md`
- U17 (the VM crashes at the end of the input) passes on `master` too, fixed by 7a23ccb6d, which an earlier merge
  had already brought in; removed from `docs/UPSTREAM-ISSUES.md`. The branch keeps its own version of that code,
  which ends the program with exit status 1
- checked on `master` at de17e7953: U1-U49 with their repros, and U58, U69 and U73, whose code this merge
  changed; all of them except U17 and U57 still fail. No incoming commit changes code the other items are about

### LLVM branch only
- conflict in `IRCodeGen.kt`, the translation of a multi-value `return`: the branch's fixes of U58 (all values
  evaluated before any is stored, the first stored last) and U69 (no moves when the called routine returns in the
  same registers, otherwise all loaded before any store) are kept, with upstream's float path through
  `loadFromCpuRegister`/`setCpuRegister` and its rule that a float store into fp0 comes after all others; the
  m68k hardware store of `setCpuRegister` is upstream's
- conflict in `IfExpressionAsmGen.kt`: the requirement allows both upstream's byte/bool case and the branch's
  arrays (U9)
- conflict in `examples/textelite.p8`: upstream's `pointer` types in `soup()` taken; it builds for virtual,
  llvm32, llvm64, c64 and cx16
- conflict in `docs/source/todo.rst`: upstream moved "Won't do's or deferred" to the end; the branch's two items
  there (the optimizer on llvm, the static locals of llvm subroutines) moved with it
- conflict in `TestCompilerOnExamples.kt`: the sizes the merged compiler builds (bsieve and the cx16 pcmaudio
  examples keep the branch's, `pointers/sorting` and `sortedlist` changed upstream), plus the branch's virtual
  `textelite` entry

### Nothing for p8p8
- cleanups of the amiga, c64, cx16, pointers and other examples, `libraries.rst` saying syslib is always
  imported, a todo item about faster small divisions, and the kotest and mordant updates (fd1d4378b, 1d746f2ab,
  de17e7953, 72b432040)

## master 31bba5147 .. e13ac65c7, merged 2026-11-13

Merge commit `7325812c1`.

### Language and grammar
nothing

### Builtin functions
nothing

### Library
- cx16: the deprecated `psg` module is gone, and `psg2` is renamed to `psg`; `import psg2` no longer resolves, and
  code that used the old `psg` API has to move to the new one (f82c8f87a)
- c64 `vera_psg` keeps the API of the new `psg` (only its comments changed) (f82c8f87a)
- Amiga `blitter`: `masked_blit` takes a `ubyte shift @D5` as its last argument, and there is a new
  `erase(long mask @A0, long dst @A1, uword width_words @D0, uword height @D1, uword mask_mod @D2,
  uword dst_mod @D3, ubyte shift @D4)` (e13ac65c7)
- m68k `floats.EPSILON` is 1.401298464e-45, the smallest single-precision value (5bfeb173d)
- comments only: c64 and cx16 `cbm.STROUT`, `cbm.RDTIM`, `cx16.mouse_get` and some cx16 `floats` ROM routines
  (1e7d3b26f)

### IR
nothing

### Errors and warnings
- a program that uses floats gets the warning that it needs a 68020 and an FPU on amiga1200 too, not only on
  amiga500 (5bfeb173d)
- the Amiga targets name Copperline instead of FS-UAE as the `-emu` emulator in their message (5bfeb173d)

### Command line
nothing

### Conventions of 6502 programs
nothing

### Bugs fixed
- nothing in `docs/UPSTREAM-ISSUES.md`: no incoming commit changes code that an item is about

### LLVM branch only
- conflicts in the syntax files: the branch's keyword lists (with the quad builtins, and without the module names
  `psg`/`psg2` that it had already taken out of the builtin lists) are kept; the Notepad++ module lists get
  upstream's `psg2` to `psg`
- conflicts in the symbol dumps (the version header only): every dump regenerated with `make symboldumps`; the Amiga
  dumps now show the branch's quad signatures of the builtin functions, where they were upstream's text before

### Nothing for p8p8
- m68k documentation, the `/review-p8` agent command, and the cx16 examples moved to the new `psg` (dd2d1eed5,
  1e7d3b26f, f82c8f87a)

## master d0391a3db .. 31bba5147, merged 2026-11-12

Merge commit `367e051a3`.

### Language and grammar
- nothing new; `variables.rst` now documents that a `str` value can be assigned to a `long` variable without a
  cast, on every target (8562414a4)

### Builtin functions
nothing

### Library
nothing

### IR
nothing

### Errors and warnings
nothing

### Command line
- nothing new; the m68k targets are no longer called experimental in the `-target` help (8562414a4)

### Conventions of 6502 programs
nothing

### Bugs fixed
- m68k: a call with arguments in hardware registers could overwrite an argument before it was moved; the moves
  are now scheduled (37546f8e7)

### LLVM branch only
- conflict in the `-target` list of `compiling.rst`: both sides' entries kept

### Nothing for p8p8
- m68k status docs, the `/review-p8` agent command and skill updates (8562414a4, 31bba5147)
