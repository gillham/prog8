# Upstream Prog8 issues

Bugs found while working on the `llvm` branch that are also on `master` and have nothing to do with the llvm targets
or quad support. Each repro was checked on a compiler built from `master` at `8bcd17674`, the virtual and cx16 targets,
and all of them still fail on `master` at `660915201`.
"Branch" says whether `llvm` already has a fix that could be sent upstream.

Keeping the list: add new items at the end with the next number, and remove an item once its repro passes on `master`.

---

**U2. The inliner substitutes raw arguments, so a typed pointer keeps scaled pointer arithmetic**
- Where: `codeOptimizers/Inliner.kt` (parameter substitution).
- Repro (virtual): `sub ident(long a) -> long { return a }` and `ident(np) + 1 - (np as long)` with `np` a `^^Node`
  gives -3997 with optimization and 1 without.
- Branch: fixed, `Inliner.argumentAsParameter` casts the argument to the parameter type when exactly one of them is a
  pointer.

**U3. A valid `(x / C1) / C2` gives a type error**
- Repro: `uword x = 60000` then `x = x / 1000 / 600`: `value type long doesn't match target type uword`, with and
  without optimization. `ConstantFoldingOptimizer` merges the two divisions into one by 600000, which is a long.
- Branch: fixed, the divisions are only merged when the product of the constants fits the operand's type.

**U4. `pp[i] += 2` through a `^^pointer` crashes on cx16**
- Repro: `^^pointer pp = &slots`, `pp[i] = &buf`, `pp[i] += 2`:
  `NotImplementedError: inplace modification of pointer array`.
- Cause: `^^pointer` became a pointer to a bare POINTER (`Antlr2KotlinVisitor.pointerDatatypeFor`), whose element size
  fell back to the pointer's own size.
- Branch: fixed, `^^pointer` is `^^uword`/`^^long` for the target's pointer size, and `DataType.size()` throws for a
  pointer without an element type.

**U5. The optimizer turns `0 - x` on a uword into an invalid negation**
- Repro: `uword low = 5`, `uword x = 0 - low`: `value type word doesn't match target type uword` with optimization;
  `-noopt` compiles it and gives 65531.
- Branch: fixed, `ExpressionSimplifier` only rewrites `0 - x` for signed operands.

**U6. A local pointer initialized with a cast literal crashes the compiler**
- Repro: `^^ubyte @shared p = $1000 as ^^ubyte` in a subroutine: `IllegalArgumentException: numeric literal typecast
  should have been resolved at the compiler Ast level`.
- Branch: fixed.

**U7. 6502: indexing a uword or pointer struct field uses the field's own address**
- Repro: `struct Node { ubyte kind  uword data }`, `^^Node n = ^^Node : [1, &buf]`, `ubyte v = 5`, `n.data[2] = v`
  on cx16: `NotImplementedError: asmVarname for array with pointer`. The other forms compile, but read and write at
  `n + offset(data) + index`, inside the struct, instead of at the address `data` holds plus the index:
  `n.data[2]`, `n.data[i]`, `n.data[3] = 99` and the same through a `^^ubyte` field all give wrong results.
- Branch: fixed in `PointerAssignmentsGen.deref` (a uword field is loaded like a pointer field),
  `AssignmentAsmGen` (constant-index reads), and `PrimitiveAssignmentsGen.assignVariableByte` (checks for the
  pointer target before the constant index); checked with ksim65 and x16emu.

**U8. A constant address above `$7fff_ffff` reads address 0 on the VM**
- Repro: `ubyte @shared x = @($ffff_ffff)` or `peek($ffff_ffff)` on virtual compiles to `loadm.b r1.b,[$0]`. The
  literal is the long -1 (the same 32 bits), and `Double.toUInt()` saturates it to 0. Writes such as
  `@($ffff_ffff) = 5` and `poke($ffff_fff0, 5)` are rejected with "address out of range", and `peekw($ffff_fffe)`
  gives `no implicit cast available from BYTE to UWORD for value -2.0`.
- Branch: fixed, the IR codegen converts constant addresses through `Long` (`PtNumber.addressValue()`), so -1 is
  `$ffffffff`; the writes and `peekw` already compiled here because of the branch's handling of such literals.

**U9. `return if c arr1 else arr2` crashes the 6502 codegen**
- Repro: `sub f(ubyte c) -> uword { return if c==0 arr1 else arr2 }` on cx16:
  `IllegalArgumentException: Failed requirement` at `IfExpressionAsmGen.assignIfExpression`. A returned array stands
  for its address, but the requirement only allows a string or pointer if expression for a uword or pointer target.
  (An assignment `uword s = if c arr1 else arr2` is rejected on purpose, as `uword s = arr1` is; `&arr1` gives the
  address there.)
- Branch: fixed, the requirement also allows an if expression of arrays; on x16emu it returns the right addresses.

**U10. An address list with a 0 in a pointer array is rejected with a misleading message**
- Repro: `^^ubyte[3] arr = [&&a, &&b, 0]` on cx16: `value has incompatible type (ubyte[]) for the variable
  (^^ubyte[]) (the variable is a split word array)`. The 0 (a null pointer) makes `ArrayLiteral.guessDatatype` treat
  the list as numbers, where the ubyte wins. With `@nosplit` the message still says the variable is split.
- Branch: fixed, a 0 among pointers doesn't decide the array type, the pointer array element check accepts it
  (and says "pointer array element" instead of "struct initializer element"), and the split note respects `@nosplit`.

**U11. `p^^ += 5` followed by `p^^++` on a long crashes the compiler**
- Repro: `long @shared p = $4000`, `p^^ += 5`, `p^^++`: `IllegalArgumentException: numeric literal type should be
  numeric or bool: UNDEFINED` from `StatementReorderer`. One such statement on its own gives a clean error.
- Branch: fixed, a clean error ("invalid assignment value").

**U12. Consecutive increments of a typed pointer crash the compiler**
- Repro: `^^uword @shared p = 1000`, `p++`, `p++` on cx16 or virtual: `FatalAstException: pointer literals should not
  be created` from `StatementReorderer`, which merges the additions into one with a constant of the pointer type.
- Branch: fixed, the constant gets the target's integer address type.

**U13. `buffers` doesn't compile on virtual**
- Repro: `%import buffers`: `value type long doesn't match target type uword` at `uword buffer_ptr = memory(...)`.
- Branch: fixed, `^^ubyte buffer_ptr`; the same code size on c64.

**U14. `wavfile` doesn't compile on virtual**
- Repro: `%import wavfile`: `indexing requires an iterable, address long, or pointer variable`.
- Branch: fixed, `^^ubyte @zp header` and `data_offset = (header - wav_data) as uword + 8`; 4 bytes smaller on cx16.

**U16. virtual `strings.contains` and `diskio.f_readline` depend on undefined status flags**
- `contains` reads the carry after `find()` returns. `f_readline` tests `if_z` after `size++` for its length limit,
  and returns its status only in the carry.
- Repro: reading a file with a 300 character line and then a short one: two `f_readline` calls give 255 and 255.
- Branch: fixed, `contains` uses `find`'s bool, and `f_readline` returns `size, status` like the cx16 and c64
  versions.

**U18. The VM and llvm silently accept status branches whose flags are undefined**
- On the IR only comparisons set the status flags (and shifts, rotates and `set_carry`/`clear_carry` the carry), so
  an `if_xx` after a load or an increment branches on stale flags (U15, U16).
- Branch: `AstChecker` warns about such a branch on the virtual and llvm targets.

**U19. Docs: `popf` says the value was pushed by `pushl`**
- Where: `docs/source/libraries.rst`, the `popf` entry.
- Branch: fixed, it says `pushf`.

**U20. Shifting a long by a word or long variable crashes the IR codegen**
- Repro: `long @shared q = 1`, `uword @shared n = 3`, `q <<= n` (or `q = q << n`, `q >>= n`) on virtual:
  `IllegalArgumentException: register r2 given multiple types! LONG and BYTE`. `TypecastsAdder` widens the count to
  the left operand's type, while the IR shift instructions take a byte count. The 6502 code compiles it and uses the
  count's low byte.
- Branch: fixed, `ExpressionGen.translateShiftCount` narrows a wider count to its low byte (`LSIGB`), for the
  in-place and the expression shifts.

**U21. A `@nosplit` pointer array becomes a uword array on targets with wider pointers**
- Repro (virtual): `^^ubyte[2] @nosplit arr = [&&a, &&b]` then `^^ubyte p = arr[0]`:
  `incompatible value type, can only assign long or identical pointer type`. `VariousCleanups` turns a `@nosplit`
  pointer array into a `uword` array, whatever the target's pointer size.
- Branch: fixed, it becomes an array of the target's pointer-sized integer (`pointerBaseType`), so `long` on the VM
  and `uword` on 6502.

**U22. No warning when a struct initializer gives a pointer field a split word array**
- Repro (cx16): `uword[4] words` (split), `^^Node n = ^^Node : [1, &buf, &buf, &words]` with `^^uword` fields:
  no warning that the field then reads the split array as consecutive words. (The undefined `p8v_words` symbol in
  the struct data was fixed on master in 2627c6ff1.)
- Branch: fixed, a pointer field given a split word array gets the same warning as a variable.

**U23. `sgn` of an unsigned value gives -1 on the VM**
- Repro: `uword uw = 40000`, `ubyte ub = 200`, `txt.print_b(sgn(uw))` and `txt.print_b(sgn(ub))` on virtual print -1 -1;
  the compiler's own warning says the result for an unsigned type "is always 0 or 1", and cx16 gives 1 1. The IR's
  `SGN` instruction reads its operand as signed.
- Branch: fixed, `BuiltinFuncGen.funcSgn` compares an unsigned value with 0 instead of using `SGN`.

**U24. `on..goto` inside a loop body crashes the compiler**
- Repro: `for i in 0 to 4 { on i call (a, b, c) }` on any target stops with an internal error, "there are leftover
  vardecls in the nested scope ... they should have been moved/placed in the declaration scope (subroutine) by now".
  `CodeDesugarer` puts the generated label array (and the temporary for a computed index) in the nearest scope, which
  is the loop body.
- Branch: fixed, both declarations go in the subroutine.

**U25. `repeat 1` crashes the IR code generator without optimizations**
- Repro: `repeat 1 { count++ }` (or a variable that is folded to 1) compiled with `-noopt` for virtual stops with an
  internal error, "defer should have been transformed". `IRCodeGen.translate(PtRepeatLoop)` translates all children
  of the loop for a count of 1, which includes the count itself.
- Branch: fixed, it translates only the loop body.

**U26. A signed right shift of an array element at a constant index is a logical shift on the VM**
- Repro: `byte[3] barray`, `barray[1] = -128`, `barray[1] >>= 1` gives 64 instead of -64 on virtual; the same for
  `word` arrays, split or not. `compiler/test/arithmetic/bitshift2.p8` reports it as ">> b array error". With a
  variable index the result is right. `AssignmentGen.operatorShiftRightInplace` always uses `LSRM`/`LSRNM` for a
  constant index.
- Branch: fixed, it uses `ASRM`/`ASRNM` for signed elements.

**U28. A struct pointer cast to `pointer` and passed to a parameter of another struct pointer type crashes the 6502 codegen**
- Repro: `struct A { ubyte x }`, `struct B { uword y }`, `sub show(^^B b)`, `^^A a = 1000`, `show(a as pointer)` on c64 or
  cx16 with `-noopt`: `AssemblyError: argument type incompatible` (with optimization the call is inlined here, but not
  in larger programs). `pointer` is `uword` on 6502, and `BeforeAsmTypecastCleaner` removes every pointer to uword
  cast outside pointer arithmetic, so the codegen gets a `^^A` argument for a `^^B` parameter.
- Branch: fixed, the cast stays on a call argument that isn't assignable to its parameter without it.

**U29. A memory access outside the VM's memory ends with a Java stack trace**
- Repro: `long @shared address = $efbeaddb`, `cx16.r0L = @(address)` on virtual (or following a garbage pointer):
  `java.lang.ArrayIndexOutOfBoundsException` from `Memory.getUB` with a stack trace, which looks like a compiler crash.
- Branch: fixed, `Memory` throws a `MemoryAccessException` with the address, and the VM reports it as a VM error with
  the instruction and the nearest source line, and ends with exit status 1.

**U30. A load through a pointer variable is fused with its increment past a second read of the variable**
- Repro: `sub scan(^^ubyte s)` with `while s^^ != 0 { txt.chrout(s^^)  c = s^^ & $ff  txt.chrout(lsb(c))  s++ }` and
  `scan("abc")` prints `ab bc c` on virtual instead of `aa bb cc` (right with `-noopt`; verified on `master` 77d45b5e1).
  `IRPeepholeOptimizer.fusePointerPostInc` turns the first load and the `incm` into `LOADP_INC`, which moves the
  increment before the second read; `fuseLoadExtend` had made that read a `LOADIZ`, which the pass skips.
- Branch: fixed, the fusion is skipped when an instruction or a call between the load and the `incm` can access the
  pointer variable.

**U31. `min` and `max` of two ubyte expressions on 6502 ignore one operand**
- Repro: `ubyte a = 15`, `ubyte b = 55`, `ubyte r = min(1 + a, b - 2)` gives 53 instead of 16 on c64 and cx16, with and
  without optimization (`master` bcc9ba5ee); virtual is right. `BuiltinFunctionsAsmGen.funcMin` pushes the second
  operand, computes the first into A, and then `pla` overwrites it, so the value is compared with itself. `funcMax` has
  the same fault and always gives the first operand.
- Branch: fixed, both keep A in Y across the `pla`.

**U32. `x*y + x` drops a call with side effects**
- Repro: with `next()` returning 1, 2, 3...: `next()*10 + next()` gives 11 instead of 12 on every target; `-noopt` is
  right (`master` bcc9ba5ee). `n() + n()*10` and `n()*10 - n()` go wrong the same way. The rewrites at the top of
  `ExpressionSimplifier` don't check the common term for side effects. `diskio.status_code()` is affected: its
  `(cbm.CHRIN()-'0')*10 + (cbm.CHRIN()-'0')` returns 66 for status 62.
- Branch: fixed, `determineY` declines the rewrite when the common term or the other factor has side effects.

**U33. Comparing a uword array element with a ubyte variable reads the next byte as the high byte on 6502**
- Repro: `arr[s] == id` with `uword[4] arr` and a ubyte `id` generates `cmp p8v_id` and `cpy p8v_id+1`, also with
  `-noopt` (`master` bcc9ba5ee); a match is only found when the byte after `id` is 0. `arr[s] == id as uword` works.
  `w == id` with a uword variable `w`, `!=`, and the if-expression forms fail the same way: `getWordOperands` in
  `IfElseAsmGen` and `IfExpressionAsmGen` unwraps the cast and uses the byte variable as a word.
- Branch: fixed.

**U35. `sys.memcmp` doesn't assemble with basicsafe on c64**
- Repro: `sys.memcmp(a, b, 4)` with `%zeropage basicsafe` on c64: `not a direct page address bits '$cfe0'`
  (`master` bcc9ba5ee). It also fails to build on c128 and pet32. `shared_sys_functions.p8` uses `(cx16.r0),y`, but
  the virtual registers are outside zero page there; `%zeropage kernalsafe` builds. No other library routine for
  these targets uses a virtual register as an assembly pointer.
- Branch: fixed; memcmp copies the two addresses to `P8ZP_SCRATCH_W2` and `P8ZP_SCRATCH_PTR`.

**U36. `%option force_output` doesn't keep a const-only block in a module of its own**
- Repro: a module holding only `settings { %option force_output  const ubyte LEVEL = 7  %asm {{ ... }} }`, used only
  from the assembler of another module: `not defined symbol 'p8b_settings'` with optimization, on either side of the
  import (`master` bcc9ba5ee); `-noopt` builds. Likely `UnusedCodeRemover.before(module)`, which removes an unused
  module without checking its blocks for `force_output`.
- Branch: fixed; `UnusedCodeRemover.before(module)` keeps a module that has a `force_output` block.

**U37. The VM reads a `uword` pointer variable as 4 bytes after `LOADP_INC`/`STOREP_INC` fusion**
- Repro: `sub mb(uword src, uword dest, uword count)` with `@(dest) = @(src)`, `src++`, `dest++` in a loop prints
  `1 2 3 4 5 6 7 8` instead of `2 3 4 5 6 6 7 8` on virtual; `-noopt` is right, and `pointer` parameters are right
  (`master` bcc9ba5ee). `IRPeepholeOptimizer.fusePointerPostInc` also fuses a word-sized variable, and the VM's
  `InsLOADP_INC` always reads the variable with `getSL`.
- Branch: fixed; the fusion only applies to 4-byte (`.p` or `.l`) pointer variables.

**U38. `diskio.exists()` of a missing file can hang a true-drive 1541**
- Repro: 50 calls of `diskio.exists("nofile")` on VICE x64sc with `-drive8type 1541 -drive8truedrive`: the program hit
  the cycle limit in 3 of 4 runs on `master` bcc9ba5ee. Opening the file and reading the status from the command channel,
  without `CHKIN` on the file's channel, finished in 4 of 4 runs. `f_open` does `CHKIN` on a channel the drive never
  opened. Not checked on real hardware, and the root cause isn't proven. Later runs on the branch: hung 4 of 4; adding
  `CLRCHN` before the failure path's `CLOSE` still hung 3 of 3; reading the status before `CHKIN` finished 3 of 3. That
  last approach can't go into `f_open` as is: closing the command channel makes the drive close all its channels, so
  the file just opened can't be read (and a file open for writing would be closed too).
- Branch: not fixed.

**U40. `@(&w)` reads the low byte of a word variable on the big-endian m68k targets**
- Repro: `uword w = $1234`, then `print_ub(@(&w))` and `print_ub(@(&w+1))`: prints `52 18` on qemu68k instead of
  `18 52` (`master` a4b59f6b3). `CodeDesugarer.after(DirectMemoryRead)` rewrites `@(&w)` to `lsb(w)` and `@(&w+1)` to
  `msb(w)` on every target, also with `-noopt` (`-printast2` shows `lsb()`), but on a big-endian machine the byte at
  the word's address is the high byte.
- Branch: fixed; on a big-endian target the rewrite is `@(&w)` to `msb(w)` and `@(&w+1)` to `lsb(w)`.

**U42. On c128, a program over about 9 KB never starts, and returning to BASIC crashes**
- Repro: `bugs/u42_c128_startup_under_basic_rom.p8` (16 KB of filler, then `txt.print("hello c128")`) in x128: nothing
  after `RUN` (`master` a4b59f6b3); a program that returns from `main` stops with `?UNRESOLVED REFERENCE ERROR`. The
  entry code after the BASIC line calls `init_system`, `init_system_phase2` and `cleanup_at_exit`, which lie after the
  program code, above $4000, while the KERNAL's bank 15 still has the BASIC ROM at $4000-$bfff. `init_system`,
  `cleanup_at_exit` and `sys.reset_system` also select bank 15 (`$ff00 = 0`) under their own code.
- Branch: fixed; the entry code banks the BASIC ROM out first (`$ff00 = $0e`), the library routines use `$0e`, and
  `cleanup_at_exit` returns through a tail in the entry code that selects bank 15 below $4000.
  A program loaded at $4000 or above (ROM or cartridge code) leaves `$ff00` alone at entry and exit, as banking out
  there would put RAM in place of the running code. The first version of this fix also wrote `$0e` at entry there,
  which broke cartridge code at $8000. For `%output library` the tail comes after the program code, as the jump table
  has to follow the `jmp` to `start` directly.

**U43. On c128, `%zeropage basicsafe` and `kernalsafe` put variables at $92 and $a4, which the KERNAL changes**
- Repro: `bugs/u43_c128_basicsafe_zp92.p8`: variables at `146` and `164` in the .asm (`master` a4b59f6b3).
  `bugs/u43_c128_zeropage_kernal_clobbers.p8`, run in x128 with a disk holding a SEQ file `t.txt`, lists the zero page
  bytes changed by disk I/O: $92 and $a4 are among them (the KERNAL's tape/serial bytes).
- Branch: fixed; `C128Zeropage` leaves them out of the basicsafe, floatsafe and kernalsafe lists.

**U44. `%zpreserved` and `%zpallowed` in an imported module are ignored without a word**
- Repro: `bugs/u44_zpreserved_imported.p8` with `-srcdirs bugs`: the imported module's `%zpreserved $92,$a4` has no
  effect and gives no warning (`master` a4b59f6b3). Only the main module's directives are read (`Compiler.kt`), and
  `ModuleImporter` drops them from imported modules.
- Branch: fixed; a warning says the directive only applies in the main module, and the docs say so.

**U45. On c128, `%zeropage basicsafe` puts variables at $18-$1a, and BASIC prints garbage after the program**
- Repro: `bugs/u45_c128_basicsafe_temppt.p8` in x128, then `print 7` at READY: " 7" is followed by garbage until `RUN`
  or `CLR` (`master` 8bcd17674; the .asm has `p8v_w5 = 24`). $18 is BASIC 7's TEMPPT and $19/$1a its LASTPT, the
  temporary string descriptor stack pointers, which BASIC does not reset when SYS returns.
- Branch: fixed; `C128Zeropage` leaves $18-$1a out of the basicsafe and floatsafe lists.

**U46. An inlined `idx % 32` with a constant 0 argument gives "no implicit cast from boolean to integer allowed"**
- Repro: `bugs/u46_inline_mod_zero_bool_cast.p8`: `check(col(0), 0)` with `col` returning `idx % 32` (or `idx & 31`)
  and `check` comparing its parameter; the error is reported on `return idx % 32` (`master` 8bcd17674, v12.3.4 too).
  Compiles with `-noopt`, and with a non-zero or runtime argument.
- Branch: fixed; `ExpressionSimplifier` rewrites `x & 0` to a 0 of the expression's integer type (it gave the
  boolean `false`, which only the inlined `0 & 31` reached before constant folding).

**U47. `flag = not flag` in another block gives "undefined symbol: flag"**
- Repro: `bugs/u47_not_toggle_other_block.p8`: `other.toggle()` does `flag = not flag` on a block variable of
  `other`, called from `main` (`master` 8bcd17674). Compiles with `-noopt` and prints `true`; also fine with both in
  `main`, or with an if/else instead of `not`. Probably the inliner copying the body into `main` without qualifying
  `flag`, as in U48.
- Branch: fixed; the Inliner fully scopes every name in an inlined one-line assignment, on both sides (it only did
  the side that made the body inlineable).

**U48. A one-line sub doing `@(cells + index()) = s`, called from another block, gives "undefined symbol: index"**
- Repro: `bugs/u48_inline_call_other_block.p8` (`master` 8bcd17674). Compiles with `-noopt` and prints `7`; also
  fine with the offset in a local variable first. The inliner copies the body into `main.start` with `index`
  unqualified.
- Branch: fixed, as U47.

**U49. On pet32, `txt.setchr`, `getchr` and `plot` use 80 column rows after a 40 character line**
- Repro: `bugs/u49_pet32_setchr_linked_line.p8` in `xpet -model 4032`: the second `*` lands on row 20 instead of 10,
  and the result line is misplaced (`master` 8bcd17674, same library code). They double the row index again when
  bit 6 of `$D5` is set, to detect an 80 column PET, but `$D5` is the editor's current logical line length: 79 on a
  40 column PET while the cursor is on a linked line, as after printing exactly 40 characters.
- Branch: fixed; the row index finds the screen width once and keeps it: 40 columns when the 1 KB of video RAM
  shows again at $8400, or when `$D5` is 39; else 80. `txt.width()` uses the same. Checked in xpet 4032 and 8032.

**U50. A void call of a sub whose body is `return other()` ends the caller after that call**
- Where: `codeOptimizers/Inliner.kt` (`possiblyInlineFunctioncallStmt`), with `StatementReorderer`'s tail call.
- Repro: `bugs/u50_inline_tail_call_void.p8`: `void wrap()` in a `repeat 3` loop, `wrap()` being `return inner()`.
  On virtual it prints `i` instead of `ixixixend` (`master` 8bcd17674; correct with `-noopt`), with an "unreachable
  code" warning. `StatementReorderer` turns `return inner()` into `goto inner`, a tail call, and the inliner copies
  that `goto` into the caller, which then leaves the caller when `inner` returns. Found as `void txt.waitkey()` on
  the llvm targets, whose `waitkey()` is `return chrin()`.
- Branch: fixed; the inliner inlines a `goto` to a subroutine as a call of it.

**U51. `sys.memset` and `memsetw` take a `uword` size on the 32-bit targets, and the VM's `memcopy` too**
- Where: `compiler/res/prog8lib/virtual/syslib.p8` (`memcopy`, `memset`, `memsetw`) with the VM's `MEMCOPY`, `MEMSET`
  and `MEMSETW` in `virtualmachine/SysCalls.kt`; `shared_m68k_memory_routines.p8` (`memset`, `memsetw`, `memsetl`).
- On these targets addresses are 32 bits, but a size over 65535 can't be given, and a larger one cast to `uword`
  silently handles only its low 16 bits. The m68k `memcopy` already takes a `long count`. Found with a gap buffer
  of 344 KB on llvm64, where a large move left zeros in the text; it would show the same on the Amiga with a gap over
  64 KB.
- Also: the VM's `memcopy` copies forwards, so a move to a higher overlapping address repeats the first byte
  (`sys.memcopy(&buf, &buf+1, 10)` gives `1 1 1 ...`). The docs say `memcopy` only handles non-overlapping areas, so
  this is documented, but the llvm targets' `memcopy` (`memmove`) handles overlap.
- Branch: llvm32 and llvm64 take a `long` size for all three, and `memcopy` handles overlap there; virtual and the
  m68k targets are unchanged, as on `master`.

**U52. A negative signed constant or initial value comes back positive from a `.p8ir` file**
- Where: `intermediate/IRFileReader.kt` (`parseConstant`, `parseInitValue`).
- Repro: `const long LOWEST = -2147483648` and `long @shared value = LOWEST`; the `.p8ir` file has
  `long main.value=$80000000`, the two's complement bits as hexadecimal, and the reader takes that as +2147483648.
  `IRFileReader().read()` then gives a constant of 2147483648, and the new 6502 code generator, reading the file,
  initializes `value` to `$7fffffff`. The same goes for signed bytes and words, and for array elements.
- Branch: fixed; the reader gives a signed byte, word or long value above its type's maximum the sign back.

**U53. Building a program from a `.p8ir` file**
- Not a bug: a feature request from a tool that writes Prog8 IR, which has no way to run it on the 6502 targets.
- Branch: `prog8c -target cx16 program.p8ir` builds the program with the new 6502 code generator, and with the llvm
  code generator for the llvm targets (`compileIrFile` in `compiler/Compiler.kt`, `generateFromIR` in both back ends;
  see `docs/source/compiling.rst`). The changes to shared code are small: the dispatch in `CompilerMain`, the split
  of `New6502CodeGenerator.generate()`, and `CompilationOptions.floats` became a `var`. The m68k targets build the
  same way: `M68kCodeGenerator.generateFromIR` lays out the stack frames of a file without them, so the IR can keep
  locals and parameters static.

**U54. A constant index above 65535 through a struct pointer field crashes the compiler**
- Where: `compiler/astprocessing/VariousCleanups.kt`, the rewrite `ptr.field[index] --> peek(ptr.field + index)`,
  and `codeGenIntermediate/AssignmentGen.translateRegularAssignPointerIndexed` for a store.
- Repro: `b.data[70000] = 42` with `^^Buf b` and a `^^ubyte data` field: "Failed requirement" in `NumericLiteral`
  (it builds a `UWORD` literal of the index), and for the store "indirect displacement out of range: 70000".
- Branch: fixed; the index gets the target's pointer type, a constant one too big for 16-bit pointers is a normal
  error at its position, and a store with an offset beyond the displacement range adds it to the pointer first.

**U55. An index through a struct pointer field is cut to 16 bits, and a negative one is taken as positive**
- Where: the same rewrite in `VariousCleanups.kt` casts every index to `uword`; for a store, `loadIndexReg` in
  `codeGenIntermediate/IRCodeGen.kt` narrows the index to a word and `elementOffset` zero extends it.
- Repro on virtual or qemu68k: `long i = 70000` and `b.data[i] = 42` writes at `b.data + 4464`; with `word w = -1`,
  `b.data[w] = 77` writes 65535 elements further instead of one element back. Indexing a local copy of the pointer
  (`d[i]`) is correct, as `CodeDesugarer` already uses the pointer type there.
- Branch: fixed; a long index keeps all its bits and a signed index its sign when pointers are wider than 16 bits
  (`pointerIndexOffset` in `IRCodeGen.kt`).

**U56. `repeat` with a constant count above 65536 is an internal error on the IR targets**
- Where: `codeGenIntermediate/IRCodeGen.kt`, `translate(repeat: PtRepeatLoop)`: `require(constRepeats in 1..65536)`.
- Repro: `repeat 70000 count++` on virtual or qemu68k; `-check` passes.
- Branch: fixed; a larger constant count uses the counted loop of a non-constant count.

**U58. A multi-value return loses its later values when the first one calls a subroutine that returns several**
- Where: `codeGenIntermediate/IRCodeGen.kt`, the translation of a `return` with several values: it stores the
  later values in their return slots before it evaluates the first one, whose call overwrites those slots.
- Repro: `return first(), 7`, where `first()` does `r, t = pair()` with `pair()` returning two values: the caller
  gets 99 instead of 7 (virtual, qemu68k and llvm; the 6502 code generator is correct). A recursive call does the same.
- Branch: fixed; all values are evaluated before any of them is stored, and the first is still stored last.

**U59. `-newcodegen`: rol2 and ror2 are plain shifts**
- Where: `codeGenNew6502/InstrBitwise.kt` (`rotateLeft`, `rotateLeftMemory`, `rotateRight`, `rotateRightMemory`)
  start with `clc`, so the bit that leaves one end does not come back in at the other; and
  `codeGenIntermediate/BuiltinFuncGen.kt` (`funcRolRor`) rotates the two halves of an element of a split word
  array separately (`rolm.b` on `_lsb` and on `_msb`), which is only right for rol and ror, through the carry.
- Repro: `compiler/test/arithmetic/bitshift2.p8` with `-target cx16 -newcodegen`; `rol2` of 130 gives 4.
- Branch: fixed; the carry first gets the bit that wraps around, and rol2/ror2 of a split array element load,
  rotate and store the whole word. bitshift2.p8 prints the same with both code generators.

**U60. `-newcodegen`: a for loop over an array of strings is an internal error**
- Where: `codeGenIntermediate/IRCodeGen.kt`, the for loop over an array: `loopvarDt > elementDt` compares the
  `IRDataType` enum order, in which POINTER comes after LONG, so a 16-bit string address is widened for a
  `^^ubyte` loop variable; the widening register was also declared WORD while EXT.w writes a LONG.
- Repro: `for strptr in lines` with `str[] lines` and `^^ubyte strptr`, `-target cx16 -newcodegen`: "Reg type
  mismatch for register r6 type LONG: expected WORD". `examples/cx16/cxlogo.p8` fails the same way.
- Branch: fixed; the widths are compared with POINTER as the target's address type, and the widened register has
  the type EXT writes.

**U61. Reading a `.p8ir` file fails when the XML parser splits the text of a `<REGS>` element**
- Where: `intermediate/IRFileReader.kt`, `parseCodeBlock`: it requires exactly one characters event between
  `<REGS>` and `</REGS>`, but StAX may hand a CDATA section over in several pieces, depending on where it falls
  in the parser's buffer.
- Repro: an unoptimized program of some size, where a chunk's register list happens to cross a buffer boundary:
  `prog8c -target virtual -noopt -emu` then stops with "Failed requirement" in `parseCodeBlock`. Whether a given
  program hits it depends on the file's layout, so a small change elsewhere makes it come and go.
- Branch: fixed; the reader skips all text events there.

**U62. `-newcodegen`: a return, break or goto out of a repeat loop leaves the loop counter on the stack**
- Where: `codeGenNew6502/AsmGen.kt`, `translateLoopChunk` and the copy of it in `emitNestedSubroutine`: a counted
  loop keeps its counter in Y and saves it with `tya`/`pha` around the body, so leaving the body skips the `pla`
  and the next `rts` returns to a wrong address. In a nested subroutine the save was done per body chunk, after the
  chunk's label, so a do-until loop at the top of the body pushed the counter on every pass.
- Repro: `repeat 10 { if next() == 4 return true }` with `-target cx16 -newcodegen` ends in the monitor;
  `examples/maze.p8` stops in the monitor the same way.
- Branch: fixed; a counted loop counts in a byte or word variable of its own in BSS, like the regular 6502 code
  generator does, so nothing is left on the stack; trip counts above 256 now work too, they were cut to a byte.

**U63. `-newcodegen`: an extsub with a bank selector gets the wrong bank and a corrupted argument in A**
- Where: `codeGenIntermediate/ExpressionGen.kt`, the bank selector call: it looks up the call-site ID with the
  call's name, but the IDs are keyed by the unprefixed name, and the 6502 targets prefix the symbols
  (`p8b_main.p8s_store_r0`), so the selector is called without its ID. And `codeGenNew6502/InstrControl.kt`,
  CALLFARVB: it patches the bank into the JSRFAR operand through A after loading the register arguments, so an
  argument in A (or AY) loses its low byte. This also affects `extsub @bank banknr`, with the bank in a variable.
- Repro: `extsub @bank selector $A000 = store_r0(uword value @AY)` called as `store_r0(1111)` with
  `-target cx16 -newcodegen`: the routine receives 1028 and the selector the ID 0 instead of 1.
  `examples/cx16/dynamicbanking` calls everything in bank 4.
- Branch: fixed; the lookup also tries the unprefixed name, and the bank is patched in before the arguments are
  loaded. The dynamicbanking example prints the same with both code generators.

**U65. `sizeof()` of an array of struct instances is the size of one element**
- Where: `compiler/BuiltinFunctions.kt`, `builtinSizeof`: it sizes the element type with the element count, and
  `memorySize` ignores the count for a struct instance type.
- Repro: `Enemy[3] squad` with a 5-byte struct: `sizeof(squad)` is 5 instead of 15 on every target.
- Branch: fixed; it sizes the array type itself, which gives the same as before for all other arrays.

**U66. The 6502 code generator drops the element offset of `&array[i] + offset`**
- Where: `codeGenCpu6502`: several shortcuts for a memory read or write at an address-of plus an offset take the
  array's name and ignore that the address is of an element (`AssignmentAsmGen` for a read,
  `PrimitiveAssignmentsGen.storeRegisterAInMemoryAddress` for a write, the peek/poke variants in
  `BuiltinFunctionsAsmGen`); where a shortcut did check it, a non-struct array was a TODO.
- Repro: with `Point[4] points` (word x, word y, ubyte color) and `^^Point p = &points[0]`: `points[j].color++`
  reads the color of element 0, `p[1].y = 77` and `p[1].color = 9` store into element 0, and with a byte array
  `@(&bytes[3] + 4)` reads `bytes[4]` and `@(&bytes[2] + 5) = 70` writes `bytes[5]`. The VM and `-newcodegen`
  are correct.
- Branch: fixed; the shortcuts only take an address-of that isn't of an element, and the TODOs fall back to the
  generic code, which computes the element's address.

**U67. `-newcodegen`: an uninitialized array reserves one byte per element unless it holds floats**
- Where: `codeGenNew6502/AsmGen.kt`, `emitUninitializedVariable`: the size of an array in BSS is its length times 1,
  or times 5 for floats, so arrays of struct instances, `@nosplit` word arrays and long arrays get too little room
  and overlap the variables after them.
- Repro: `Point[4] points` with a 5-byte struct followed by `ubyte[32] after`, `-target cx16 -newcodegen`: the
  assembly has `p8v_points .fill 4`, and clearing the points overwrites `after`. The same from a `.p8ir` file.
- Branch: fixed; the size is the target's memory size of the whole array type.

**U68. The Amiga targets' `txt.width()` and `txt.height()` are always 80 by 25**
- Not a bug: a follow-up, so the m68k targets match llvm32/64 when the Amiga port starts.
- Where: `compiler/res/prog8lib/amiga1200/textio.p8` (and amiga500): `width()`, `height()` and `size()` return 80
  and 25, with `; TODO use console Query Window Size escape sequence`. An AmigaDOS console window can be resized.
- How: the console's Window Status Request, `CSI 0 SPACE q`, which the console answers with
  `CSI 1;1;<rows>;<columns> SPACE r` on its input; and a `size_changed()` that compares with the size last found.
- Branch: llvm32/64 give the terminal's size (`ioctl(TIOCGWINSZ)`, the Windows console window) and have
  `txt.size_changed()`, through syscall 219 and `prog8_termsize()` in `hosted-keys.c`; the Amiga is as on `master`.

**U69. `-newcodegen`: a subroutine that returns the values of a multi-value call loses the first one**
- Where: `codeGenIntermediate/IRCodeGen.kt`, a `return` of a multi-value call (`return pair(n + 1)`): it moves
  each value from the called routine's return register to its own, one after the other, so the first one is put
  back in A (`storehr.b ...,s0`) before the second is read, and on the 6502 that read goes through A.
- Repro: `sub passing(ubyte n) -> ubyte, uword { return pair(n + 1) }` with `-target cx16 -newcodegen`: the
  first value is wrong (3 instead of 14); the VM's registers don't clobber each other, so it is right there.
- Branch: fixed; when the called routine returns its values in the same registers, which is always so for a
  regular subroutine, there is nothing to move, and otherwise all values are read before any is stored, the first
  one last.

**U70. The address of an indexed pointer field, `&p.field[index]`, is wrong, or an internal error**
- Where: the front end leaves `&p.field[index]` as an address-of with both a dereference and an index, which the
  code generators take as the address of the field (IR) or don't handle (a constant index: a NullPointerException
  in `codeGenIntermediate/ExpressionGen.kt`). On the 6502 targets `&ptrvar[i]` with a long index is an internal
  error ("source dt size must be less or equal to target dt size ... srcdt=long targetdt=uword").
- Repro: with `struct Buf { ^^ubyte data }` and `long from = 3`, `&b.data[from]` is not the address of
  `b.data[3]` (virtual, qemu68k, llvm); `&b.data[3]` crashes the compiler; `&direct[from]` with `^^ubyte direct`
  crashes on cx16.
- Branch: fixed in `compiler/astprocessing/VariousCleanups.kt`: `&p.field[index]` becomes `p.field + index`
  (pointer arithmetic, scaled by the element size), with the index as wide as a pointer and a signed index keeping
  its sign; with 16-bit pointers a long index into a pointer variable is cast to `uword`, as when reading
  `ptrvar[index]`.

**U71. The 6502 code generator reads `@(&p)` of a pointer variable in zeropage as the byte it points to**
- Where: `codeGenCpu6502/assignment/AssignmentAsmGen.kt`, a memory read whose address is an address-of: for a
  zeropage variable it loads `(p),0`, which is the byte at the address that `p` holds, not `p`'s own first byte;
  and it did so for an element address `@(&p[i])` too, leaving out the index.
- Repro: `^^ubyte @zp p = &storage + 1` and `@(&p) == lsb(p)` is false on cx16 (true with `-newcodegen`).
- Branch: fixed; the shortcut is gone, and the generic code computes the address.

**U72. An inlined subroutine's result isn't of its return type when its arguments are constants**
- Where: `codeOptimizers/Inliner.kt`, inlining a call in an expression: it puts the return expression in place of
  the call, with the arguments for the parameters. With constant arguments that expression is folded exactly, as
  every constant expression is (`255 + 1` is 256), while the call gives a value of its return type (0 for a ubyte).
- Repro: `sub one(ubyte a) -> ubyte { return a + 1 }` and `txt.print_uw(one(255))` prints 256 when optimized and
  0 with `-noopt`; the same with `ubyte x = 255` (never written, so a constant) and `one(x)`. Every target.
- Branch: fixed; a call whose inlined value is a constant that doesn't fit the return type isn't inlined, so it
  gives the same value as with `-noopt`. Other calls are inlined as before (`one(3)` becomes 4).

**U73. `-newcodegen`: a byte result in A is lost when it is assigned together with a status flag result**
- Where: `codeGenIntermediate/AssignmentGen.kt`, a multi-value assignment from an asmsub with one status flag and
  register results: the flag is extracted first (for the 68000, which can't save its flags), with
  `load.b rX,#0` and `roxl.b rX`, and only then is A read (`loadhr.b ...,s0`); on the 6502 that `load` is `lda #0`,
  so A is gone. The test "status flag return does not clobber an A register return value" checked for exactly this
  order, by the shape of the code only.
- Repro: `pos, found = strings.find(sbuf, 'z')` (`-> ubyte @A, bool @Pc`) with `-target cx16 -newcodegen` gives
  `pos` the value of `found` (1 or 0) instead of the position; the strings test of the C64 benchmark gets a wrong
  checksum for that reason.
- Branch: fixed; on the 6502 targets the register results are read first, with PUSHST/POPST (`php`/`plp`) around
  them, and then the flag, which is the order the IR code generator already used for more than one flag. The 68000
  keeps the flag-first order.

**U74. The 6502 asm optimizer removes the line after one that two of its rules both remove**
- Where: `codeGenCpu6502/AsmOptimizer.kt`, `apply()`: the modifications of one pass are applied by line index,
  and when two rules remove the same line (in `optimizeStoreLoadSame`, `lda X` + `sta X` + `lda X` removes the
  last `lda X` both as the load after a store of the same address and as the reload of a value just stored), the
  second `removeAt` takes out the next line instead.
- Repro: `long res` and `res = (res >> 1) + bit_pos` loses the `asl a` that puts the sign bit in carry before
  the `ror` chain; for that reason `sqrt()` of a long (`prog8_lib.sqrt_long`) gives 768, 480, 7 and 384 for
  1000000, 65536, 16 and 250000 on cx16 and c64 (right with `-noopt`).
- Branch: fixed; `apply()` acts on each line once, a removal taking precedence.

**U75. The 6502 code generator crashes on the difference of two array element addresses**
- Where: `codeGenCpu6502/assignment/BinaryOpAssignmentsGen.kt`, `optimizedPlusMinExpr`: a word `+` or `-` with
  an address-of an array element (or of a dereference) on the right is a `TODO`.
- Repro: `(&bytes[i + 2] - &bytes[i]) as uword` with a variable `i` is an internal error ("An operation is not
  implemented: address-of array element") on cx16 and c64.
- Branch: fixed; that operand goes to the generic word add/subtract code.

**U76. A signed byte index into an address variable or a pointer reads 256 bytes too far on 6502**
- Where: `codeGenCpu6502/assignment/BinaryOpAssignmentsGen.kt`, `optimizedPlusMinExpr`: `ptr[b]` with a signed
  `byte b` becomes `@(ptr + (b as uword))`, and the word add of a byte variable cast to a word only sign extends when
  the type of the cast is signed; a cast to `uword` of a signed byte is added as an unsigned byte (`adc` / `bcc` /
  `iny`, no `dey`).
- Repro: `uword ptr = &arr + 6`, `byte b = -2` and `txt.print_ub(ptr[b])` prints whatever is at `arr + 260` instead of
  `arr[4]` on c64 and cx16, also with `-noopt`; the same with a `^^ubyte` pointer and with `@(ptr + (b as uword))`.
  The VM sign extends. The checker's "variable array indexing can't be performed with signed variables" doesn't see
  this index, as it has become a memory read by then.
- Branch: fixed; the sign of the byte being cast decides. That also makes a `ubyte` cast to `word` take the short
  unsigned add instead of a sign extension through a scratch word, which it didn't need: the gfx examples are 9 to 41
  bytes smaller.

**U77. A `str` can't be assigned to a `long` on the 6502 targets**
- Where: `compiler/astprocessing/BeforeAsmTypecastCleaner.kt`: a cast of a pass-by-reference value to `long` is only
  accepted when pointers are wider than 2 bytes, otherwise "cannot cast pass-by-reference value to type long (only to
  UWORD)". `variables.rst` (8562414a4) and the "Won't do" item about `STR` to `LONG` in `todo.rst` say it works on
  all targets.
- Repro: `str name = "abc"` and `long first = name` or `second = name` on c64 or cx16; virtual accepts both.
- Branch: fixed; on targets with 16-bit addresses the long gets the address of the string, zero extended. A `str`
  subroutine parameter assigned to a long is still rejected, with "cannot use a pointer as a long, a pointer is an
  unsigned word", as before.

**U78. An all-zero array read from a .p8ir file gets one byte on m68k**
- Where: `intermediate/IRFileReader.kt`, `parseInitValue`, turns an array initializer of only zeros into no
  initializer, and `codeGenM68k/AsmGen.kt`, `emitInitializedVariable`, writes such an array as a single `dc.b 0` instead
  of its whole size. The new 6502 code generator fills in the zeros.
- Repro: `ubyte[4] zeros = [0, 0, 0, 0]` followed by `ubyte after = 7`, compiled with `-target qemu68k`, and the .p8ir
  file given to `prog8-m68kgen` (the `codeGenM68k` program): the .asm has `dc.b 0` for `zeros`, so `zeros[3] = 99`
  overwrites `after`. A compile from source is not affected, as the IR code generator keeps the zeros. In the qemu68k
  `textelite`, built from a .p8ir file, `goatsoup_seed` overlaps `planet.name`.
- Branch: fixed; the array gets `dcb.b` with its size in bytes.

**U79. The address of an element of an array field through a struct pointer crashes the compiler**
- Where: `compiler/astprocessing/SimplifiedAstMaker.kt`, `transform(AddressOf)`: `&m.flags[i]` is an `AddressOf` with
  a dereference and an array index; the index becomes the first child of the `PtAddressOf` and the dereference the
  second, and the code generators expect an identifier there (`ExpressionGen.translate(PtAddressOf)` on the IR
  targets: `NullPointerException`).
- Repro: `struct Map { uword rows  ubyte[4] flags }`, `^^Map m = &storage` and `^^ubyte p = &m.flags[2]`: "internal
  error" on virtual, cx16 and qemu68k, also with `-noopt`. Reading and writing `m.flags[i]` and taking `&m.flags` work.
- Branch: fixed; it becomes the address of the array field plus the index times the element size.
- On `master` at 660915201 (85d309f33) the constant index and a word index work; with a `ubyte` variable index into
  a byte array field, `&m.flags[two]`, the compiler stops with "register r5 given multiple types! BYTE and POINTER"
  on virtual (`bugs/u79_address_of_array_field_byte_index.p8`), and the branch's 6502 simulator test of it reads 0.

**U80. `sys.memcopy` on qemu68k copies one byte too few between differently aligned addresses**
- Where: `compiler/res/prog8lib/qemu68k/syslib.p8`, `memcopy`: the byte loop for a source and a target at different
  offsets from a multiple of four (`.bytes`) starts with an extra `subq.l #1,d2`.
- Repro: `sys.memcopy(&source, &target + offset, count)` with a count of 3 that the compiler doesn't know copies 2
  bytes for an offset of 1, 2 or 3; with a count of 1 the counter passes zero and the copy doesn't end. A constant
  count is copied inline and is right. The Amiga targets use exec's `CopyMem` and are not affected.
- Branch: fixed; the extra instruction is gone.

**U81. A call between Amiga CHIP ram code and other code does not assemble**
- Where: `codeGenM68k/AsmGen.kt`: the subroutines of a block with `%option amiga_chipram` are in the section `code_c`,
  and calls into or out of them are `bsr` (or `bra` after the tail call optimization), which can't reach another
  section (hunk).
- Repro: `chip { %option amiga_chipram  uword counter  sub bump() { counter += 5 } }` and `chip.bump()` from `main`:
  "error 3005 ... reloc type pc, size 16, mask 0xffffffff (symbol p8b_chip.p8s_bump + 0) not supported" on amiga500
  and amiga1200, also with `-noopt`. The same for a call from the CHIP ram code to `txt.print` or another block.
- Branch: fixed; when a program has a CHIP ram block, a `bsr` or `bra` to a label in another section becomes `jsr` or
  `jmp`.

**U82. `rol2` and `ror2` shift instead of rotate on the m68k targets**
- Where: `codeGenM68k/InstrBitwise.kt`, `memoryShiftRotate`, `rotateLeft` and `rotateRight`: the IR `ROL`/`ROR`/`ROLM`/
  `RORM` clear X and then use `roxl`/`roxr`, so a 0 comes in where the bit that falls out should wrap around. The IR
  description in `intermediate/IRInstructions.kt` said "inject 0" too; the VM and `libraries.rst` rotate.
- Repro: `ubyte @shared b = $81` and `rol2(b)` gives 2 instead of 3; `ror2` of a `uword` `$8001` gives 16384 instead of
  49152; on qemu68k, also with `-noopt`, for variables and for subroutine parameters.
- Branch: fixed; `rol` and `ror`, and the IR description says the bit wraps around.

**U83. `ubyte in "string"` is always false on the m68k targets**
- Where: `codeGenM68k/InstrSyscall.kt`, `translateSyscallStringContains`: the "not found" result 0 is stored after the
  done label, so it also overwrites the 1 of the found path.
- Repro: `sub membership(ubyte v) { if v in "hxl" txt.chrout('y') else txt.chrout('n') }` prints n for 'h', 'x' and
  'l' on qemu68k, also with `-noopt`.
- Branch: fixed; the not-found path stores 0 and branches past the found path.

**U84. A float cast to an integer rounds on the m68k targets**
- Where: `codeGenM68k/InstrControl.kt`, `FTOUB`, `FTOSB`, `FTOUW`, `FTOSW` and `FTOSL`: a plain `fmove` to a data
  register rounds to nearest; `variables.rst` (`f = 56.777`, `f as ubyte` is 56), the VM and the llvm targets truncate.
- Repro: `float @shared f = 123.75` and `f as ubyte` (or `uword`, `word`, `byte`, `long`) gives 124 instead of 123, and
  -123.75 gives -124, on qemu68k, also with `-noopt`.
- Branch: fixed; `fintrz` before the move.

**U85. A float array initializer is stored as integers on the m68k targets**
- Where: `codeGenM68k/AsmGen.kt`, `emitInitializedVariable`: an array with 4-byte elements gets `dc.l` and every value
  goes through `toInt()`, float arrays included.
- Repro: `float[3] table = [1.5, -2.25, 100.0]` is `dc.l 1,-2,100` in the .asm and prints 0.0, NaN and 0.0 on qemu68k,
  also with `-noopt`. A float scalar is right (`dc.s`).
- Branch: fixed; float arrays are `dc.s`.

**U86. A multi-value return can lose a value on the m68k targets when the first target is kept in a register**
- Where: `codeGenIntermediate/StackFrameLayout.kt` (promotion of a local with at least `M9_PROMOTION_MIN_REFS` (6)
  references to a vreg) and `codeGenM68k/RegisterAllocator.kt`: the vregs that read the return registers are
  `MUST_SPILL` (`AssignmentGen.assignCpuRegister`), but the promotion adds a copy into a new vreg without that hint,
  and the allocator doesn't count the return registers that are not read yet as busy, so that vreg can get one of them.
- Repro: `sub three() -> uword, ubyte, ubyte { counter++  return 1, 2, 3 }` and `b, x, y = three()` with `b` used 6
  times: `y` prints 1 instead of 3 on qemu68k, also with `-noopt` (`move.w d0,d2` before d2 is stored).
- Branch: fixed; the allocator keeps a pool register that holds a call result away from the vregs defined before
  the `LOADHR` that reads it.

**U87. A float temporary can share its register number with a promoted float parameter on the m68k targets**
- Where: `codeGenIntermediate/StackFrameLayout.kt`, `apply()`: the first number for promoted vregs comes from
  `program.registersUsed().regsTypes`, which has no float registers (`setRegType` returns early for floats in
  `intermediate/IRInstructions.kt`), while `codeGenM68k/VregRenumber.kt` numbers a subroutine's float registers after
  its int ones; the promoted parameter and the first float temporary both become the same `fr` register.
- Repro: `sub comparing(float a, float b)` with 6 references to each parameter and `if a > b a else b`: wrong
  comparisons and 1.5 instead of 2.5 on qemu68k when optimized; with `-noopt` the numbers happen not to meet.
- Branch: fixed; the numbers for promoted vregs start after the float registers too.
- On `master` at 660915201 the repro prints the right values, as the register numbers no longer meet; the code that
  gives the numbers is unchanged.

**U88. The IR peephole optimizer puts the result of a register add with an immediate in the wrong register**
- Where: `codeGenIntermediate/IRPeepholeOptimizer.kt`, `optimizeImmediateLoad`, commutative case: `load rB,#imm` /
  `addr rB,rA` becomes `add rA,#imm`, so the sum lands in rA (which it also clobbers) while the code after it reads rB.
  The same goes for `MULR` and `MULSR`.
- Repro: `bugs/u88_ir_peephole_commutative_immediate.p8`: `&row[i] as uword` of a memory-mapped `&ubyte[40] row = $0428`
  prints `$0000` instead of `$042b` on virtual; right with `-noopt`. The llvm16 targets print the address of `row[10]`.

**U89. A long constant in a bitwise operation with a byte operand is narrowed to a byte**
- Where: `compiler/astprocessing/TypecastsAdder.kt`, the "negative operand for bitwise operator" rewrite: a negative
  constant becomes the 2's complement in the type of the *other* operand, also when that type is narrower.
- Repro: `bugs/u89_xor_long_constant_narrowed.p8`: `long a = $ffffffff ^ ($ff << shift)` with a ubyte shift becomes
  `((255 << shift) ^ 255) as long` and prints `$000000ff` instead of `$ffffffff` on virtual, also with `-noopt`.
  `-1 ^ ubyte` gives the same, which may be intended; for a constant of type long the other operand should be widened.

**U90. On c64 and c128 the virtual registers share zero page bytes with `P8ZP_SCRATCH_PTR`**
- Where: `codeCore/target/zp/C64Zeropage.kt` (registers from $04, `SCRATCH_PTR = $04` since 23b9a2792) and
  `C128Zeropage.kt` (registers from $0a, `SCRATCH_PTR = $0b`: r0H and r1L), with `%zeropage kernalsafe` or `full`.
- Repro: `bugs/u90_c64_r0_shares_scratch_ptr.p8`: `cx16.r0 = 1234`, `ror(@(&arr + i))`, `txt.print_uw(cx16.r0)` prints
  the address of `arr[2]` on c64: the ror keeps its pointer in `P8ZP_SCRATCH_PTR`. On the branch the memcmp of U35
  uses `P8ZP_SCRATCH_PTR` too, so it changes r0 (c64) or r0H/r1L (c128). `&cx16.r0` is 4 as a value but `$cfe0` in a
  constant expression.

**U91. `long in longarray` doesn't assemble on c64, c128 and pet32**
- Where: `prog8lib/prog8_lib.asm`, `containment_longarray`: `lda (P8ZP_SCRATCH_PTR)` is a 65C02 addressing mode.
- Repro: `bugs/u91_long_in_array_6502.p8` for c64: "no indirect addressing mode for opcode 'lda'"; cx16 builds it.

**U92. `lmh()` of a long gives the low byte as the high byte on the m68k targets**
- Repro: `bugs/u92_m68k_lmh_high_byte.p8`: `l, m, h = lmh($123456)` prints `563456` on qemu68k instead of `123456`.

**U93. A `defer` inside a `defer` is accepted and never runs**
- Repro: `bugs/u93_defer_inside_defer.p8` prints `body outer` on virtual (and llvm64); it should print
  `body outer inner`, or be a compile error.

**U95. An array of `^^ubyte` can't be given string literals when pointers are wider than 2 bytes**
- Repro: `bugs/u95_pointer_array_of_strings.p8`: `^^ubyte[3] names = ["one", "two", "three"]` on virtual: "value has
  incompatible type (long[]) for the variable (^^ubyte[])"; cx16 compiles it, and `^^ubyte p = "two"` is accepted.

**U96. An enum member with a value lower than the one before it keeps counting up**
- Repro: `bugs/u96_enum_lower_explicit_value.p8`: `enum E { A = 5, B = 3, C }` prints `5 6` for B and C instead of `3 4`.

**U97. `c128.banks()` and `c128.getbanks()` don't assemble**
- Where: `prog8lib/c128/syslib.p8`: the inlined asm uses `MMUCR` without the block name.
- Repro: `bugs/u97_c128_banks_mmucr.p8`: "not defined symbol 'MMUCR'".

**U98. `%option no_symbol_prefixing` in block `main` doesn't assemble**
- Repro: `bugs/u98_no_symbol_prefixing_main.p8` for cx16: "not defined symbol 'p8b_main'".

**U99. A 2D array of struct instances crashes the compiler**
- Repro: `bugs/u99_array_2d_of_structs.p8`: `P[2][2] ps` and `ps[1][1].a = 3`: FatalAstException "invalid addressof"
  (`AddressOf.inferType` from `VariousCleanups`).
- Branch: fixed; `CodeDesugarer` flattens the 2D index also for a struct field access and a whole-element copy, which
  run before the general flattening.

**U100. An array initialised from a range with a variable step crashes the compiler**
- Repro: `bugs/u100_array_from_range_variable_step.p8`: `ubyte[] arr = 0 to 10 step s`: InternalCompilerException
  "range expressions in vardecls should have been converted into array values" (`AstChecker`).
- Branch: fixed; a range used as an array initializer must have constant from, to and step values (checker error).

**U101. An asmsub with a long parameter in `@R0` and a long result in `@R0R1` crashes the 6502 code generator**
- Repro: `bugs/u101_asmsub_long_r0_returns_r0r1.p8`: "source dt size must be less or equal to target dt size"
  (`AsmAssignment.kt`).
- Branch: fixed; a long parameter or return value in a single register is a checker error asking for a register pair
  such as R0R1, also for a normal subroutine parameter.

**U103. The address of an element of a const typed pointer with a variable index crashes the 6502 code generator**
- Repro: `bugs/u103_const_pointer_variable_index.p8`: `const ^^ubyte bytes = $2000`, `&bytes[i]`: "addressOf of a
  constant should have been rewritten to a simple addition expression" (`AssignmentAsmGen`).
- Branch: fixed; `VariousCleanups` rewrites `&constptr[i]` to the constant address plus the index also for a const
  pointer.

**U104. Array elements as targets of a multi-value assignment crash the compiler**
- Repro: `bugs/u104_multi_assign_array_elements.p8`: `wa[1], ba[0] = multi()`: NullPointerException in `Inliner.after`.
- Branch: fixed; the Inliner copies each target of the multi-value assignment instead of rebuilding it from its
  identifier.

**U105. `pokebowl` crashes the 6502 code generator**
- Repro: `bugs/u105_pokebowl.p8`: `pokebowl(&mem, bb)`: AssemblyError "sizeof must have been replaced with a constant".
- Branch: fixed; the 6502 builtin dispatch handles `pokebowl` like `pokebool`.

**U106. `repeat` with a negative count crashes the compiler**
- Repro: `bugs/u106_repeat_negative.p8`: `repeat -1`: AssemblyError "invalid number of iterations" (cx16),
  "repeat count out of range 1..65536" (virtual). An error message with the position is expected.
- Branch: fixed; a negative constant repeat count is a checker error.

**U107. `xor` of a bool with itself crashes the compiler**
- Repro: `bugs/u107_xor_same_operand.p8`: `t xor t`: IllegalArgumentException "use PtBool instead" (`PtNumber`).
- Branch: fixed; the folds to zero in `ExpressionOptimizers` make a `PtBool` false for a bool result.

**U108. `%zpallowed` with one argument crashes the compiler**
- Repro: `bugs/u108_zpallowed_one_argument.p8`: IndexOutOfBoundsException in `AstChecker`.
- Branch: fixed; `%zpallowed` and `%zpreserved` with one argument give the existing "requires two addresses" error only.

**U109. String comparisons with a pointer and a virtual register crash the IR code generator**
- Repro: `bugs/u109_kotlin_testpointers_628.p8` (the program of the test "string comparisons still calling string
  compare routine" in `TestPointers.kt`, which only runs it with `writeAssembly = false`): "register r10 given multiple
  types! WORD and LONG" on virtual.
- Branch: fixed; a uword operand is zero-extended to the address type before the string compare syscall.

**U110. An array of structs with long fields crashes the 6502 code generator**
- Repro: `bugs/u110_array_of_structs_of_longs.p8`: `things[1].a` with `struct E8 { long a  long b }`:
  NotImplementedError "read long" (`AssignmentAsmGen`).
- Branch: fixed; the 6502 code generator reads a long field through the struct element pointer.

**U111. Dereferencing an element of an array of typed pointers crashes the compiler**
- Repro: `bugs/u111_deref_indexed_pointer_array.p8`: `values[3]^^` with `^^word[10] values`: NotImplementedError
  "cannot translate ArrayIndexedPtrDereference" (`CodeDesugarer`).
- Branch: fixed; `z[i]^^` becomes a `peekX(z[i])` call wherever it is used as a value; a non-numeric element type is an
  error.

**U112. `swap` of a variable and an array element crashes the 6502 code generator**
- Repro: `bugs/u112_swap_variable_and_element.p8`: `swap(ub, arr[1])`: NotImplementedError "swap bytes not supported
  yet for these expressions".
- Branch: fixed; the 6502 swap falls back to a temporary variable for every combination it has no special code for.

**U113. `%` on floats crashes the code generators instead of being a compile error**
- Repro: `bugs/u113_float_remainder.p8`: `f % 2.0`: NotImplementedError "float expression operator %" (cx16),
  "floating-point modulo not supported" (virtual). The docs say `%` is for integers only.
- Branch: fixed; `%` with a float operand is a checker error that points to `floats.mod()`.

**U114. A variable-step for loop over longs on 6502 stops with a stack trace**
- Repro: `bugs/u114_kotlin_testvariablestepforloops_379.p8` (from `TestVariableStepForLoops.kt`): AssemblyError
  "variable-step for loops over long ranges are not supported by the legacy 6502 code generator" with a stack trace.
  `TestVariableStepForLoops6502` expects this limitation; it should be an error message with the source position.
- Branch: fixed; a checker error for 6502 targets (without `-newcodegen`).

**U115. A one-line `%ir` block with two instructions crashes the IR parser**
- Repro: `bugs/u115_kotlin_testprog8parser_1137.p8` (from `TestProg8Parser.kt`, which uses `writeAssembly = false`):
  `%ir {{ load.b r0.b,#1.b return }}` on virtual: IRParseException "LOAD: immediate operand needs an explicit type".
- Branch: fixed; a line of inline IR with several instructions is split into one line per instruction, and invalid
  inline IR is a compile error with the position of the `%ir` block.

**U116. `-varshigh` on a target without high ram stops with a stack trace**
- Repro: `bugs/u116_pet32_varshigh.p8` with `-target pet32 -varshigh 1`: AssemblyError "current compilation target
  hasn't got the high ram area properly defined" from `ProgramAndVarsGen.footer`, where an error message is expected.
- Branch: fixed; `-varshigh` on a 6502 target without high ram is an error message, like `-varsgolden`.

**U117. A target configuration file with an unknown `cpu` crashes the compiler**
- Repro: `examples/customtarget/targetconfigs/atari.properties` with `cpu = z99`: IllegalArgumentException "No enum
  constant prog8.code.core.CpuType.CPUZ99". An unknown `output_type` or `encoding` was reported to do the same.
- Branch: fixed; an unknown `cpu`, `output_type` or `encoding` (and a missing or invalid property) is an error message
  that names the key and the valid values.

**U118. `extsub @bank 256` is accepted**
- Repro: `bugs/u118_extsub_bank_256.p8` compiles without an error; the docs give 0-255 as the range.

**U119. technical.rst mentions a `**` operator that doesn't exist**
- Where: `docs/source/technical.rst`, the BASIC ROM float routines list ("only needed if the program uses them or the
  ``**`` operator"); the grammar has no `**`.

**U120. `swap` with an element whose index is the other operand uses the new index**
- Repro: `bugs/u120_swap_dependent_index.p8`: `i = 1`, `swap(i, arr[i])` sets `i` to `arr[1]` (20) and then writes the
  old `i` into `arr[20]`, past the end of the array, instead of into `arr[1]`; virtual prints `20 20 30 40` where
  `20 1 30 40` is expected. The 6502 code generator does the same.

**U121. An array of struct instances that is initialized with struct variables crashes the compiler or loses them**
- Where: `CodeDesugarer.after(ArrayLiteral)`: it takes every name in the initializer for the variable the compiler made
  for a nested array literal, so it casts that variable's value to an array literal and removes the variable.
- Repro: `bugs/u121_array_of_struct_variables.p8`: `Point p` and `Point[2] arr = [p, q]`: NullPointerException. With
  initializers for both, `p` and `q` are removed from the program and a use of `p.x` gives "undefined symbol: p.x"; a
  `Point:[..]` initializer, one variable used twice, a memory-mapped variable, a variable of another type, an undefined
  name and a pointer array of pointer variables crash too.
- Branch: fixed; the element is a copy of the variable's initializer. It is an error when the variable has no constant
  initializer, or is written or has its address taken anywhere (the array is initialized at load time).

**U122. `x in low to high` with bounds of a smaller type than `x` crashes the compiler or compares only the low byte**
- Where: `SimplifiedAstMaker`, `desugar(range)` of a containment check: `x` and the bounds keep their own types.
- Repro: `bugs/u122_containment_in_narrower_range.p8`: a word in `0 to ub`: "source dt size must be less or equal to
  target dt size" (6502), "register given multiple types" (IR targets); a long in `0 to uw`: "Failed requirement".
  `uw in 0 to ub` compiles for 6502 when optimized but only looks at the low byte of `uw`: 259 is in `0 to 5`.
- Branch: fixed; the value and both bounds are converted to their common type.

**U123. A for loop over a range with an array as loop variable crashes the compiler**
- Where: `ConstantFoldingOptimizer.after(ForLoop)`: `require(loopvar.datatype.isBasic)`.
- Repro: `bugs/u123_for_loop_variable_is_array.p8`: `ubyte[3] a` and `for a in 0 to 3`: "Failed requirement". A string
  or a struct variable does the same.
- Branch: fixed; "incompatible range value type".

**U124. A range with a string as bound crashes the compiler on 6502 targets**
- Where: `RangeExpression.inferType` makes an array type with the string as element type.
- Repro: `bugs/u124_for_range_to_string.p8`: `for i in 0 to "x"`: "split word array element type must be word". The
  virtual and m68k targets give the error "range expression to value must be integer".
- Branch: fixed; that error on every target.

**U125. With `no_symbol_prefixing`, a symbol named `a` silently gives wrong code on 6502 targets**
- Where: the 6502 code generator writes the accumulator as the operand (`ror a`, `inc a`), which 64tass takes for a
  symbol `a` when one is in scope: with `a` at address $27, `ror a` becomes `ror $27`.
- Repro: `bugs/u125_no_symbol_prefixing_variable_named_a.p8` for cx16: prints `144 2 5` instead of `51 1 5`, and a
  variable `a` that isn't constant is overwritten. Parameters, constants, labels, subroutines and blocks named `a` are
  symbols too; `A`, `x` and `y` are fine.
- Branch: fixed with an error for such a name on 6502 targets; the parameters of `math.mul32` and `math.gcd` (which
  have no accumulator shifts, so they work on `master`) are renamed for it.

**U128. `swap` with an element of a pointer field crashes the compiler, and its temporary can clash with a variable**
- Where: `CodeDesugarer.after(Swap)` from 48a826db0: the temporary is called `swaptmp0`, which a program can use too,
  and an operand that is an element of a pointer field gives a NullPointerException. The crash of a swap in a nested
  scope was fixed by a932da220.
- Repro: `bugs/u128_struct_swap_nested.p8`: `swap(a.next[0], b)` with `a` and `b` struct variables: NullPointerException.
- Branch: fixed; the temporary is declared in the subroutine as `prog8_swaptmp_N`, and such an element is an error.

**U129. Adding or subtracting 2 to a float through a struct pointer crashes the IR optimizer**
- Where: `IRPeepholeOptimizer.removeUselessArithmetic` joins two `inc.f` or `dec.f` into an `add.f` with an integer.
- Repro: `bugs/u129_float_field_minus_two.p8`: `q.f -= 2.0`: "integer immediate can't have float type", only when
  optimized.
- Branch: fixed; float instructions are not joined.

**U130. A program with more than 98999 virtual registers can't be compiled for the IR targets**
- Where: `RegisterPool.next` numbers the registers of the whole program from 1 and stops at 99000, where the syscall
  registers (99000-99299) start; `RegisterNum` allows only 0-99999, and the VM's register files have 99999 entries.
- Repro: `bugs/u130_many_registers.p8` (generated: 1600 subroutines of 4 statements): "register pool depleted" on
  virtual and qemu68k. Numbering from 1 in every subroutine isn't a way out: the VM and the m68k
  code generator share one register file, and a call is only safe because no two subroutines share a number.
- Branch: fixed; the pool steps over the syscall registers (99000-99399 here, with the quad registers 99300-99399
  that the branch's llvm `fileio` uses) and goes up to 9999999, the VM's register files grow to
  what the program uses, and the m68k renumbering and the frame layout skip the syscall registers instead of stopping
  at 99000.

**U131. In a program with more than 50000 virtual registers, a repeat loop on the VM may never end**
- Where: `VmProgramLoader` gives the counter of a constant `repeat` loop the registers from 50000 on, avoiding only
  those of the loop body; a subroutine that the body calls can use the same register and overwrite the counter.
- Repro: `bugs/u131_vm_loop_counter_register.p8` (generated: 1000 subroutines, 64009 registers, called from a
  `repeat 2`): on the VM it never ends instead of printing `ok`.
- Branch: fixed; the counters get the registers after the highest one the program uses.

**U132. Looking up a name scans the whole subroutine, so a large subroutine compiles in quadratic time**
- Where: `IStatementContainer.searchSymbol` walks a scope's statements in order; a name the subroutine doesn't
  declare (a block variable, a library routine) is only found after the whole subroutine was scanned, and the AST
  passes look names up for nearly every expression.
- Repro: `bugs/u132_u133_large_subroutine.p8` (one subroutine of 4000 statements that use a block variable): 28 s on
  virtual, about half of it in `searchSymbol`; 1000 statements take 3 s, 2000 take 8 s.
- Branch: fixed; the statement lists of the parsed modules, blocks and statement blocks are a `StatementList`, which
  indexes the names its statements define and rebuilds the index after any change; nested scopes are searched as
  before, so the result is the same. The repro takes 13 s; the generated code is unchanged.

**U133. The IR peephole optimizer takes quadratic time on a large chunk**
- Where: `IRPeepholeOptimizer.removeUselessArithmetic` guards its merge of an ADD or SUB immediate with the next
  instruction, and its BITCLR, BITSET and BITTOG rewrites, with the function-wide `changed`: after the first change in
  a chunk they are skipped for the rest of it. `peepholeOptimize` then starts all passes again on the whole chunk for
  each merge, and `collapseConversions` and `fuseLoadExtend` count the registers of the whole chunk each time. A
  subroutine without branches is one chunk.
- Repro: `bugs/u132_u133_large_subroutine.p8`: after the U132 fix, 1774 rounds over a chunk of 26630 instructions, 1715
  of them for one merge each; about 11 of the 13 s.
- Branch: fixed; those rules look at a flag for the current instruction. The repro takes 2 s, with the same IR.

**U134. The IR peephole optimizer can rewrite the wrong instruction after folding an immediate load**
- Where: `IRPeepholeOptimizer.removeUselessArithmetic` walks the chunk backwards over a copy of its instructions. When
  `optimizeImmediateLoad` folds a `load` two instructions back into an `addr`, `subr`, `mulr` or a similar instruction
  and removes it, the copy no longer matches the chunk, and a rule for the instruction in between writes its result
  over the folded one.
- Repro: the test "an immediate load folded from two instructions back doesn't shift the rest of the pass" in
  `codeGenIntermediate/test/TestIRPeepholeOpt.kt`: `load r2,#5`, `add r1,#1`, `addr r1,r2` adds 2 to r1 instead of 6.
  Not seen in a compiled program yet: the constant folding in the AST usually leaves no such load.
- Branch: fixed; the pass stops after such a removal and the next round goes on.

**U135. A long times a long is 0 when the multiplier's set bits are all above its low byte (6502 targets)**
- Where: `multiply_longs` in `compiler/res/prog8lib/math.asm`: the early exit after the multiplier is shifted right
  tests `P8ZP_SCRATCH_W1` and `P8ZP_SCRATCH_W2`, the low bytes of its two words, and ends the loop while a bit is
  still in `P8ZP_SCRATCH_W1+1` or `P8ZP_SCRATCH_W2+1`.
- Repro: the test "multiply_longs with a multiplier whose set bits are all above its low byte" in
  `compiler/test/codegeneration/TestExecution6502.kt`: `257 as long * 1024`, `7 * $20000` and `7 * -1024` are 0.
- Branch: fixed; the exit tests all four bytes.

**U136. The C64 `floatsafe` zero page list has cells that the BASIC ROM's float routines use**
- Where: `C64Zeropage.kt`: `FLOATSAFE` is `KERNALSAFE` minus the float accumulators, and keeps `$07` (INT, for
  `floor`, `ceil`, `round`), `$0d` (GIVAYF writes the type flag: every integer that becomes a float), `$14-$15`
  (GETADR), `$47` (FOUT) and `$4e-$52` (the third temporary float: `sqrt`, `pow`). The ROM bytes at `$b393`
  (`stx $0d`), `$bce4`, `$b808` and `$be9d` show the stores. (`$73-$8a`, CHRGET, is out of the list on `master` since
  d8f88198d.)
- Repro: a program with many `ubyte @zp` variables that calls the float library sees some of them change (seen in
  VICE by p8p8).
- Branch: fixed; those cells are out of the list.

**U137. The `full` and `kernalsafe` zero page lists give out cells the KERNAL's interrupt handler uses (PET, C64, C128)**
- Where: `PETZeropage.kt`: `full` and `kernalsafe` are `$00-$ff` minus a few cells, so they include the IRQ, BRK and NMI
  vectors at `$90-$95` (the editor ROMs do `jmp ($0090)` at `$e452`) and the screen editor's cells from `$ab` up.
  `C64Zeropage.kt` `full`: the IRQ at `$ea31` writes `$c6` and, when the cursor blinks, `$cd-$cf` and through
  `($d1),y` and `($f3),y`. `C128Zeropage.kt` `full`: the handler writes `$e2-$e3`, `$f1` and reads `$d7-$d9`,
  `$e0-$e1`, `$ec` (found with p8p8's ROM tracer, not run in an emulator). The custom target examples
  `tinyc64.properties` and `tinypet.properties` had the same lists.
- Repro: PET `%zeropage kernalsafe` with 100+ assigned `@requirezp` variables, `txt.print` and `sys.wait(20)` never
  returns in xpet; C64 `%zeropage full` with 205 zeroed `@requirezp` variables and `sys.wait(400)` finds 3 changed.
- Branch: fixed; PET `full` is `$00-$8b,$96,$9c-$9d,$9f-$a5,$ab-$c3,$c7-$e2,$e7-$f7,$fb-$ff` and `kernalsafe`
  `$00-$0f,$11-$76,$79-$8b`; C64 and C128 `full` leave out the cells above.

**U138. `txt.setcc` writes the colour to screen row + `$d400` when the screen was moved (C64, C128)**
- Where: `c64/textio.p8` and `c128/textio.p8`: `setcc` takes the character address from `setchr._screenrows` and adds
  `$d4` to its high byte for the colour, which is `$d800` only for a screen at `$0400`. A program that moves its
  screen and patches `_screenrows` gets the colour in other memory; `setclr._colorrows` has the right address.
- Repro: make row 0 of `setchr._screenrows` `$5000` and call `txt.setcc(3, 0, 2, 5)`: the colour lands at `$2403`.
- Branch: not fixed (library source; the screen at `$0400` is documented).
