# The Phase M Handbook

*A primer on M76, and a reference for how Phase DB implements it.*

Version 1.0 Draft for internal onboarding

---

## How to use this document

This handbook has two halves:

- **Part I, M, the language** is a from-scratch primer. If you've never touched
  MUMPS/M before, start here. It assumes general programming experience but
  nothing about M specifically.
- **Part II, Phase M** covers everything specific to *this* codebase: what
  subset of the standard is actually implemented, Phase's own extensions
  (time-travel being the big one), what's deliberately not built yet, and how to
  work with the REPL and the Java internals.

---

# Part I, M, the Language

## 1. What M is, and why it looks the way it does

M (MUMPS, "Massachusetts General Hospital Utility Multi-Programming System") is
one of the oldest still-in-production programming languages, originally built
for hospital record systems in the late 1960s. Two things it got right early,
which is why a database project in 2026 is still worth building on it:

1. **The language and the database are the same thing.** There's no ORM, no
   separate query language, no impedance mismatch between "the thing your code
   manipulates" and "the thing that's persisted." A variable prefixed with `^`
   *is* a database write. This is the single most important idea to internalize
   before anything else in this handbook makes sense.
2. **Storage is a sparse, arbitrarily-deep tree**, not a table. Every "global"
   (persistent variable) is a tree keyed by subscripts, and any node in that
   tree can hold both a value *and* have children, simultaneously; see §5.

M is old, terse, and was designed for teletype terminals where every keystroke
cost something, hence the aggressive command abbreviations (`S` for `SET`, `W`
for `WRITE`) and the complete absence of operator precedence (see §4).

## 2. Variables: locals vs. globals

M has exactly two kinds of variables, distinguished by a sigil:

|            | Syntax              | Lifetime                                                              | Scope                                                 |
|------------|---------------------|-----------------------------------------------------------------------|-------------------------------------------------------|
| **Local**  | `X`, `SUM`, `%TEMP` | Dies when the process ends (or is explicitly `KILL`ed / `NEW`-scoped) | Process-wide by default, *not* per-subroutine, see §7 |
| **Global** | `^ORDERS`, `^X`     | Persistent, lives in the database, survives process death             | Shared across every process that opens the database   |

```
SET X=5           ; local, in-memory only
SET ^X=5          ; global, written to disk, durable, shared
```

That single `^` is the entire syntactic distance between "scratch variable" and
"database write." There is no `SAVE`, no `commit()`, no separate persistence API
to call, `SET` on a global *is* the write.

## 3. Values: everything is a string

M has exactly one data type: the string. There is no integer, no float, no
boolean, no date type. Numbers are just strings that happen to look numeric, and
M performs implicit **numeric-string coercion** whenever a string is used in an
arithmetic or comparison context.

The coercion rule is a **leading-numeric-prefix** rule, and it is famously
unforgiving:

```
"12abc"  → coerces to 12       (reads the leading numeric prefix, ignores the rest)
"abc"    → coerces to 0        (no valid leading numeric prefix at all)
"  12"   → coerces to 0        (!), leading whitespace is NOT skipped
```

That last one catches everyone at least once. M does not trim leading whitespace
before coercing, a string starting with a space coerces straight to zero. This
is a real, documented quirk of the standard, not a bug in any particular
implementation.

**Truth** works the same way: any value coerces to a number, and nonzero is
true. `IF X` is really `IF X≠0` after coercion, a non-numeric string like
`"hello"` is falsy, because it coerces to `0`.

**Booleans**, similarly, don't exist as a type, M represents them as the
strings `"1"` and `"0"`, produced by relational operators (`=`, `<`, `>`, etc.)
and consumed by truth tests.

## 4. Expressions: no operator precedence

This is the single strangest thing about M for anyone coming from almost any
other language:

```
2+3*4
```

In M, this is **20**, not 14. Binary operators associate **strictly left to
right**, `2+3*4` parses as `(2+3)*4`. There is no precedence table at all. `*`
does not bind tighter than `+`. This is real, standard M behavior, not a
simplification or a bug in any particular implementation, it goes all the way
back to the 1977 standard.

The only way to control evaluation order is explicit parentheses:

```
2+(3*4)     ; = 14, if that's what you meant
```

If you're writing anything with mixed operators, get in the habit of
parenthesizing explicitly, M will never save you from left-to-right evaluation
the way C-family languages save you with precedence rules.

## 5. Globals: the sparse tree, and "node duality"

A global is addressed by a name plus zero or more comma-separated
**subscripts**:

```
^ORDERS                          ; the "root" of the ORDERS tree
^ORDERS(1)                       ; subscripted by 1
^ORDERS(1,"PRICE")               ; two levels deep
^ORDERS(1,"LINES",3,"QTY")       ; four levels deep, no fixed depth limit
```

Subscripts can be numbers or strings, and M's collation rule treats them
specially (see §5.2 below), this is *not* the same as string comparison.

### 5.1 Node duality

**A node can simultaneously hold a value AND have children.** These are not
mutually exclusive.

```
SET ^ORDERS(1)="summary text"
SET ^ORDERS(1,"PRICE")=100
```

After both of these, `^ORDERS(1)` has its own scalar value (`"summary text"`)
*and* has a child at `^ORDERS(1,"PRICE")`. Neither write disturbed the other.
There's no "this is a leaf XOR this is a branch" rule, a real M tree is more
like a filesystem where every directory can also contain a file with the
directory's own name, at the same time.

`$DATA` (see §6) is the intrinsic that tells you, precisely, which of the four
possible states a given node is in, this is important enough that it's a
four-way result, not a boolean.

### 5.2 Subscript collation: numbers sort before strings, always

M defines a **canonical numeric form** for subscripts: no leading zeros, no
leading `+`, no trailing zeros after a decimal point, no trailing `.`, no
exponent notation. `1`, `23`, `-4`, `1.5` are canonical. `01`, `+1`, `1.50`,
`1.0` are **not** canonical, they're treated as plain strings, even though they
look numeric.

This matters because collation order depends on it: **every canonical-numeric
subscript sorts before every string subscript**, and within each group, numerics
sort *numerically* (`1 < 2 < 10`, not lexicographically) while strings sort
lexicographically. A subscript like `"1.0"`, numeric-looking but non-canonical
— sorts in the *string* group, not the numeric one, and `^A(1)` and `^A("1.0")`
are genuinely different, unrelated subscripts, not "the same key with different
formatting."

This is why `$ORDER` traversal (§6) walks subscripts in a specific,
sometimes-surprising order: all the canonical numbers first, in numeric order,
then all the strings, lexicographically.

## 6. The core intrinsic functions

Intrinsics are M's built-in functions, always prefixed with `$`. Three of them
are the backbone of almost every real M program:

### `$DATA(ref)`, four-state existence check

```
$DATA(^X)
```

Returns one of four values, not a boolean:

| Result | Meaning                                            |
|--------|----------------------------------------------------|
| `0`    | No value at this exact node, no children either    |
| `1`    | Has a value at this exact node, no children        |
| `10`   | No value at this exact node, but has children      |
| `11`   | Has a value at this exact node, *and* has children |

The idiom `IF $DATA(^X)>9` ("has children, regardless of its own value") is
standard M and worth knowing on sight, it's checking bit position, not doing
arithmetic comparison in the usual sense (`10` and `11` are both `>9`; `0` and
`1` are not).

### `$ORDER(ref)`, walk a subscript level

`$ORDER` is how you iterate over a global's children at one level, in collation
order (§5.2), **without loading the whole tree into memory.** Given a (possibly
non-existent) starting subscript, it returns the *next* one that actually
exists:

```
SET I=""
FOR  SET I=$ORDER(^ITEM(I)) QUIT:I=""  WRITE I,":",^ITEM(I),!
```

This idiom, start from `""` (which sorts before everything), loop, quit when
`$ORDER` returns `""` again (meaning "no more"), is the standard M way to
enumerate a subscript level. It appears constantly in real M code; get
comfortable with it early.

### `$TEST`, the last IF/postconditional result

Every `IF` (and every postconditional, see §9) sets the special variable
`$TEST` to its truth result. `ELSE` checks `$TEST` from the *last* `IF` on the
line, which is why `ELSE` in M takes no condition of its own, it's entirely
dependent on state left behind by the preceding `IF`.

### Other common intrinsics
`$LENGTH`, `$PIECE`, `$EXTRACT` (string-manipulation), `$JOB` (process
identifier), `$HOROLOG` (current date/time as an M-internal number). These exist
across the standard; which ones Phase currently implements is covered in Part II
§3.

## 7. Locals are process-global, not per-subroutine

This is the second big surprise for anyone coming from a block-scoped language.
A local variable in M is visible to the *entire process*, every subroutine
call, every nesting level, by default. There is no automatic per-function
scoping the way there is in almost every modern language.

```
SET X=1
DO SUB
WRITE X    ; prints whatever SUB left X as, SUB saw and could modify the SAME X
```

If you want a subroutine to have its own private copy of a variable that's
automatically restored when the subroutine returns, you must say so explicitly
with `NEW`:

```
SUB  NEW X
     SET X=99
     QUIT
     ; X reverts to its pre-DO value here, back in the caller
```

`NEW X` stack-scopes `X` for the remainder of the current `DO`/tag-call frame:
it saves whatever `X` was bound to (or "was undefined"), clears it, and
automatically restores the saved binding when that frame `QUIT`s. Bare `NEW` (no
arguments) does this for *every* currently-defined local at once. Forgetting
`NEW` on a subroutine's working variables is one of the most common real-world M
bugs, variable names collide silently across your whole call stack unless you
opt out per-name.

## 8. Control flow is line-oriented, not block-structured

M's control flow constructs don't wrap a block the way `if { }` does in C-family
languages. `IF` and `FOR` govern **the rest of the current line**, full stop:

```
IF X>0 WRITE "positive",! WRITE "still true branch",!
```

Both `WRITE`s execute only if `X>0`, because they're on the same line as the
`IF`. As soon as you go to a new line, you're out of the `IF`'s scope entirely
(barring the dotted-block convention some dialects use for multi-line bodies,
and which Phase supports via leading-dot indentation, see Part II).

`GOTO` and `DO TAG` resolve to a **line-tag lookup**, not a nested-scope lookup
— routines are fundamentally a flat, indexable list of lines with labels, closer
to assembly with named jump targets than to a tree of nested blocks. This is a
deliberate design property, not an implementation shortcut, see Part II §4 for
why Phase's internal AST mirrors this shape directly.

## 9. Postconditionals, the `:` qualifier

Nearly every M command can be conditionally skipped with a trailing `:expr`:

```
WRITE:X>0 "positive",!
QUIT:I=""
SET:DONE X=1
```

This reads as "do this command, but only if `expr` is true", functionally
similar to a single-statement `IF`, but attached directly to the command it
guards rather than wrapping it, and evaluated *before* the command's own
arguments in most implementations. You'll see this constantly in real M, the
`$ORDER` loop idiom in §6 uses exactly this (`QUIT:I=""`).

## 10. A minimal working example

Putting the above together:

```
MAIN ; entry point (tag with no leading space = a line label)
 NEW I,SUM
 SET SUM=0
 FOR I=1:1:5 SET SUM=SUM+I
 WRITE "SUM=",SUM,!
 SET ^ORDERS(1,"PRICE")=100
 IF ^ORDERS(1,"PRICE")>50 WRITE "expensive",! ELSE  WRITE "cheap",!
 QUIT
```

Line by line: `NEW` stack-scopes two working locals; `FOR I=1:1:5` is
start:increment:stop form, running the rest of the line five times; the `SET` on
a `^`-prefixed name is a durable database write; the `IF`/`ELSE` pair relies on
`$TEST` as described in §9; `QUIT` ends the routine.

---

# Part II, Phase M

## 1. What Phase M actually is

Phase DB's core is a from-scratch M76 implementation: tokenizer → parser → AST →
tree-walking interpreter, backed by a purpose-built storage engine (`PhaseDB`)
instead of a generic key-value store. The target baseline is deliberately the
**1977 ANSI standard**, not "everything M ever grew into" across fifty years
and a dozen vendors. Anything beyond that baseline is treated as a **named,
documented extension** layered on top, never silently folded in as if it were
always part of "real M." This keeps the scope of "what does Phase actually
support" answerable by reading a list, not by archaeology.

## 2. Architecture, in one pass

```
source text (a .m-shaped string)
    │
    ▼
Tokenizer.tokenize(line)         , one logical line → List<Token>
    │
    ▼
Parser.parseLine(tokens, ...)    , tokens → Stmt.Line (AST)
    │
    ▼
RoutineBuilder.build(name, src)  , splits multi-line source, strips dot-block
                                     markers, builds the tag→line-index map,
                                     produces one Stmt.Routine
    │
    ▼
Interpreter.run(routine)         , tree-walks the flat line list, executing
                                     against one Environment (locals) and one
                                     PhaseDB handle (globals)
```

**Key implementation files** (all in `com.phase.db.lang` unless noted):

| File                                             | What it is                                                              |
|--------------------------------------------------|-------------------------------------------------------------------------|
| `Token.java` / `Tokenizer.java`                  | Lexer, one M line in, flat token list out                               |
| `Expr.java` / `Stmt.java`                        | The AST, sealed interfaces, one record per node kind                    |
| `Parser.java`                                    | Tokens → AST, one line at a time                                        |
| `RoutineBuilder.java`                            | Multi-line source → `Stmt.Routine` (dot-depth stripping, tag map)       |
| `Interpreter.java`                               | The tree-walking evaluator, fetch/execute loop over `Stmt.Routine`      |
| `Environment.java`                               | Local-variable storage for one process, see §5 below                    |
| `MValue.java`                                    | All numeric coercion, arithmetic, and comparison semantics in one place |
| `MRuntimeException.java`                         | M runtime errors (`<UNDEFINED VARIABLE>`, `<DIVIDE BY ZERO>`, etc.)     |
| `com.phase.db.PhaseDB`                           | The storage engine globals actually write through                       |
| `com.phase.db.model.SubscriptPath` / `Subscript` | Subscript addressing and M's collation rule, as real Java types         |

### Why the AST is a flat line list, not a nested block tree

This is worth calling out explicitly because it's an easy place to reach for the
"obvious" design and get it wrong. A Java-shaped AST for `IF`/`FOR` would nest a
body inside the construct, the way `if { }` naturally does in a C-like grammar.
Phase's `Stmt.java` deliberately does **not** do this, `Stmt.If` and `Stmt.For`
hold no body at all. Per Part I §8, M's control flow is genuinely line-oriented,
not block-structured: `IF`/`FOR` scope to "rest of the current line," and
`GOTO`/`DO TAG` resolve as a tag → line-index lookup. Modeling this as nested
blocks would force an "un-flattening" step before any future bytecode/VM pass
could consume it, a real M VM needs exactly a flat, indexable line array with a
program counter and jump targets resolved to indices, so the AST is already in
that shape. `Interpreter` executes it by maintaining a line cursor
(`pcLine`/`pcStmt`), a program counter in miniature, rather than by recursing
into nested block statements.

## 3. What's actually implemented right now
### Commands

| Command                               | Status |                                                                                  |
|---------------------------------------|--------|----------------------------------------------------------------------------------|
| `SET`                                 | Y      | including multi-target (`SET A=1,B=2`)                                           |
| `KILL`                                | Y      | bare (kill-all-locals), point-kill, and subtree-kill                             |
| `WRITE`                               | Y      | including `!` (newline), `#` (form feed), `?N` (tab-to-column)                   |
| `IF` / `ELSE`                         | Y      | multi-condition `IF` (comma-separated, ANDed), `$TEST`-driven `ELSE`             |
| `FOR`                                 | Y      | all three 76 forms: bare, `FOR X=start`, `FOR X=start:inc[:stop]`                |
| `DO`                                  | Y      | bare (implicit block), tag call, `TAG^ROUTINE` (needs a `RoutineLoader`, see §6) |
| `GOTO`                                | Y      |                                                                                  |
| `QUIT`                                | Y      | valueless and value-returning forms                                              |
| `NEW`                                 | Y      | named and bare (stack-scopes all current locals)                                 |
| `LOCK` / `UNLOCK`                     | Y      | `+`/`-`/bare forms, advisory and non-recursive (see §7)                          |
| Anything else (`HALT`, `XECUTE`, ...) | N      | parses as `Stmt.Unsupported`, throws `<NOTIMPL>` at execution                    |
|                                       |        |                                                                                  |

### Intrinsics

| Intrinsic                                         | Status |                                                                                  |
|---------------------------------------------------|--------|----------------------------------------------------------------------------------|
| `$DATA`                                           | Y      | full four-state semantics                                                        |
| `$ORDER`                                          | Y      | (time-traveled `$ORDER`, `^[tx]REF` inside `$ORDER`, is **not** implemented yet) |
| `$LENGTH`                                         | Y      |                                                                                  |
| `$PIECE`                                          | Y      |                                                                                  |
| `$EXTRACT`                                        | Y      |                                                                                  |
| `$TEST`                                           | Y      |                                                                                  |
| `$HOROLOG`                                        | Y      |                                                                                  |
| `$JOB`                                            | Y      | (maps to the owning Java `Thread`'s id)                                          |
| Everything else (`$FIND`, `$CHAR`, `$ASCII`, ...) | N      | throws `<NOTIMPL> $NAME is not yet implemented`                                  |
|                                                   |        |                                                                                  |

### Operators

All of `+ - * ** / \ #` (arithmetic incl. integer-divide and modulo), `= < > '`
(relational, with `'` as NOT-prefix), `_` (concat), `&` `!` (logical AND/OR,
note `!` is *also* the WRITE newline item; context disambiguates), `[`
(contains), `]]` (sorts-after, per M's collation not ASCII collation), all
implemented in `MValue.java`, all left-to-right with zero precedence per Part I
§4.

**Not implemented:** the `?` pattern-match operator. `MValue.matchesPattern`
exists as a stub and throws `<NOTIMPL>` unconditionally, full M pattern grammar
(repeat counts, alternation, literal runs) hasn't been started.

**Not implemented:** `@` indirection. It's lexed correctly (`Token.Type.AT`) so
the tokenizer doesn't choke on it, and the parser builds an `Expr.Indirect` node
so surrounding syntax parses cleanly, but `Interpreter.eval` throws on it. If
you need indirection for something, that's a real gap, not an oversight to work
around silently.

## 4. Time-travel, Phase's flagship extension

This is the headline extension beyond 76-baseline M, and it's worth
understanding both the syntax and *why* it's shaped this way, since the
alternatives were seriously considered and rejected for specific reasons.

### 4.1 Syntax

```
^[50]ORDERS(id)                          ; as of transaction 50
^["2024-01-01 00:00:00"]ORDERS(id)       ; as of this date/time
^[TX]ORDERS(id)                          ; bracket contents are a full M expression,
                                          ;  evaluated at runtime
```

The bracket sits directly after the global's `^` sigil. Its **runtime type**
decides the dispatch, no separate syntax is needed for "as of a transaction"
vs. "as of a timestamp": a numeric bracket value routes through the
transaction-id revision lookup, a string value routes through timestamp-based
lookup.

### 4.2 Why this shape, specifically

Three alternatives were considered and rejected, worth knowing so you don't
propose them again without knowing they were already weighed:

- **A global interpreter mode** (`TSTART AS OF @TX 50`, applying to a whole
  execution scope), rejected because it doesn't compose. Mixing a historical
  read and a live read in the same line, or even the same routine, would need
  nested scoping just to express something the bracket form handles trivially.
- **A function-call wrapper** (`$VIEW(^ORDERS(id,"PRICE"), 50)`), rejected
  purely for readability; the bracket form puts the time qualifier visually
  where it belongs, right after the sigil, instead of wrapping the whole
  expression.
- **A routine-level pragma**, rejected as too restrictive; it can't express
  "mostly live reads, one field historical," which is a completely normal real
  case.

### 4.3 Rules to know

- **Read-only.** `SET ^[50]ORDERS(id)=...` is a hard error, there is no
  "rewrite history" semantic, by design.
- **No new undefined-value concept.** A time-traveled read of something that
  didn't exist yet at that point in history behaves exactly like reading an
  undefined live reference: `$DATA` reports `0` (or `10` if descendants existed
  by then), a bare read throws `<UNDEFINED VARIABLE>`. Time-travel doesn't
  introduce a second kind of "nothing."
- **No block-scoping for repeated snapshots**, bind the marker to a local
  instead: ``` SET TX=50 SET A=^[TX]ORDERS(id,"PRICE") SET
  B=^[TX]ORDERS(id,"COST") ``` This was a deliberate choice not to invent a new
  scoping construct ahead of evidence it's actually needed.
- **`$ORDER` through a time-traveled reference is not implemented yet** (§3),
  `Interpreter` throws `<NOTIMPL>` if you try.

## 5. Locals, `Environment`, and `NEW`, the implementation side

Part I §7 covers the *language* behavior; here's how it's actually built,
because it explains a couple of subtleties.

`Environment` holds **all** of one process's locals for the process's entire
call stack, this is a direct, literal implementation of "locals are
process-global, not per-frame" (Part I §7). There's exactly one `Environment`
per `Interpreter`, constructed once, and every `DO`/tag-call just pushes/pops a
*frame boundary* against it, it does not create a new variable-storage scope
the way a stack frame would in most languages.

**A bare local and a subscripted local are independent storage slots**, reusing
the same "node duality" design used for globals (Part I §5.1). `SET X=1` and
`SET X(1)=2` don't collide; a local's own bare value lives at
`SubscriptPath.ROOT` internally, subscripted values live at deeper paths, and
this lets `$DATA`-on-a-local, `KILL` of a local subtree, and `$ORDER` over local
subscripts all reuse the exact same `GlobalRanges` range-query primitive the
storage layer uses for real globals, no second, parallel implementation.

`NEW`'s stack-scoping is implemented as a **stack of pending restore actions**,
one list per call frame, pushed by `newVar`/`newAll` and popped (in reverse
order) when `Interpreter` calls `popFrame()` on `DO`/tag-call exit. If you're
debugging something that looks like a `NEW`-scoping bug, this is the mechanism
to look at, `Environment.pushFrame()`/`popFrame()`/`newVar()`.

## 6. `DO TAG^ROUTINE`, cross-routine calls

`Interpreter` exposes a settable seam for this:

```java
public interface RoutineLoader {
    Stmt.Routine load(String routineName);
}
public RoutineLoader routineLoader; // null by default
```

**Left unset by default**, cross-routine `DO TAG^ROUTINE`/`DO ^ROUTINE` calls
are unsupported until something wires this up to actually fetch a routine's
source and build it (presumably: look it up in `PhaseDB` per the
routines-as-files convention below, then `RoutineBuilder.build` it). If you hit
`<UNDEFINED LABEL>` or similar on a cross-routine `DO` and the target routine
definitely exists, check whether `routineLoader` is actually set on that
`Interpreter` instance first.

Per the design doc, the intended storage model for routines is: **routines are
files**, stored the same way `MACLIB` was in the prior Pick-based design, each
routine is one item in a routine-storage table, keyed by routine name, source
text as the value. `DO TAG^ROUTINE` resolves the tag to a line offset *within
that routine's source*, at call time. This reuses Phase's existing `(file,
id)`-shaped storage convention rather than inventing something new.

## 7. Locking, advisory, non-recursive, and a known race

`LockTable` (package `com.phase.db`, package-private) implements M's
`LOCK`/`UNLOCK` exactly per the 76 model, this is worth internalizing because
it means locking does **less** than people instinctively expect coming from a
database with real row/table locks:

- **Advisory.** Holding a lock has *zero* effect on
  `get`/`set`/`pointKill`/`killSubtree`, those proceed regardless of who holds
  what. `LOCK` is purely a cooperative signal between processes that choose to
  check it; nothing in `PhaseDB` enforces it.
- **Non-recursive.** Locking `^ORDERS(id)` does not lock, block, or even notice
  `^ORDERS(id,"PRICE")`. These are entirely independent keys. This is a direct,
  deliberate consequence of path-granular storage, fine-grained locking was one
  of the *motivations* for that storage redesign, not an accident of it.
- **Reentrant per owner-thread.** "Process" maps to Java `Thread` here
  (`PhaseDB` is otherwise purely synchronous per caller). A second `acquire` by
  the same thread on the same path increments a depth counter rather than
  deadlocking against itself.

**Known, accepted race:** `killSubtree` never consults `LockTable` at all. A
concurrent holder of a fine-grained descendant lock can have their write
silently erased by an unrelated subtree kill, or vice versa. This is
*intentional*, it's a faithful reproduction of how real production MUMPS
systems behave (locking has always been advisory and non-recursive; `KILL` has
never checked descendant locks), and it's documented as accepted behavior, not
something to be "fixed" without a deliberate design change. If you're tempted to
patch this, read `LockTable`'s class doc and design doc §3.7 first, two
alternatives were already considered and explicitly deferred (not rejected)
pending real evidence the race matters in practice.

## 8. Storage internals, briefly

You don't need to read `PhaseDB.java` end-to-end to work on the language layer,
but a few facts save confusion:

- **A global's storage is a `NavigableMap<SubscriptPath, Revision>`** (backed by
  `TreeMap`), keyed by `SubscriptPath`'s natural ordering, which is defined so
  a node's own entry sorts immediately before all its descendants' entries. That
  ordering property is *the* primitive both subtree `KILL` and `$ORDER`
  traversal are built on: `subMap(prefix, prefix.subtreeUpperBound())` yields
  exactly "this node and everything beneath it" as one contiguous range, in one
  map operation.
- **Every write goes through a WAL** (write-ahead log) with periodic checkpoint
  snapshots, `Checkpoint.files` holds only the *latest* revision per path; full
  history lives in WAL commit entries. This is what makes time-travel (§4)
  possible at all, a historical read walks the revision chain, it isn't a
  separate storage mechanism bolted on afterward.
- **Values are stored as plain strings, no codec.** Per Part I §3, M values are
  fundamentally strings, the storage layer doesn't do any type-aware encoding;
  `MValue` is where all the numeric interpretation happens, entirely at the
  point of use, not at rest.

## 9. Using the REPL

`Repl.java` is the terminal front-end, direct-mode M, one
`Interpreter`/`Environment`/`PhaseDB` instance persisting for the whole session,
so locals set on one line are still there on the next (exactly like a real M `>`
prompt).

```
javac -cp .:jackson-databind.jar:jackson-core.jar:jackson-annotations.jar *.java Repl.java
java  -cp .:jackson-databind.jar:jackson-core.jar:jackson-annotations.jar Repl /tmp/phasem.db
```

```
M> SET X=5 WRITE X,!
5
M> SET ^ORDERS(1,"PRICE")=100
M> WRITE $DATA(^ORDERS(1)),!
0
M> WRITE ^ORDERS(1,"PRICE"),!
100
```

A line ending in a trailing `\` continues onto the next physical line before
anything is parsed or run, a REPL-only convention for typing multi-line
constructs (e.g. a dotted `DO` block) interactively, not new M grammar.
`.quit`/`.exit` close the database cleanly and exit; `.help` lists REPL-only
commands.

## 10. What's explicitly out of scope (for now)

Called out here so nobody spends a afternoon "fixing" something that's actually
a known, deliberate gap:

- **`$$` extrinsic functions** (post-76 dialect feature), not attempted.
- **Structured error handling** beyond an uncaught error halting the routine
  (76-baseline behavior, which is what's implemented via plain Java exception
  propagation out of `Interpreter.run`), real design work (TRY/CATCH-style vs.
  `$ECODE`-style) is flagged as a dedicated future pass, not decided yet.
- **Object/class extensions** from later M dialects, not in scope at all.
- **Macros**, a redesigned successor to the old Pick-era
  `MACLIB`/`MacroRegistry` concept is planned but not built.
- **The `?` pattern-match operator** and **`@` indirection**, see §3.
- **Subtree-lock-aware `KILL`**, see §7.

---

## Appendix A, Command abbreviations reference

M's terse abbreviations are still standard practice; both forms work anywhere
Phase's parser is fed valid M.

| Full    | Abbrev. | Full   | Abbrev. |
|---------|---------|--------|---------|
| `SET`   | `S`     | `FOR`  | `F`     |
| `KILL`  | `K`     | `DO`   | `D`     |
| `WRITE` | `W`     | `GOTO` | `G`     |
| `IF`    | `I`     | `QUIT` | `Q`     |
| `ELSE`  | `E`     | `NEW`  | `N`     |
| `LOCK`  | `L`     |        |         |

## Appendix B, Quick error reference

| Error                  | Thrown when                                                                                             |
|------------------------|---------------------------------------------------------------------------------------------------------|
| `<UNDEFINED VARIABLE>` | Bare read of a local or global with no value at that exact node                                         |
| `<DIVIDE BY ZERO>`     | `/`, `\`, or `#` with a zero divisor                                                                    |
| `<SUBSCRIPT>`          | e.g. `$ORDER` called against a bare (unsubscripted) local                                               |
| `<UNDEFINED LABEL>`    | `DO`/`GOTO` to a tag that doesn't exist in the routine's tag map                                        |
| `<NOTIMPL>`            | Hit a real M feature that Phase hasn't implemented yet, check Part II §3/§10 before assuming it's a bug |
| `<SET ON READONLY>`    | Attempted `SET` through a time-traveled (`^[...]`) global reference                                     |
| `<SYNTAX>`             | Parse-time grammar error                                                                                |

---

*Maintained alongside `Interpreter.java`/`Parser.java`. If Part II §3's
implemented-features table and the actual `execute()`/`evalIntrinsicCall()`
dispatch disagree, trust the code and file a correction here.*
