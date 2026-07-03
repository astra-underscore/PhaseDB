# The Phase Handbook

## Index
The handbook is organized as:

- **Part I**, the language core: values, variables, globals, operators,
  control flow. Read this first.
- **Part II**, calling conventions: `CALL`/`RETURN`, reference parameters,
  closures, `EVALUATE`.
- **Part III**, error handling and transactions: conditions, `HANDLE`/
  `CATCH`/`RETRY`, `TRANSACTION` blocks.
- **Part IV**, string ergonomics: interpolation, formatting, slicing,
  `FOR EACH`.
- **Part V**, namespaces.
- **Part VI**, dynamic references and macros: `REF(...)`, MACLIB.
- **Part VII**, time travel.
- **Part VIII**, graph operations.
- **Part IX**, secondary indexes.
- **Part X**, storage and concurrency internals.
- **Part XI**, intrinsic function reference.
- **Part XII**, using the REPL.
- **Part XIII**, what's explicitly not implemented yet.
- Appendices: error reference, command syntax quick reference, operator
  precedence quick reference.

---

# Part I, The Phase Language

## 1. What Phase is

Phase is a MUMPS-derived language that *is* its own database: there's no
ORM, no separate query language, no impedance mismatch between "the thing
your code manipulates" and "the thing that's persisted." A variable
prefixed with `^` **is** a database write, durable and transactional the
moment `SET` runs.

Phase keeps M's genuinely good ideas, sparse hierarchical storage as the
native data model, values as strings coerced at the point of use,
`$ORDER`-style cursor traversal over a subscript level, and a flat,
line-oriented routine structure that maps directly onto a program-counter
execution model, and discards the parts of M76 that were load-bearing
constraints of 1976 teletype hardware rather than design virtues: mandatory
terseness, left-to-right no-precedence arithmetic, and string-eval
indirection (`@`) are all gone. See `phase-language-design.md` §1 for the
full reasoning.

## 2. Values: everything is a string

Phase has exactly one data type: the string. There is no integer, float,
boolean, or date type. Numbers are strings that happen to look numeric, and
Phase performs implicit numeric coercion whenever a string is used in an
arithmetic or comparison context (`MValue.toBigDecimal`).

The coercion rule reads a **leading numeric prefix** and ignores the rest:

```
"12abc"  → coerces to 12       (leading numeric prefix, rest ignored)
"abc"    → coerces to 0        (no valid leading numeric prefix)
"  12"   → coerces to 0        (!), leading whitespace is NOT skipped
```

This is a real, documented M quirk that Phase deliberately keeps, not a
parsing shortcut.

**Truthiness** works the same way: a value coerces to a number, and nonzero
is true. `IF X` really means `IF X≠0` after coercion; a non-numeric string
like `"hello"` is falsy because it coerces to `0`.

**Arithmetic** (`+ - * / \ # **`) is `BigDecimal`-backed with 34 digits of
precision, `HALF_UP` rounding. `/`, `\` (integer division), and `#`
(modulo) by zero throw `<DIVIDE BY ZERO>` (or signal `<DIVIDE-BY-ZERO>` if
a handler is listening, see Part III).

**Equality (`=`) is not plain string equality.** Both sides are checked
against the same canonical-numeric-form rule subscripts use (§3.2 below):
if *both* operands are already in that canonical numeric form, `=` compares
numerically; otherwise it falls back to exact string comparison. This
produces real, well-known M quirks:

```
1=1        → true    (both canonical numbers)
1=1.0      → false   ("1.0" is not canonical, trailing zero after the point)
"01"="1"   → false   ("01" is not canonical, leading zero, so this is a string compare)
```

**`]]`** ("sorts after") compares using Phase's collation rule (§3.2), not
plain ASCII/lexicographic order.

## 3. Variables: locals vs. globals, and the sparse tree

Phase has exactly two kinds of variables, distinguished by a sigil:

|            | Syntax              | Lifetime                                                  | Scope                                               |
|------------|---------------------|-----------------------------------------------------------|-----------------------------------------------------|
| **Local**  | `X`, `SUM`, `%TEMP` | Dies with the process, or on `KILL`/`NEW`-scoped exit     | Process-wide by default, not per-subroutine, see §7 |
| **Global** | `^ORDERS`, `^X`     | Persistent, lives in the database, survives process death | Shared across every process with the database open  |

```
SET X=5           ; local, in-memory only
SET ^X=5          ; global, written to disk, durable, shared
```

That `^` is the entire syntactic distance between "scratch variable" and
"database write." There is no `SAVE`, no `commit()` call, no separate
persistence API, `SET` on a global *is* the write.

### 3.1 Node duality

A global (or local) is addressed by a name plus zero or more
comma-separated subscripts:

```
^ORDERS                          ; the root of the ORDERS tree
^ORDERS(1)                       ; subscripted by 1
^ORDERS(1,"PRICE")               ; two levels deep
^ORDERS(1,"LINES",3,"QTY")       ; four levels deep, no fixed depth limit
```

**A node can simultaneously hold a value AND have children.** These are not
mutually exclusive:

```
SET ^ORDERS(1)="summary text"
SET ^ORDERS(1,"PRICE")=100
```

After both writes, `^ORDERS(1)` has its own scalar value *and* a child at
`^ORDERS(1,"PRICE")`. Neither write disturbed the other. `$DATA` (§6) is
the intrinsic that reports which of the four possible states a node is in.

**Locals get the exact same duality.** `SET X=1` and `SET X(1)=2` don't
collide, a local's bare value and its subscripted values are independent
storage slots (`Environment`'s `LocalVar` stores a bare value at
`SubscriptPath.ROOT` and subscripted values at deeper paths in the same
`NavigableMap`), which is why `$DATA`, `KILL`, and `$ORDER` behave
identically whether you're operating on a local or a global, both reuse
the same underlying range-query machinery.

### 3.2 Subscript collation: numbers sort before strings, always

Phase defines a **canonical numeric form** for subscripts: no leading
zeros, no leading `+`, no trailing zeros after a decimal point, no trailing
`.`, no exponent notation. `1`, `23`, `-4`, `1.5` are canonical. `01`, `+1`,
`1.50`, `1.0`, `1E2` are **not** canonical, they're treated as plain
strings even though they look numeric.

This matters because collation order depends on it: every canonical-numeric
subscript sorts before every string subscript, and within each group,
numerics sort *numerically* (`1 < 2 < 10`, not lexicographically) while
strings sort lexicographically. `^A(1)` and `^A("1.0")` are genuinely
different, unrelated subscripts, not "the same key with different
formatting."

This is why `$ORDER` traversal (§6) walks subscripts in a
sometimes-surprising order: all canonical numbers first in numeric order,
then all strings lexicographically.

## 4. Operators and precedence

Unlike real M76 (which has no precedence at all, everything associates
strictly left to right), Phase implements a conventional precedence ladder.
This is one of the largest deliberate breaks from M76 fidelity (see design
doc §2), and it is fully implemented: `Parser.parseExpr` is precedence
climbing, not a flat left-to-right scan.

From loosest to tightest binding:

| Level        | Operators                                                                               | Associativity |
|--------------|-----------------------------------------------------------------------------------------|---------------|
| 1 (loosest)  | `&` (AND), `!` (OR)                                                                     | left          |
| 2            | `=` `<` `>` `[` (contains) `]]` (sorts-after) `?` (pattern match),`'` (e.g. `'=`, `'[`) | left          |
| 3            | `_` (string concatenation)                                                              | left          |
| 4            | `+` `-` (binary)                                                                        | left          |
| 5            | `*` `/` `\` (integer division) `#` (modulo)                                             | left          |
| 6            | `**` (exponentiation)                                                                   | **right**     |
| 7 (tightest) | unary `-` `+`, `'` (logical NOT), `@` (indirection, see Part XIII)                      | prefix        |

```
WRITE 1+2*3,!          ; 7, * binds tighter than +, unlike M76 (which gives 9)
WRITE 2**3**2,!         ; 512, ** is right-associative: 2**(3**2)
```

Slice sugar (`s[start:end]`, Part IV) binds even tighter than unary
operators, as a postfix wrap directly on a primary expression.

`&` and `!` are **not short-circuiting**, both operands are always
evaluated, exactly as in M76. Phase's expression grammar is deliberately
side-effect-free (every `Expr` node holds only literal data or child
`Expr`s), so short-circuiting has no observable payoff today; conditions
(Part III) are signaled from statements and intrinsics, not from bare
operator evaluation.

**Implementation note:** the parser's own class doc for `Expr.java` still
carries stale prose claiming "no precedence climbing here" / M76's flat
left-to-right rule. That comment predates the precedence-ladder rewrite and
does not reflect current behavior, `Parser.java`'s class doc and
`Parser.parseOr`/`parseCompare`/`parseConcat`/`parseAdditive`/
`parseMultiplicative`/`parsePower`/`parseUnary` are authoritative.

## 5. Control flow is line-oriented, not block-structured

Phase's control-flow commands don't wrap a block the way `if { }` does in
C-family languages. `IF` and `FOR` govern **the rest of the current line**,
full stop:

```
IF X>0 WRITE "positive",! WRITE "still true branch",!
```

Both `WRITE`s execute only if `X>0`, because they're on the same line as
the `IF`. `GOTO` and `DO TAG` resolve to a **line-index lookup**, not a
nested-scope lookup, routines are a flat, indexable list of lines with
labels. This is a deliberate design property, not a shortcut: it's what
lets `Interpreter` walk the routine with a simple `pcLine`/`pcStmt` program
counter instead of recursing into nested block statements, and it's what
would let a future bytecode VM consume the AST with no "un-flattening"
step. `Stmt.java`'s class doc calls this out directly: `Stmt.If` and
`Stmt.For` hold no body at all.

### 5.1 `IF` / `ELSE` and `$TEST`

```
IF cond1,cond2,...    ; comma = AND, short-circuits on the first false one
```

Every `IF` sets the special variable `$TEST` to its boolean result. On a
false `IF`, execution skips forward only as far as the next `Stmt.Else` on
the same line (not to end-of-line), specifically so `ELSE` stays reachable:

```
IF X>0 WRITE "positive",! ELSE  WRITE "not positive",!
```

`ELSE` takes no condition of its own, it checks `$TEST` from the most
recent `IF` on the line: if that `IF` was true, `ELSE` skips the rest of
the line; otherwise it runs.

### 5.2 `FOR`

All classic forms are supported, plus a Phase-specific `FOR EACH` sugar:

```
FOR                              ; infinite loop
FOR X=start                      ; runs once with X=start
FOR X=start:increment            ; assign, run, add increment, repeat forever
FOR X=start:increment:stop       ; as above, stops once X passes stop
FOR EACH var IN collection DO    ; iterate a local/global's subscript level, see Part IV §4
. WRITE var,!
```

### 5.3 `GOTO` / `DO TAG`

- Targets: a bare `TAG`, `TAG^ROUTINE`, or bare `^ROUTINE` (entry at line 0).
- Unresolvable tags throw `<UNDEFINED LABEL>`.
- A duplicate tag within one routine is a **parse-time** error.
- Cross-routine calls (`TAG^ROUTINE` where `ROUTINE` isn't the current
  one) require a `RoutineLoader` to be configured on the `Interpreter`
  (`interp.routineLoader`, `null` by default); without one, this throws
  `<UNDEFINED ROUTINE>`.
- If the current routine declared a `NAMESPACE` (Part V), an unqualified
  tag reference is tried as `namespace.tag` first, falling back to a bare
  lookup.

### 5.4 Dotted blocks

Classic M "argumentless `IF`/`FOR` followed by an indented dotted block" is
**not** part of Phase, `Stmt.java`'s own doc states this explicitly. What
*is* supported is a leading-dot convention for a bare `DO`'s implicit
block:

```
FOR EACH K IN ^LIST DO
. WRITE K,!
```

`RoutineBuilder` strips leading `.` characters off each source line and
records the count as that line's dot depth; a bare `DO`'s block runs
through every following line whose dot depth is greater than the `DO`
line's own depth. This is purely a source-layout convention resolved
before parsing, it does not create a nested-block AST node; the routine
stays a flat line list underneath.

An explicit `DO ... END DO` form also exists, used specifically for
`HANDLE`/`CATCH`/`RETRY` blocks (Part III) and `TRANSACTION` blocks (Part
III §2).

## 6. The core intrinsic functions

The full intrinsic reference is Part XI; three are worth knowing on sight
because they appear in almost every routine.

### `$DATA(ref)`, four-state existence check

```
$DATA(^X)
```

| Result | Meaning                                            |
|--------|----------------------------------------------------|
| `0`    | No value at this exact node, no children either    |
| `1`    | Has a value at this exact node, no children        |
| `10`   | No value at this exact node, but has children      |
| `11`   | Has a value at this exact node, *and* has children |

`IF $DATA(^X)>9` ("has children, regardless of its own value") is a
standard idiom worth recognizing on sight.

### `$ORDER(ref)`, walk a subscript level

Given a (possibly non-existent) starting subscript, returns the next one
that actually exists, in collation order (§3.2), without loading the whole
tree into memory:

```
SET I=""
FOR  SET I=$ORDER(^ITEM(I)) QUIT:I=""  WRITE I,":",^ITEM(I),!
```

`$ORDER` works identically over locals and globals. It is **not**
implemented for time-traveled references (Part VII).

### `$TEST`, the last `IF`/postconditional result

Covered in §5.1 above.

## 7. Locals are process-global, not per-routine

A local variable is visible to the **entire process**, every subroutine
call, every nesting level, by default. There is no automatic
per-subroutine scoping:

```
SET X=1
DO SUB
WRITE X    ; prints whatever SUB left X as; SUB saw and could modify the SAME X
```

If you want a subroutine to have its own private copy of a variable,
automatically restored on return, say so explicitly with `NEW`:

```
SUB  NEW X
     SET X=99
     QUIT
     ; X reverts to its pre-DO value here, back in the caller
```

`NEW X` stack-scopes `X` for the remainder of the current `DO`/tag-call
frame: it saves the current binding (or the fact it was undefined), clears
it, and restores the saved binding when that frame exits. Bare `NEW` (no
arguments) does this for every currently-defined local at once.

**Implementation shape.** There is exactly one `Environment` per
`Interpreter`, holding every local for the process's entire call stack as a
single flat `Map<String, LocalVar>`. `NEW` doesn't create a second scope,
it pushes a restore action onto the *current call frame's* restore list
(`Environment.newVar`/`newAll`), and `Interpreter` pops that list (in
reverse order) whenever a `DO`/tag-call frame exits. This is also how
reference parameters work (Part II §2): `Environment.alias(name,
targetName)` makes two names point at the same underlying storage,
restored on frame exit with the exact same push/pop discipline as an
ordinary `NEW`.

## 8. Postconditionals, the `:` qualifier

Nearly every command accepts a trailing `:expr` immediately after the
command word:

```
WRITE:X>0 "positive",!
QUIT:I=""
SET:DONE X=1
```

This reads as "run this command, but only if `expr` is true." The
postcondition is evaluated **before the command's own arguments**, if it's
false, the whole statement (arguments included) is skipped and execution
falls through to the next statement.

`FOR` and `LOCK` also use `:` for their own unrelated purposes (increment/
stop, timeout), a command's postcondition, if present, is always the
*first* `:` right after the command word, before any of the command's own
colon-syntax.

`NAMESPACE`, `CONDITION`, `HANDLE`, `CATCH`, and `WHEN` do **not** accept a
postcondition at all, the parser throws if a `:` follows any of these.

## 9. Commands reference

**Implementation note, no abbreviations.** Unlike classic M (where `S` for
`SET`, `W` for `WRITE`, etc. are standard), Phase's parser recognizes
**full command words only**. `Parser.java`'s `COMMANDS` table is a deliberate,
documented decision: "Phase's decision ... is a clean cutover to full words
only, no abbreviated forms accepted at all." Writing `S X=1` will not parse
as `SET`, an unrecognized leading word either matches a registered MACLIB
macro (Part VI §2) or falls through to `Stmt.Unsupported`, which throws
`<NOTIMPL>` at execution time, not a parse error, so a script never fails
to parse merely for containing something unimplemented.

| Command                              | Forms                                                                                                                                                                  |
|--------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `SET`                                | `SET t=v`; `SET t1=v1,t2=v2`; `SET t EXPECTING expr = v` (optimistic-concurrency form, Part III §2); `SET t1,t2=CALL tag(...)` (multi-value destructuring, Part II §1) |
| `KILL`                               | Bare `KILL` (kills all locals); `KILL target,target,...` (point- or subtree-kill, decided at eval time by whether the target has live descendants)                     |
| `WRITE`                              | `WRITE expr,expr,...`; items may be `!` (newline), `#` (form feed), `?N` (tab to column N)                                                                             |
| `IF` / `ELSE`                        | `IF cond1,cond2,...` (comma = AND); bare `ELSE`                                                                                                                        |
| `FOR`                                | Bare `FOR`; `FOR X=start`; `FOR X=start:inc`; `FOR X=start:inc:stop`; `FOR EACH var IN collection`                                                                     |
| `DO`                                 | Bare `DO` (dotted implicit block or explicit `END DO`); `DO TAG`; `DO TAG(args)`; `DO TAG^ROUTINE`; `DO ^ROUTINE`; `DO tag(&ref, ...)` reference args                  |
| `GOTO`                               | `GOTO TAG`; `GOTO TAG^ROUTINE`; `GOTO ^ROUTINE`                                                                                                                        |
| `QUIT`                               | Bare `QUIT`; `QUIT expr`                                                                                                                                               |
| `RETURN`                             | Bare `RETURN`; `RETURN v1,v2,...` (Part II §1)                                                                                                                         |
| `NEW`                                | Bare `NEW` (news every current local); `NEW X,Y,Z`                                                                                                                     |
| `LOCK` / `UNLOCK`                    | Bare (release/acquire everything); `LOCK ref,+ref,-ref[:timeout]` (Part X §3)                                                                                          |
| `TRANSACTION` / `END TRANSACTION`    | Part III §2                                                                                                                                                            |
| `NAMESPACE`                          | Part V                                                                                                                                                                 |
| `EDGE`                               | `EDGE FROM ^ref TO dst [WEIGHT w]`; `EDGE DELETE ^ref TO dst` (Part VIII)                                                                                              |
| `INDEX` / `REBUILD INDEX`            | `INDEX ON ^ref(*,...) AS name`; `INDEX DELETE name`; `REBUILD INDEX name` (Part IX)                                                                                    |
| `CONDITION`                          | `CONDITION <NAME>(field1, field2, ...)` (Part III §1)                                                                                                                  |
| `SIGNAL`                             | `SIGNAL <NAME>(field: expr, ...)` (Part III §1)                                                                                                                        |
| `HANDLE` / `CATCH`                   | Clause headers inside `DO...END DO` / `TRANSACTION...END TRANSACTION` (Part III)                                                                                       |
| `RETRY`                              | Bare `RETRY`; `RETRY WITH field=expr,...` (Part III §1)                                                                                                                |
| `EVALUATE` / `WHEN` / `END EVALUATE` | Part II §5                                                                                                                                                             |
| `DEFINE MACRO` / `DROP MACRO`        | Part VI §2                                                                                                                                                             |

## 10. A minimal working example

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

`NEW` stack-scopes two working locals; `FOR I=1:1:5` runs the rest of the
line five times; the `SET` on a `^`-prefixed name is a durable database
write; the `IF`/`ELSE` pair relies on `$TEST`; `QUIT` ends the routine.

---

# Part II, Calling Conventions & Structured Control

## 1. `DO` vs. `CALL`: statement-position vs. value-producing

`DO` remains statement-position, side-effects-only. `CALL` is Phase's
expression-position counterpart: it invokes a tag and yields a value.

```
TOTAL(orders, taxRate)
    NEW sum
    SET sum = orders
    RETURN sum, sum * taxRate
```

```
WRITE CALL DOUBLE(21),!            ; ordinary expression position, yields only the FIRST returned value
SET total, tax = CALL TOTAL(myOrders, 2)   ; multi-value destructuring
```

Tag definitions have named formal parameters (`TOTAL(orders, taxRate)`
above), bound positionally at the call site and auto-`NEW`ed into the
callee's own frame, they don't leak into or clobber a same-named local in
the caller.

`RETURN expr, expr, ...` is the multi-value alternative to bare `QUIT`,
only destructured at a `SET target,target = CALL ...` site
(`Stmt.CallAssign`); an ordinary expression-position `CALL` (a `WRITE`
argument, an arithmetic operand) has nowhere to put more than one value, so
it always yields just the first.

**Arity mismatch is a hard runtime error**, not silent padding or
truncation:

```
<SYNTAX> CALL returned 1 value(s), 2 target(s) expected
```

## 2. Reference parameters

```
CALL DOUBLEIT(&x)
DOUBLEIT(n)
 SET n=n*2
 QUIT
```

A `&name` argument at the call site binds the callee's formal parameter as
a true alias into the caller's own local storage (`Environment.alias`),
not a copy, writes inside the callee are visible to the caller after
return. The operand of `&` must be a bare local (not a subscripted local,
not a global); aliasing a global or an arbitrary expression makes no sense
under this mechanism and is rejected with `<SYNTAX>`.

## 3. Closures: value-snapshot only

```
SET discountFn = CLOSURE APPLYDISCOUNT() CAPTURING rate = 0.15
SET adjusted = CALL discountFn(100)
APPLYDISCOUNT(amount)
 RETURN amount*(1-rate)
```

A `CLOSURE` literal evaluates every `CAPTURING name=expr` **once, at the
point the literal itself is evaluated**, not on each later invocation,
mutating `rate` after creating `discountFn` does not change what
`discountFn` uses. The result is encoded as an ordinary opaque string
(a sentinel-prefixed value, the same general convention the interpreter
already uses for blob references), so a closure is a plain Phase value that
can be stored in a local, passed around, and invoked repeatedly via `CALL`.

Phase deliberately does **not** support true closures over shared mutable
state, `Environment`'s entire design assumes locals live only as long as
the frame that owns them, and a real closure would need captured bindings
to outlive that frame. Value-snapshot closures get the practical "pass a
configured function around" use case without touching that invariant.

## 4. Expression-position conditional

```
SET x = IF 5>3 THEN "yes" ELSE "no" END IF
```

`IF ... THEN ... ELSE ... END IF` is a genuine expression (`Expr.IfExpr`),
usable anywhere a value is expected, distinct from statement-position
`IF`, which gates subsequent statements via `$TEST` rather than producing a
value. It short-circuits: only the taken branch is evaluated.

## 5. `EVALUATE`: a generalized, COBOL-style multi-branch construct

All three of COBOL's `EVALUATE` modes are implemented.

**Switch mode**, one subject, equality-tested against each `WHEN`:

```
EVALUATE orderStatus
    WHEN "PENDING" WRITE "pending",!
    WHEN "SHIPPED" WRITE "shipped",!
    WHEN OTHER     WRITE "unknown",!
END EVALUATE
```

**Condition-chain mode**, subject is `TRUE`, each `WHEN` its own boolean
expression, tested in order. This is Phase's replacement for a long
`IF`/`ELSE IF` chain:

```
EVALUATE TRUE
    WHEN price>1000 WRITE "bulk",!
    WHEN price>100  WRITE "standard",!
    WHEN OTHER      WRITE "none",!
END EVALUATE
```

**Multi-subject tuple matching (`ALSO`)**, one test per subject:

```
EVALUATE customerType ALSO orderTotal
    WHEN "PREMIUM" ALSO ANY   WRITE "free-premium",!
    WHEN ANY       ALSO >500  WRITE "free-bigorder",!
    WHEN OTHER                WRITE "standard-shipping",!
END EVALUATE
```

`ANY` always matches; a bare comparison operator (`>500`, `'=x`) tests
directly against that position's subject. Every `WHEN` clause, in any mode,
may carry an optional `WHERE` guard, ANDed onto the match:

```
EVALUATE TRUE
    WHEN TRUE WHERE n#2=0 WRITE "even",!
    WHEN OTHER              WRITE "odd",!
END EVALUATE
```

If nothing matches and there's no `OTHER` clause, `EVALUATE` falls through
silently, matching COBOL's own permissive behavior rather than erroring.

**Implementation note, path-shape `WHEN` clauses are not implemented.**
The design document describes a fourth `WHEN` mode for destructuring a
subscript-path value by segment count and wildcard (`WHEN (_, "LINES", n)
...`). This is explicitly deferred, pending a broader decision about
whether Phase ever introduces a value kind beyond plain strings; `Stmt.
WhenTest` only has three cases today (`ValueTest`, `CompareTest`,
`AnyTest`) and reserves no fourth case yet in a way that requires no
rework once that question is answered.

---

# Part III, Error Handling & Transactions

## 1. Conditions: `CONDITION`, `SIGNAL`, `HANDLE`/`CATCH`/`RETRY`

Phase adopts a narrowed version of Common Lisp's condition system: no true
resumption, no continuations. A signal can only mean "unwind to the
nearest enclosing handler," and recovery can only mean "re-run the
enclosing block from its top." This is deliberately no more powerful than
that, it's mechanically the same jump-back machinery `FOR` already uses
for its loop, reused rather than reinvented.

```
DO
    SET ^ORDERS(id,"STATUS") EXPECTING $TX = "SHIPPED"
HANDLE <CONFLICT> AS c
    RETRY
CATCH <ANYTHING> AS e
    WRITE "unrecoverable: ", e("message"), !
END DO
```

- **`CONDITION <NAME>(field1, field2, ...)`** declares a condition's field
  list up front, for validation. This is compile-time only, a no-op at
  runtime, `RoutineBuilder` collects it into a `ConditionRegistry`.
- **`SIGNAL <NAME>(field: expr, field: expr, ...)`** raises a condition,
  walking the enclosing handler stack outward for the nearest `HANDLE` or
  `CATCH` clause naming it (or `<ANYTHING>`, a catch-all). Note the `:`
  separator between field name and value here, different from `RETRY
  WITH`'s `=` (below).
- **`HANDLE <NAME> AS binding ... `** is a retry-capable clause: if its body
  executes `RETRY`, the *entire enclosing block* re-executes from its first
  statement.
- **`CATCH <NAME> AS binding ...`** is the ordinary unwind-and-move-on
  form: its body runs once, then control falls through to whatever follows
  `END DO`.
- If a block has both a specific clause (`CATCH <OOPS>`) and a catch-all
  (`CATCH <ANYTHING>`), the specific one wins regardless of declaration
  order.
- A plain `DO...END DO` block with no `HANDLE`/`CATCH` inside it is left as
  an ordinary block, the handler machinery only activates when at least
  one such clause is present.

**Field access is `c("fieldName")`, not `c.fieldName`.** This is a
deliberate, documented deviation from the design document's dotted-access
sketch: Phase's tokenizer has no general `.`-as-operator grammar, so
condition fields are bound as ordinary subscripted locals under the `AS`
name instead, the same mechanism `Expr.LocalIndex` already provides,
spelled with parentheses. Every signaled condition also automatically gets
a synthesized `message` field (`e("message")`), a human-readable summary of
its name and fields.

**`RETRY [WITH field=expr, field=expr, ...]`** re-enters the enclosing
block from the top. `WITH` fields are evaluated *before* re-entry (while
the handler's own bound condition variable is still in scope, so
`RETRY WITH expectedTx = c("actualTx")` can reference `c`), then seeded as
ordinary locals on the next pass. `RETRY` used outside any `HANDLE` clause
is a runtime `<SYNTAX>` error.

### 1.1 Built-in conditions

**Implementation note.** `ConditionRegistry` does **not** pre-register any
built-in condition names or field lists the way the design document
describes, it only validates fields for conditions a routine explicitly
declares with `CONDITION`. Built-in signals are unconstrained as far as
the registry is concerned. The actual condition names and fields that the
interpreter signals internally are:

| Condition              | Fields                                          | Raised when                                                                                                                                                                      |
|------------------------|-------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `<CONFLICT>`           | `detail`                                        | `END TRANSACTION` commit fails an optimistic-concurrency check, or a `SET ... EXPECTING n` mismatch inside a `TRANSACTION`. The transaction is rolled back first.                |
| `<LOCK-TIMEOUT>`       | `global`, `path`, `timeoutMs`                   | A `LOCK` fails to acquire **and** at least one enclosing `HANDLE`/`CATCH` exists. With no handler present, `LOCK`'s plain boolean-return behavior is unchanged, no signal fires. |
| `<UNDEFINED>`          | `name`, `path`                                  | Reading an undefined local or global, **only when a handler is present**.                                                                                                        |
| `<DIVIDE-BY-ZERO>`     | `dividend`, `divisor`                           | `/`, `\`, `#` by zero, **only when a handler is present**; otherwise the plain `<DIVIDE BY ZERO>` error propagates.                                                              |
| `<INDEX-BUILD-FAILED>` | `indexName`, `globalName`, `reason`, `lastPath` | An index backfill/rebuild fails, or `$INDEXLOOKUP` is queried against a non-`READY` index (Part IX).                                                                             |

**Implementation note.** `<TRAVERSAL-LIMIT>` (Part VIII), despite being
conceptually a condition, is currently raised as a **plain
`MRuntimeException`**, not routed through `SIGNAL`/`Condition`, it is
**not catchable** by `HANDLE`/`CATCH` today, unlike the table above.

### 1.2 Unhandled signals

A `SIGNAL` with no matching `HANDLE`/`CATCH` anywhere in the current call
stack propagates outward and is promoted into an ordinary halting error,
exactly like an uncaught runtime exception. This is what makes the whole
mechanism strictly additive: code that never opts into `HANDLE`/`CATCH`
behaves exactly as if the condition system didn't exist.

## 2. `TRANSACTION` blocks

```
TRANSACTION
    SET ^ORDERS(id,"STATUS") EXPECTING $TX = "SHIPPED"
    SET ^ORDERS(id,"SHIPPED-AT") = $HOROLOG
HANDLE <CONFLICT> AS c
    RETRY
END TRANSACTION
```

Every `SET`/`KILL` inside the block routes through one real
`PhaseDB.Transaction` opened on entry; `END TRANSACTION` commits it. If a
condition escapes the block unhandled, the transaction is rolled back
instead. `HANDLE`/`CATCH`/`RETRY` inside a `TRANSACTION` block are exactly
the mechanism from §1, `TRANSACTION` is sugar for "a `HANDLE`-capable
block that also opens a transaction," not a second, parallel
implementation.

`SET target EXPECTING expr = value` threads `expr` into the transaction's
optimistic-concurrency check (first-writer-wins): if the target's last
writer isn't the transaction id `expr` names, the commit fails and
`<CONFLICT>` is signaled.

**Implementation note.** The design document states that nested
`TRANSACTION` blocks are forbidden ("`<SYNTAX> nested TRANSACTION not
supported`"). **This restriction is not actually enforced.** Lexical
nesting of `TRANSACTION` blocks works, and an outer `HANDLE`/`CATCH` can
catch a `<CONFLICT>` signaled by an inner, nested `TRANSACTION`:

```
TRANSACTION
    SET ^A=1
    TRANSACTION
        SET ^B=2
    END TRANSACTION
    SET ^C=3
END TRANSACTION
```

This should not be relied upon as a stable, intentional feature, treat it
as an accident of how nested `END TRANSACTION` matching happens to be
implemented, rather than a documented guarantee about savepoint semantics.
`PhaseDB.Transaction` itself still has no notion of savepoints; a
"nested" transaction is not a savepoint, it's simply two sequential
transaction frames whose bodies happen to be lexically nested.

## 3. Standard runtime errors

For anything not caught by a condition handler, Phase falls back to plain
Java-exception-shaped errors, a 76-baseline behavior kept as the default.
The `<TAG>` bracket is a cosmetic/diagnostic convention; nothing pattern-
matches on it programmatically except the condition system described
above. See Appendix A for the full table.

---

# Part IV, String Ergonomics

## 1. String literals

Only M-style quote-doubling escaping is supported: `""` inside a
double-quoted literal is an escaped literal `"`. There is no backslash
escape convention.

```
WRITE "she said ""hi""",!
```

## 2. Interpolation

```
SET X=5
WRITE "X is {X}",!        ; -> X is 5
```

`{expr}` embeds an arbitrary expression's value directly in a string
literal. This is front-end sugar only: the tokenizer recognizes `{...}`
runs inside a string and the parser lowers the whole literal into the same
`_` (concatenation) chain you'd get from writing it by hand, no
interpreter or value-model change is involved. A doubled brace, `{{` or
`}}`, produces a literal `{` or `}`.

### 2.1 Value formatting inside interpolation

```
SET total=1234.5
WRITE "Total: {total:9(6)V99}",!     ; -> Total: 001234.50
WRITE "Order {id:9(8)}",!            ; -> Order 00000042
```

An optional `:mask` immediately after the interpolated expression routes
the value through `PicFormat` (a COBOL-style PICTURE formatter) before
splicing it in. Mask grammar:

| Symbol        | Meaning                                                                     |
|---------------|-----------------------------------------------------------------------------|
| `9`           | one digit position                                                          |
| `X`           | one text/character position (any mask containing `X` is text mode)          |
| `V`           | assumed decimal point (printed as a literal `.`)                            |
| `(n)`         | repeats the preceding `9`/`X`/`V` code `n` times, e.g. `9(6)` = six digits  |
| anything else | a literal character, copied through verbatim (e.g. the `-` in `9(4)-99-99`) |

```
PicFormat.format("9(8)", "42")            → "00000042"
PicFormat.format("9(4)-99-99", "20240115") → "2024-01-15"
PicFormat.format("9(6)V99", "1234.56")     → "001234.56"
PicFormat.format("X(5)", "AB")             → "AB   "
```

A value that doesn't fit the mask renders as all `#` for the mask's full
width, rather than truncating silently.

This composes with slice sugar for free: `{name[1:5]:X(5)}` slices then
formats in one expression.

## 3. Slice sugar

```
SET X="HELLO"
WRITE X[2:4],!         ; -> ELL
```

`s[start:end]` lowers directly to `$EXTRACT(s, start, end)`. A single-index
form `s[i]` (no colon) is `$EXTRACT(s, i, i)`. This is disambiguated from
M's `[` "contains" binary operator by adjacency: no space before `[` is
always parsed as slicing; with a space, it's only slicing if a `:` appears
before the closing `]`.

## 4. `FOR EACH ... IN`

```
SET ^LIST(1)="A", ^LIST(2)="B"
FOR EACH K IN ^LIST DO
. WRITE K,!
```

Pure parser sugar, lowering at parse time into exactly the classic
`$ORDER` idiom:

```
SET K = ""
FOR
SET K = $ORDER(^LIST(K))
QUIT:K=""
```

Works against a plain local, a subscripted local, or a global reference as
the collection.

---

# Part V, Namespaces

```
NAMESPACE Billing.Invoices

TOTAL(orders, taxRate)
    ...
```

A `NAMESPACE X.Y` declaration is a compile-time-only directive (a no-op at
runtime) that prefixes every tag subsequently defined in the same routine:
`TOTAL` above is registered in the routine's tag map as
`Billing.Invoices.TOTAL`.

**Unqualified calls inside the same namespace resolve automatically.** A
bare `DO TOTAL` or `GOTO TOTAL` from within a routine that declared
`NAMESPACE Billing.Invoices` first tries `Billing.Invoices.TOTAL`, then
falls back to a bare `TOTAL` lookup if that doesn't exist.

**Implementation note.** The design document's example of an *explicit*,
qualified cross-namespace call,

```
CALL Billing.Invoices.TOTAL(orders, 0.19)
```

— **does not actually parse.** The tokenizer has no dot-in-name support
outside `NAMESPACE`'s own hand-rolled parsing of its declaration line;
`DO`/`GOTO`/`CALL`'s tag-reference grammar reads a single `NAME` token, so
a literal `.` immediately after `Billing` is an unrecognized character.
Today, the *only* way a namespace-qualified tag gets resolved is the
automatic same-namespace fallback described above, there is no syntax to
explicitly target a tag in a namespace other than the caller's own.

**Global names may contain dots, purely cosmetically.**
`^Billing.Invoices.ORDERS` is a legal global name (`PhaseDB`'s
`GLOBAL_PAT` accepts `.` and `_` as interior characters), but this carries
**no semantic weight whatsoever**, `^Billing.Invoices.ORDERS` and
`^BillingInvoicesOrders` are equally flat as far as storage is concerned.
`NAMESPACE` does **not** implicitly prefix global references; a bare
`^ORDERS` inside a `NAMESPACE Billing.Invoices` block stays `^ORDERS`. This
asymmetry is deliberate: routine/tag organization is a call-graph concern,
while global names are data identity, and data identity should never
depend on which `NAMESPACE` block happens to lexically surround a
reference to it.

---

# Part VI, Dynamic References & Macros

## 1. `REF(...)`: dynamic reference construction

Subscripts are already ordinary expressions evaluated at the point of use
— `SET ^ORDERS(id, fieldName) = value` already works with no special
syntax, since `fieldName` is just a runtime value plugged into an
already-parsed shape. What Phase's `@` indirection would additionally have
given you, the **global or local name itself** being dynamic, is covered
instead by `REF(...)`, with no string re-evaluation involved:

```
SET gname = "^ORDERS"
SET REF(gname, "1", "STATUS") = "SHIPPED"
WRITE ^ORDERS("1","STATUS"),!          ; -> SHIPPED
WRITE REF(gname, "1", "STATUS"),!      ; -> SHIPPED (read position, too)

SET lname = "ITEM"
SET REF(lname, "3") = "widget"
WRITE ITEM(3),!                        ; -> widget

KILL REF(gname, "1", "STATUS")         ; works for KILL as well
```

The interpreter evaluates `name` and every subscript, then decides local
vs. global from the evaluated `name` string itself: a leading `^` (stripped)
means it resolves as a global; otherwise it resolves as a local, exactly
the same dispatch the rest of the language already uses. `name` can be any
expression, not just a bare local, e.g. `REF(prefix_suffix, ...)` where
`prefix_suffix` concatenates two locals into a global name at runtime.

`REF(...)` works uniformly in `SET`, `KILL`, and ordinary read position.

## 2. MACLIB: runtime-mutable, data-stored macros

```
DEFINE MACRO MAX BETWEEN &A AND &B AS "IF &A>&B THEN &A ELSE &B END IF"
...
SET result = MAX BETWEEN 3 AND 7
WRITE result,!                          ; -> 7
DROP MACRO "MAX BETWEEN &A AND &B"
```

- A macro's **pattern** must start with a literal keyword (not a `&param`),
  and `&NAME` tokens inside it mark parameter slots.
- A macro's **body is an ordinary Phase expression**, not a separate
  formula language, `DEFINE MACRO`'s body string is tokenized and parsed
  exactly like any other expression, with `&A`/`&B` resolving as ordinary
  (specially-named) local references bound fresh on each invocation.
- **Dispatch happens at both statement and expression position**, using
  the same leading-keyword lookup: `SET result = MAX BETWEEN 3 AND 7` uses
  it in expression position (yielding a value); a macro invoked at
  statement position runs its body and discards the result. Same-lead-word
  overloads (different arity/pattern shape) are tried longest-pattern-first.
- Arguments can be arbitrary expressions, not just literals:
  `MAX BETWEEN x+1 AND y*2` evaluates both operands before invoking the
  macro.
- `^MACLIB` is a **reserved global**, `SET ^MACLIB(...)`/`KILL ^MACLIB(...)`
  directly are rejected with `<RESERVED GLOBAL>`; the only way to write it
  is through `DEFINE MACRO`/`DROP MACRO`, which write `^MACLIB(patternText,
  "BODY")` and keep the in-memory macro registry in sync in the same
  operation. A defined macro persists across interpreter restarts over the
  same database, since it's ordinary durable data underneath.

**Implementation note, a required two-pass workflow.** A macro must be
`DEFINE`d in a separate parse/execution pass from any line that calls it.
`RoutineBuilder.build` parses an entire routine up front, so a macro
defined earlier in the *same* multi-line source won't yet be registered for
a later line in that same parse pass. This works incrementally in the REPL
(one line submitted and executed at a time) but not inside one big
multi-line script that both defines and calls a macro.

**Implementation note, narrower than the design document describes.**
Only `^MACLIB(pattern, "BODY")` is ever written; there is no
`^MACLIB(id, "DESC")` field and no `LIST MACLIB HISTORY` command. The
macro registry is also not the `txId`-keyed, self-invalidating cache the
design document describes, it's a plain in-memory registry, loaded once
from `^MACLIB` at interpreter startup and kept in sync afterward only by
`DEFINE MACRO`/`DROP MACRO` calling directly into it. There is no
per-transaction staleness check.

---

# Part VII, Time Travel

Time travel is Phase's flagship extension beyond baseline M, reading a
global as it existed at a past transaction or timestamp.

## 1. Syntax

```
^[50]ORDERS(id)                          ; as of transaction 50
^["2024-01-01 00:00:00"]ORDERS(id)       ; as of this date/time
^[TX]ORDERS(id)                          ; bracket contents are a full Phase expression
```

The bracket sits directly after the global's `^` sigil, with **zero-width
adjacency** required (`^[` with nothing between them), otherwise a
following `[` is parsed as the ordinary "contains" operator instead. The
bracket expression's runtime type decides dispatch: a value that parses as
a plain number is treated as a **transaction id**; otherwise it's parsed as
an ISO-8601 date/time and treated as a **timestamp cutoff**. Anything that
is neither throws `<SYNTAX>`.

```
SET ^ORDERS(1)="first"
SET ^ORDERS(1)="second"
NEW TX SET TX=1
WRITE "as of tx1: ", ^[TX]ORDERS(1), !     ; -> first
WRITE "live: ", ^ORDERS(1), !               ; -> second
```

`$TX` (a Phase-specific intrinsic, not standard M) returns the current/
last-committed transaction id, exactly the value the `[tx]` bracket form
expects, making time travel usable and testable from Phase code without
reaching into storage internals.

## 2. Rules to know

- **Read-only.** `SET ^[50]ORDERS(id)=...` throws `<SET ON READONLY>`,
  there is no "rewrite history" semantic.
- **No new "undefined" concept.** A time-traveled read of something that
  didn't exist yet at that point behaves exactly like reading an undefined
  live reference: `$DATA` reports `0` (or `10` if descendants existed by
  then), a bare read throws `<UNDEFINED VARIABLE>`.
- **No block-scoping for repeated snapshots**, bind the marker to a local
  instead, as in the `TX` example above, rather than expecting a scoping
  construct that doesn't exist.
- **`$ORDER` through a time-traveled reference is not implemented.** It
  throws `<NOTIMPL> time-traveled $ORDER is not yet implemented`. `$DATA`
  and plain reads through time travel work; iteration over a historical
  subscript level does not, yet.

---

# Part VIII, Graph Operations: `EDGE`, `PATH`, `SHORTEST`

A graph edge is not a new storage primitive, it's an ordinary global
write, using the same node-duality machinery as everything else:

```
EDGE FROM ^GRAPH("supplyChain","A") TO "B" WEIGHT 4.2
EDGE DELETE ^GRAPH("supplyChain","A") TO "B"

SET route    = PATH FROM ^GRAPH("supplyChain","A") TO "D"
SET shortest = SHORTEST FROM ^GRAPH("supplyChain","A") TO "D" LIMIT 500
```

`EDGE FROM`/`EDGE DELETE` take a real `^GRAPH(...)` global reference, with
the source vertex as the reference's final subscript, an edge to `dst`
with weight `w` is stored as `^GRAPH(graphName, src, "EDGES", dst) = w`
(default weight `"1"` if `WEIGHT` is omitted). Because this is an ordinary
global reference, it composes with time travel (`EDGE FROM ^[tx]GRAPH(...)
...`) with no extra work.

`PATH FROM ... TO ...` and `SHORTEST FROM ... TO ...` are
**expression-position** constructs (usable in `SET`, not statement
position), evaluating to a comma-joined vertex-list string from source to
destination, inclusive. An empty string means no path was found, no new
sentinel value is introduced.

- **`PATH`** runs unweighted BFS, first path found is definitionally
  fewest-hops; edge weight is not consulted at all.
- **`SHORTEST`** runs Dijkstra, reading each edge's weight via the same
  numeric-coercion rule as everywhere else (a malformed or missing weight
  coerces to zero rather than erroring).

Both read directly against live storage (or the active `TRANSACTION`, if
invoked inside one) at whatever tx/timestamp the graph reference's `asOf`
resolves to, neither copies the graph into memory first, so `AS OF`
composes correctly with graph traversal.

`LIMIT n` caps the number of nodes visited (default `500` if omitted),
guarding against a runaway or cyclic traversal hanging the interpreter
indefinitely, since traversal runs synchronously with no cancellation
mechanism.

**Implementation note.** Exceeding `LIMIT` throws `<TRAVERSAL-LIMIT>` as a
**plain runtime error**, not a `SIGNAL`ed condition, unlike
`<INDEX-BUILD-FAILED>` (Part IX), it is **not currently catchable** by
`HANDLE`/`CATCH`, despite the design document describing it as one more
condition type alongside `<CONFLICT>` and friends.

---

# Part IX, Secondary Indexes

```
INDEX ON ^ORDERS(*,"STATUS") AS statusIdx
INDEX DELETE statusIdx
REBUILD INDEX statusIdx

SET shippedIds = $INDEXLOOKUP("statusIdx", "SHIPPED")
```

`INDEX ON` takes a real global reference with exactly one `*` marking the
subscript position being indexed, so the indexed shape stays visible and
checkable at the declaration site rather than as a bare integer position.
Declaring an index against a global that already has data **immediately
backfills it**, there's no separate "declare, then populate" step.

## 1. What changes about an ordinary `SET`

This is the one feature in the language that changes the behavior of an
*ordinary* write rather than adding new syntax alongside it: once
`^ORDERS(*,"STATUS")` is indexed, a plain `SET ^ORDERS(id,"STATUS")=
"SHIPPED"`, with no special syntax at the call site, also writes into the
index behind the scenes, atomically with the primary write (staged as a
second change in the same underlying commit). A bare `SET`/`KILL` against
an indexed global becomes implicitly transactional as a result, even
outside any explicit `TRANSACTION` block.

## 2. Metadata and backfill

Index state lives in ordinary reserved globals, not just in memory (so it
survives a crash mid-build):

```
^_IDXMETA(indexName, "STATUS")    = "BUILDING" | "READY"
^_IDXMETA(indexName, "LAST-PATH") = <encoded path of the last backfilled entry>
^_IDX_<indexName>(value, primaryKey...) = ""
```

Backfill is **chunked** (2,000 entries per commit, not one giant
transaction), persisting `LAST-PATH` after every batch. `REBUILD INDEX`
resumes from the persisted `LAST-PATH` rather than necessarily rescanning
from the root, safe rather than merely convenient, because re-writing the
same index entry is idempotent.

**Implementation note.** The design document describes a third status,
`CORRUPT`, assigned automatically to any index found still `BUILDING` on
database open (implying a crash interrupted its backfill). **This status
is never actually assigned anywhere in the code.** An index that crashes
mid-backfill simply stays `BUILDING` after restart; it is not promoted to
`CORRUPT`. Treat "an index stuck at `BUILDING` after an unclean shutdown"
as something to detect and `REBUILD INDEX` manually, not something Phase
currently flags for you automatically.

## 3. Querying: `$INDEXLOOKUP`

```
SET shippedIds = $INDEXLOOKUP("statusIdx", "SHIPPED")
```

Returns a comma-separated list of matching primary keys. Looking up an
undeclared index name throws `<INDEX>`. Querying an index that isn't
`READY` (still `BUILDING`, or theoretically `CORRUPT`) signals
`<INDEX-BUILD-FAILED>` (fields `indexName`, `globalName`, `reason`,
`lastPath`) rather than silently answering from an incomplete index, this
one *is* routed through the real, catchable condition mechanism (Part III).

---

# Part X, Storage & Concurrency Internals

## 1. Architecture, in one pass

```
source text
    │
    ▼
Tokenizer.tokenize(line)         one logical line → List<Token>
    │
    ▼
Parser.parseLine(tokens, ...)    tokens → Stmt.Line (AST)
    │
    ▼
RoutineBuilder.build(name, src)  splits multi-line source, strips dot-block
                                  markers, builds the tag→line-index map,
                                  resolves HANDLE/CATCH/EVALUATE marker
                                  lines into their final node shapes,
                                  produces one Stmt.Routine
    │
    ▼
Interpreter.run(routine)         tree-walks the flat line list against one
                                  Environment (locals) and one PhaseDB
                                  handle (globals), via a pcLine/pcStmt
                                  program counter
```

The AST is a deliberately flat `List<Line>`, not a nested-block tree,
`IF`/`FOR` hold no body at all, and `GOTO`/`DO TAG` resolve to line
indices. This is what lets a future bytecode VM consume the AST directly,
without an "un-flattening" pass first.

## 2. Storage, WAL, and transactions

- **Values are stored as plain strings, no codec**, the storage layer
  doesn't do type-aware encoding; `MValue` handles all numeric
  interpretation entirely at the point of use, never at rest.
- **Every write goes through a write-ahead log**, with periodic checkpoint
  snapshots holding only the *latest* revision per path; full history
  lives in WAL commit entries. This is what makes time travel possible at
  all, a historical read walks the revision chain rather than using a
  separate storage mechanism.
- **`PhaseDB.Transaction`** provides real multi-change atomicity:
  `set`/`pointKill`/`killSubtree` stage changes; `commit()` validates every
  staged `expectedTx` against the live value (first-writer-wins optimistic
  concurrency) and, if anything doesn't match, raises a write-conflict
  error rather than committing partially. `rollback()`/an unclosed
  `Transaction`'s auto-close discard staged changes without writing
  anything.

## 3. Locking: advisory, non-recursive, and a known race

`LockTable` implements `LOCK`/`UNLOCK` in a way that does **less** than
you'd instinctively expect from "locking" in a database with real row/
table locks:

- **Advisory.** Holding a lock has *zero* effect on `get`/`set`/
  `pointKill`/`killSubtree`, those proceed regardless of who holds what.
  `LOCK` is purely a cooperative signal between processes that choose to
  check it.
- **Non-recursive / path-granular.** Locking `^ORDERS(id)` does not lock,
  block, or even notice `^ORDERS(id,"PRICE")`, these are independent
  keys. This is a deliberate consequence of path-granular storage, one of
  the actual motivations for that storage model, not an accident of it.
- **Reentrant per owner-thread.** A second `acquire` by the same thread on
  the same path increments a depth counter rather than deadlocking against
  itself.

**Known, accepted race:** `killSubtree` never consults the lock table at
all. A concurrent holder of a fine-grained descendant lock can have their
write silently erased by an unrelated subtree kill, or vice versa. This is
intentional, a faithful reproduction of how real production MUMPS systems
behave, and documented as accepted behavior, not a bug to patch casually.

---

# Part XI, Intrinsic Function Reference

## Intrinsic variables (no parentheses)

| Name | Behavior |
|---|---|
| `$TEST` | The boolean result of the most recent `IF`/postconditional test. |
| `$HOROLOG` | `"days-since-1840-12-31,seconds-since-midnight"`, current local time. |
| `$JOB` | The owning Java thread's id, as a string. |
| `$TX` | **Phase extension.** The current/last-committed transaction id, exactly the value a `[tx]` time-travel bracket expects. |

Any other bare `$NAME` throws `<UNDEFINED VARIABLE> $NAME is not
implemented`.

## Function-call intrinsics

| Function                         | Signature                  | Behavior                                                                                                                                    |
|----------------------------------|----------------------------|---------------------------------------------------------------------------------------------------------------------------------------------|
| `$DATA(ref)`                     | 1 arg                      | Four-state existence check (Part I §6).                                                                                                     |
| `$ORDER(ref)`                    | 1 arg, must be subscripted | Next sibling subscript in collation order, or `""`. Time-traveled refs: `<NOTIMPL>`.                                                        |
| `$GET(ref[,default])`            | 1–2 args                   | Safe read, never throws on undefined; returns `default` (or `""`) instead. Works for locals, subscripted locals, and time-traveled globals. |
| `$LENGTH(str)`                   | 1 arg                      | Plain string length, no delimiter form.                                                                                                     |
| `$EXTRACT(str[,start[,end]])`    | 1–3 args                   | 1-indexed, inclusive substring. `start` defaults to 1, `end` defaults to `start`.                                                           |
| `$PIECE(str,delim[,which])`      | 2–3 args                   | Splits on a literal delimiter; `which` defaults to 1 (1-indexed).                                                                           |
| `$INDEXLOOKUP(indexName, value)` | 2 args                     | **Phase extension.** Comma-separated list of primary keys under a declared secondary index (Part IX).                                       |
| `$FMT(mask, value)`              | 2 args                     | **Phase extension.** PICTURE-style formatting (Part IV §2.1), the non-interpolated form of the same mechanism `{expr:mask}` sugars over.    |

**Explicitly stubbed** (recognized, throw `<NOTIMPL>`): `$TEXT`,
`$TRANSLATE`, `$JUSTIFY`, `$SELECT`.

**Never mentioned at all** (no stub, falls to `<UNDEFINED FUNCTION>`):
`$FIND`, `$CHAR`, `$ASCII`, `$RANDOM`, `$STACK`, `$VIEW`, `$QUERY`,
`$ZDATE`, and other later-dialect intrinsics.

`$$` extrinsic functions are rejected outright at parse time with a
dedicated message, they're explicitly out of scope for the 76 baseline,
not merely unimplemented.

---

# Part XII, Using the REPL

`Repl.java` is a direct-mode terminal front end, built on JLine so it feels
like a real language toplevel (line editing, persistent history, tab
completion) rather than a bare line-at-a-time loop: one `Interpreter`/
`Environment`/`PhaseDB` instance persists for the whole session, so locals
set on one line are still visible on the next.

```
mvn -f PhaseDB/pom.xml compile
java -cp PhaseDB/target/classes com.phase.Repl /tmp/phase.db [script ...]
```

(`Main.java` is currently just a placeholder, `Repl` is the actual entry
point, and there's no `exec-maven-plugin` wiring in `pom.xml` for it yet,
so invoke it directly against the compiled classes as shown. A db path
defaults to `/tmp/phasem.db` if omitted; any further arguments are Phase
source files run with `.load` before the first prompt.)

```
phase# SET X=5 WRITE X,!
5
phase# SET ^ORDERS(1,"PRICE")=100
phase# WRITE $DATA(^ORDERS(1)),!
10
phase# ^ORDERS(1,"PRICE")
- : 100
```

- **Tags need column 0**, exactly like real M routine source: a line
  starting immediately at column 0 defines a tag; anything else is run as
  an ordinary statement. Forgetting this and typing an unrecognized bare
  word at column 0 makes the parser treat it as a tag attempt instead.
- **Bare expressions are evaluated and echoed automatically**, utop-style.
  A line that ISN'T a recognized statement, but that stands entirely on
  its own as one complete Phase expression, has its value printed with a
  `- : ` prefix instead of showing a `<NOTIMPL>`/`<SYNTAX>` error — see
  `^ORDERS(1,"PRICE")` above, no `WRITE` needed. This never shadows a real
  command: the ordinary statement pipeline always runs first, so `QUIT`,
  `NEW`, a tag definition, a registered MACLIB macro, etc. all behave
  exactly as documented everywhere else in this handbook.
- **Multi-line block constructs auto-continue.** A bare `DO`, `TRANSACTION`,
  or `EVALUATE` keeps prompting (`     > `) for more input until its
  matching `END DO`/`END TRANSACTION`/`END EVALUATE` is typed:
  ```
  phase# TRANSACTION
       > SET ^A=1
       > SET ^B=2
       > END TRANSACTION
  phase#
  ```
  A bare `DO` (or `FOR EACH ... DO`) immediately followed by a `.`-prefixed
  line switches to the classic dotted-block style instead (no `END DO`
  expected); continuation ends the moment a non-dot line is entered, which
  in practice means pressing Enter once more on an empty line once the
  dotted body is finished. An unterminated string literal or an unbalanced
  `(`/`[` also keeps prompting, independent of the above. A trailing `\`
  is still always available to force one more line of input manually, for
  anything these heuristics don't cover.
- `.quit`/`.exit` close the database cleanly and exit; `.help` lists every
  dot command; `.vars` lists every currently-defined local and its bare
  value; `.globals [prefix]` lists top-level global names; `.tags` lists
  tags defined so far in the session; `.macros` lists registered MACLIB
  macros; `.reset` clears locals and the session's routine source (leaving
  the database itself untouched); `.load <path>` runs a Phase source file
  into the session as one chunk; `.time [on|off]` toggles printing elapsed
  time after each submitted chunk; `.history [n]` shows recent input;
  `.clear` clears the screen.
- A parse error (bad syntax, and not also a standalone expression) is
  **not** committed into the session's running source, so a typo doesn't
  permanently block every later line. A runtime error on an otherwise-valid
  statement **is** committed, the line was valid, it just failed at
  execution, same as a real M routine line that errors but still exists in
  the routine afterward.
- Ctrl-C aborts the current (possibly multi-line) input without exiting;
  Ctrl-D exits, same as most REPLs/shells.

---

# Part XIII, What's explicitly not implemented (yet)

Called out here so nobody spends an afternoon "fixing" something that's
actually a known, deliberate gap:

- **The `?` pattern-match operator.** Parsed, but `MValue.matchesPattern`
  unconditionally throws `<NOTIMPL>`, no repeat-count/alternation/literal
  pattern grammar has been built.
- **`@` indirection.** Tokenized and parsed (`Expr.Indirect`) so
  surrounding syntax doesn't choke on it, but evaluating it throws
  `<NOTIMPL>`. It is not coming back in its classic string-eval form,
  `REF(...)` (Part VI §1) and MACLIB (Part VI §2) are its intended,
  narrower replacements.
- **Time-traveled `$ORDER`.** Reading and `$DATA` through a `[asOf]`
  reference work; iterating a historical subscript level does not (Part
  VII §2).
- **Path-shape `EVALUATE` clauses.** Deferred pending a decision on
  whether Phase ever introduces a value kind beyond plain strings (Part II
  §5).
- **List/array literals.** Not resolved at all; same underlying blocker as
  path-shape `EVALUATE` clauses.
- **True lexical closures over shared mutable state.** Only value-snapshot
  closures exist (Part II §3), by deliberate design.
- **True resumption/continuations** in the condition system. Only
  retry-the-block exists (Part III §1).
- **Explicit cross-namespace qualified calls** (`CALL Other.Namespace.TAG
  (...)`). The grammar for this does not exist; only same-namespace
  automatic fallback resolution works (Part V).
- **`<TRAVERSAL-LIMIT>` and `<CONFLICT>` as fully structured conditions.**
  `<TRAVERSAL-LIMIT>` isn't routed through the catchable condition
  mechanism at all yet; `<CONFLICT>`'s fields are a single best-effort
  `detail` string rather than the structured `global`/`path`/`expectedTx`/
  `actualTx` fields described in the design document.
- **Index `CORRUPT` status.** Never assigned; a crash mid-backfill leaves
  an index at `BUILDING` indefinitely rather than being auto-detected.
- **MACLIB's `txId`-keyed cache invalidation, `^MACLIB(id,"DESC")`, and
  `LIST MACLIB HISTORY`.** None of these exist; the macro registry is a
  plain in-memory table synced only by `DEFINE MACRO`/`DROP MACRO`
  themselves (Part VI §2).
- **`TRANSACTION` nesting restrictions.** The design document says nesting
  is forbidden; the parser does not actually enforce this (Part III §2).

---

# Appendix A, Error reference

| Tag                    | Thrown when                                                                                                                                                                                                                                                                                                                       |
|------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `<UNDEFINED VARIABLE>` | Bare read of a local or global with no value at that exact node (and no handler is catching `<UNDEFINED>`).                                                                                                                                                                                                                       |
| `<UNDEFINED LABEL>`    | `DO`/`GOTO` to a tag not in the routine's tag map.                                                                                                                                                                                                                                                                                |
| `<UNDEFINED FUNCTION>` | Calling an unrecognized `$FUNCTION(...)`.                                                                                                                                                                                                                                                                                         |
| `<DIVIDE BY ZERO>`     | `/`, `\`, `#` with a zero divisor (and no handler is catching `<DIVIDE-BY-ZERO>`).                                                                                                                                                                                                                                                |
| `<SUBSCRIPT>`          | e.g. `$ORDER` called against a bare, unsubscripted local.                                                                                                                                                                                                                                                                         |
| `<SYNTAX>`             | Parse-time grammar errors, and a wide range of runtime shape errors: wrong arg count for an intrinsic, invalid `SET`/`KILL` targets, `CALL`/`&ref` misuse, `EVALUATE`/`WHEN` arity mismatch, macro arg-count mismatch, `RETRY` outside a `HANDLE` clause, an undeclared `SIGNAL` field, an unparseable time-travel bracket value. |
| `<SET ON READONLY>`    | `SET` targeting a time-traveled (`^[...]`) global reference.                                                                                                                                                                                                                                                                      |
| `<RESERVED GLOBAL>`    | `SET`/`KILL` directly on `^MACLIB`.                                                                                                                                                                                                                                                                                               |
| `<INDEX>`              | `$INDEXLOOKUP`/`REBUILD INDEX` referencing an undeclared index name.                                                                                                                                                                                                                                                              |
| `<TRAVERSAL-LIMIT>`    | A graph traversal (`PATH`/`SHORTEST`) exceeds its `LIMIT`. Not currently catchable via `HANDLE`/`CATCH`.                                                                                                                                                                                                                          |
| `<NOTIMPL>`            | An unsupported statement, `@` indirection, time-traveled `$ORDER`, the `?` pattern operator, or one of the explicitly stubbed intrinsics. Check Part XIII before assuming it's a bug.                                                                                                                                             |
| `<INTERNAL>`           | Defensive "shouldn't happen" branches, an unknown AST node, a malformed operator enum, `RETRY`/`HANDLE`/`CATCH` reached with no enclosing frame. Worth reporting if you see one.                                                                                                                                                  |
| `<IO ERROR>`           | An `IOException` surfacing from the storage layer during a write/index/macro operation.                                                                                                                                                                                                                                           |

Catchable **conditions** (`<CONFLICT>`, `<LOCK-TIMEOUT>`, `<UNDEFINED>`,
`<DIVIDE-BY-ZERO>`, `<INDEX-BUILD-FAILED>`) are a separate, structured
mechanism layered on top of several of these, see Part III §1.

---

# Appendix B, Operator precedence quick reference

Loosest to tightest:

```
&  !                          logical AND / OR (not short-circuiting)
=  <  >  [  ]]  ?  ('-negatable)   comparison / contains / sorts-after / pattern-match
_                              string concatenation
+  -                           additive
*  /  \  #                     multiplicative / integer-divide / modulo
**                             exponentiation (right-associative)
-  +  '  @                     unary prefix (highest)
```

`s[start:end]` slice sugar binds tighter than all of the above, as a
postfix wrap directly on a primary expression.
