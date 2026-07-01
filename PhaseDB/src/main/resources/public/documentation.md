# Phase DB — Reference Manual

Version 1.0. Phase is a MultiValue Pick-style database implemented in Java. It stores all data in a single binary file using an append-only WAL (Write-Ahead Log) engine, a Content-Addressable Store (CAS) for binary blobs, and a copy-on-write transaction model.

---

## 1. MultiValue Data Model

Phase uses the Pick hierarchical data model. There are no flat tables — data is stored in **Files** containing **Items**.

### Hierarchy

Each **Item** is identified by a unique **Item ID** and stores a sequence of **Attributes**. Within an attribute you can store multiple **Values** (VM-separated list), and within each value multiple **Sub-Values** (SVM-separated list). Sub-values can only exist inside a value, not directly under an attribute.

```
Item ID: "C101"
 └── Attribute 1: "John Doe"
 └── Attribute 2: ["Chicago", "Naperville"]          ← multi-value
 └── Attribute 3: [["555-1234", "x12"], "555-9876"]  ← value with sub-values
```

### Case Rules

**File names and Item IDs are case-insensitive** — normalised to uppercase on write and returned in uppercase. `customers`, `CUSTOMERS`, and `Customers` all refer to the same file.

**Stored record values are case-preserving** — `"Chicago"` and `"CHICAGO"` are distinct values.

### Separator Bytes

| Name                 | Code | Hex    | Separates                  |
|----------------------|------|--------|----------------------------|
| Attribute Mark (AM)  | 254  | `0xFE` | Attributes within an item  |
| Value Mark (VM)      | 253  | `0xFD` | Values within an attribute |
| Sub-Value Mark (SVM) | 252  | `0xFC` | Sub-values within a value  |

These bytes must not appear in stored values. The query language and CLI use human-readable delimiters instead (`|`, `,`, `;`).

---

## 2. Storage Engine

All data lives in a single binary file (default: `phase.db`).

### File Layout

```
Bytes  0–7    Magic: "PHASEDB\x03"
Bytes  8–15   Checkpoint pointer: 64-bit big-endian offset of the most recent checkpoint entry
Byte   16+    Data area (append-only: typed log entries)
```

The file is append-only. Old bytes are never overwritten. On open, Phase reads the checkpoint pointer, loads the checkpoint, then replays any WAL commit entries written after it.

**Format versions:**
`\x01` — original Clojure EDN format (not readable by this version).
`\x02` — Java v2 JSON chain-based format (not readable; migrate with the v2→v3 tool).
`\x03` — current WAL format described here.

### Log Entry Types

Every record written to the data area is prefixed with a 1-byte type tag:

| Tag    | Name        | Contents                                                               |
|--------|-------------|------------------------------------------------------------------------|
| `0x01` | DATA        | Raw Pick-encoded record bytes (payload of a future WAL commit)         |
| `0x02` | WAL\_COMMIT | JSON: one atomic transaction referencing its DATA entries              |
| `0x03` | CHECKPOINT  | JSON: complete database snapshot (latest revision per item, CAS index) |

### WAL Commit

A WAL\_COMMIT entry is a JSON object:

```json
{
  "tx": 42,
  "ts": "2025-06-01T12:00:00Z",
  "changes": [
    { "file": "ORDERS", "id": "ORD-1", "dataOffset": 1024, "dataLength": 128 },
    { "file": "CUSTOMERS", "id": "CUST-9", "deleted": true }
  ]
}
```

DATA entries are always written before the WAL\_COMMIT that references them. On open, any WAL\_COMMIT whose referenced data falls outside the file length is discarded as a torn write — crash safety without a separate journal file.

### Checkpoint

A CHECKPOINT entry is a JSON snapshot of:

- `files` — latest `Revision` per `(file, id)`, including tombstones
- `cas` — `sha256 → {offset, length}`
- `blobMeta` — per-hash user metadata
- `txId` — last committed transaction counter
- `historyStart` — per-file byte offset; WAL replay for history queries starts here
- `truncated` — per-`(file, id)` truncation sentinel markers

A checkpoint is written automatically every 256 staged changes, or on demand via `db.checkpoint()`. Cold-start replay is therefore bounded to roughly 256 commits regardless of total file size.

### Transactions

Multiple record writes can be grouped into a single atomic commit:

```java
try (var tx = db.beginTransaction()) {
    tx.write("ORDERS",    "ORD-1", record1);
    tx.write("ORDERS",    "ORD-2", record2);
    tx.delete("CUSTOMERS", "CUST-9");
    tx.commit();   // one WAL entry, one fsync, atomic
}
```

`writeRecord` and `deleteRecord` are thin wrappers over a single-change transaction, so they continue to produce one WAL entry and one fsync.

### Version History

Every write to a record produces a new WAL commit entry. Phase retains the full write history. Tombstone entries (soft deletes) are stored alongside live revisions.

`TRUNCATE HISTORY BEFORE` advances `historyStart[file]` past older commits to bound history scan cost, and records a sentinel marker per affected item so history queries can report where the log was truncated. No bytes are physically reclaimed — run `VACUUM DATABASE` afterwards to shrink the file and permanently remove the orphaned data (see §3d).

### Content-Addressable Store (CAS)

Binary blobs are stored separately from records. On write, the blob's SHA-256 hash is computed. If the hash already exists the bytes are not written again — only the reference is stored.

In serialised records, a blob reference is `\u0000BLOB:<sha256hex>`. External callers use `{"$blob": "<hash>"}` (REST) or `blob:<hash>` (CLI).

---

## 3. ENGLISH Query Language

Phase provides a compiler and executor for a Pick-style ENGLISH query language. Queries may be issued through the CLI, the REST API, or the Java `QueryEngine.execute(db, queryStr)` method.

### Commands

| Command             | Description                                                    |
|---------------------|----------------------------------------------------------------|
| `LIST <file>`       | Display matching records in storage order                      |
| `SORT <file>`       | Same as LIST but sorted by Item ID when no `BY` field is given |
| `SELECT <file>`     | Display Item IDs only                                          |
| `COUNT <file>`      | Return the count of matching records                           |
| `SUM <expr> <file>` | Sum of numeric values                                          |
| `AVG <expr> <file>` | Average                                                        |
| `MIN <expr> <file>` | Minimum                                                        |
| `MAX <expr> <file>` | Maximum                                                        |

Keywords are case-insensitive.

### Comments

Comments can be included anywhere in a query.

- **Block comments**: `(* comment text *)`. These can span multiple lines.
- **Line comments**: `-- comment text`. These run to the end of the line.

```
LIST CUSTOMERS (* active only *) WITH STATUS = "A"
-- Show all pending orders
LIST ORDERS WITH STATUS = "PENDING"
```

### Display Expressions

After the file name, zero or more display expressions specify the columns:

```
LIST CUSTOMERS NAME CITY BALANCE
LIST CUSTOMERS EARNINGS = PRICE * QTY - COST * QTY
LIST ORDERS TOTAL = QTY * PRICE FORMAT "$9(6).99CR"
```

An expression is either a field name, an arithmetic formula, a literal, or a cross-file lookup (`JOIN`/`TRANS`). An optional `alias =` prefix sets the column heading. An optional `FORMAT "<pic>"` suffix attaches a COBOL PIC mask to that column (see §3a). Expressions can be separated by commas or whitespace.

When no display expressions are given:
- If a dictionary exists for the file, all dictionary fields are displayed in attribute-number order, plus `ID`.
- If there is no dictionary, only `ID` is shown.

#### Muted (Hidden) Columns

Prefix `#` before an alias to compute the value for later use without displaying it as a column:

```
LIST STUDENTS
  NAME
  #D = JOIN DEPARTMENTS ON COURSES MATCH FIELDS BRING NAME,ADDRESS
  DEPT_NAME    = D.1
  DEPT_ADDRESS = D.2
```

`#D` is evaluated and stored as an alias but does not appear in the output headers. `D.1` and `D.2` then extract the first and second brought fields from it.

### Clauses

| Clause                | Description                                                             |
|-----------------------|-------------------------------------------------------------------------|
| `WITH <expr>`         | Include records where the expression is truthy                          |
| `AND` / `OR`          | Combine conditions; `AND` binds more tightly than `OR`                  |
| `NOT`                 | Negate the next condition atom                                          |
| `( … )`              | Override precedence                                                     |
| `BY <field>`          | Ascending sort key (repeatable)                                         |
| `BY-DSND <field>`     | Descending sort key                                                     |
| `SAMPLE <n>`          | Return at most N rows (applied after filtering and sorting)             |
| `HEADING "<text>"`    | Set a report heading (passed through to the result)                     |
| `BREAK-ON <field>`    | Group rows by field value; insert a subtotal row at each group boundary |
| `TOTAL <field> [, …]` | Accumulate numeric subtotals and a grand total for the listed fields    |
| `EXPLODE`             | Expand all multi-valued columns into separate rows (same as `EXPLODE ALL`) |
| `EXPLODE ALL`         | Expand every multi-valued output column into separate rows                 |
| `EXPLODE col1, col2`  | Expand only the named columns; other multi-valued columns are broadcast    |
| `GROUP BY field`      | Collapse consecutive rows equal on `field` into one row (merges MV cells)  |
| `GROUP BY field USING op` | As above, with `op` defining equality: `=`, `LIKE`, `ILIKE`, `CONTAINS`, `ICONTAINS` |
| `HISTORY`             | History mode — one row per stored revision (see §3c)                   |
| `AS OF @TX <n>`       | Time-travel snapshot at transaction `n` (see §3c)                       |
| `AS OF @TS "<date>"`  | Time-travel snapshot at a point in time (see §3c)                       |

`FORMAT "<pic>"` is not a top-level clause — it attaches to a single display expression inline (see §3a).

`HISTORY` and `AS OF` are mutually exclusive; if both appear, `HISTORY` wins.

### Arithmetic

`+`, `-`, `*`, `/` operate on numeric values. Division by zero produces an empty string. When either operand is a multi-value list, the operation broadcasts element-wise across the list and returns a list.

`+` on non-numeric values falls back to string concatenation.

### Operators

```
=   !=   <>   <   >   <=   >=
LIKE    MATCHES    CONTAINS    ICONTAINS    BETWEEN … AND …
```

`!=` and `<>` are synonyms.

#### Comparison rules

Numeric comparison is attempted first (parsed as `BigDecimal`); if either side is non-numeric, date/time comparison is attempted; lexicographic comparison is used as final fallback.

#### LIKE and MATCHES

Case-sensitive wildcard match. `LIKE` and `MATCHES` are synonyms.

- `*` — zero or more characters
- `?` — exactly one character

```
WITH CITY LIKE "Chicago"      → exact match
WITH CITY LIKE "New*"         → New York, Newark, …
WITH CITY LIKE "*ville"       → Nashville, Louisville, …
WITH CODE LIKE "A?C"          → ABC, A1C, A C, …
```

#### CONTAINS

Case-sensitive substring match.

```
WITH NOTES CONTAINS "urgent"   → matches "urgent" but not "URGENT"
```

#### ICONTAINS

Case-insensitive substring match.

```
WITH CITY ICONTAINS "new"     → New York, NEW DELHI, Renew, …
```

#### BETWEEN

```
WITH BALANCE BETWEEN 100 AND 500
WITH @TS BETWEEN "2024-01-01" AND "2024-12-31"
```

Expands to `field >= lo AND field <= hi`. The `AND` here is part of the `BETWEEN` syntax, not a boolean combinator.

#### Boolean precedence

```
A AND B OR C      →  (A AND B) OR C
A OR B AND C      →  A OR (B AND C)
A AND (B OR C)    →  A AND (B OR C)
```

### Conditional Expressions (IF / EVALUATE)

Phase supports conditional evaluation inline using `IF` and `EVALUATE` statements.

#### IF Expressions
`IF` expressions return a value based on a condition. They can be chained using `ELSE IF`.

```
IF BALANCE > 0 THEN "POSITIVE" ELSE "ZERO OR NEGATIVE" END IF

IF STATUS = "A" THEN "ACTIVE"
ELSE IF STATUS = "C" THEN "CLOSED"
ELSE "UNKNOWN"
END IF
```

#### EVALUATE Expressions
`EVALUATE` offers switch-like matching. It supports both a "subject" form and a "true" (subjectless) form:

```
EVALUATE STATUS
  WHEN "ACTIVE" THEN BALANCE
  WHEN "CLOSED" THEN 0
  WHEN OTHER    THEN -1
END EVALUATE

EVALUATE
  WHEN BALANCE > 0 THEN "POSITIVE"
  WHEN OTHER       THEN "NON-POSITIVE"
END EVALUATE
```

### Aggregate / Unary Functions

Functions like `SUM`, `COUNT`, `AVG`, `MIN`, `MAX`, and `UNIQUE` can be used directly on fields or expressions without parentheses. They can be used as display expressions or as part of larger formulas.

```
LIST CUSTOMERS SUM BALANCE
LIST STUDENTS DEPARTMENTS = UNIQUE JOIN DEPARTMENTS ON COURSES MATCH FIELDS BRING NAME MULTI
```

- `UNIQUE` returns the unique values from a multi-value list, checking at the sub-value level as well.
- The other aggregate functions (`SUM`, `COUNT`, `AVG`, `MIN`, `MAX`) compute a scalar value over a multi-value list.

### Multi-Value Semantics

For multi-valued attributes, `WITH` uses **ANY (existential)** semantics by default: the condition is true if at least one value satisfies it.

```
WITH CITY = "Chicago"     → item matches if any city value equals "Chicago"
WITH BALANCE > 0          → item matches if any balance value is positive
```

Arithmetic expressions broadcast across all values and return a list. `EXPLODE` can be used to flatten multi-value columns into individual rows after filtering.

**Selective EXPLODE** — `EXPLODE col1, col2` expands only the named output columns into separate rows. Columns not listed keep their full multi-value list, which is broadcast (repeated) across every expanded row. `EXPLODE` with no column list (or `EXPLODE ALL`) expands every multi-valued column, preserving the existing behaviour.

**GROUP BY** — `GROUP BY field [USING op]` collapses consecutive rows that compare equal on `field` into a single output row. Multi-value cells from collapsed rows are merged: lists are concatenated, scalars that differ become a multi-value list, scalars that are equal remain a scalar. The optional `USING` operator controls what "equal" means: `=` (default, exact string match), `LIKE`/`ILIKE` (case-insensitive), `CONTAINS`/`ICONTAINS` (substring). GROUP BY is applied after EXPLODE so the two can be combined: first break multi-values into rows, then re-group rows that share a key.

Example combining both:

```
LIST ORDERS
  #P = JOIN PRODUCTS ON PURCHASES..1 BRING NAME, PRICE, COST
  PRODUCT = P.1
  QUANTITY = PURCHASES..2
  PRICE    = P.2
  COST     = P.3
EXPLODE QUANTITY, PRICE, COST
GROUP BY PRODUCT
```

This expands the multi-valued quantity/price/cost columns into separate rows, then groups those rows by product name, merging the quantities and prices back into per-product multi-value lists.

### Field References

| Reference | Meaning |
|---|---|
| `NAME`, `CITY`, … | Named field from `DICT.<file>` |
| `1`, `2`, `3`, … | 1-based attribute index |
| `ID`, `@ID`, `KEY`, `ITEM-ID` | Item ID (pseudo-column, index 0) |
| `@TX`, `@TRANSACTION` | Transaction number of this row's revision |
| `@TS`, `@TIMESTAMP`, `@DATE` | ISO-8601 timestamp of this row's revision |
| `@DELETED` | Boolean — `true` if this revision is a tombstone (HISTORY mode) |
| `@CURRENT` | Boolean — `true` if this revision is the most recent one; always `true` in normal mode |

`@TX`, `@TS`, `@DELETED`, and `@CURRENT` are most useful in HISTORY mode. `@TX` and `@TS` are available in normal and AS OF modes too, reflecting the revision that was current at query time.

### Pick Dot-Addressing

Dot notation accesses individual positions within a multi-valued attribute, following Pick BASIC `<attr, val, subval>` semantics:

| Syntax      | Equivalent     | Meaning                                               |
|-------------|----------------|-------------------------------------------------------|
| `FIELD.N`   | `<attr, N>`    | N-th value (VM position, 1-based)                     |
| `FIELD.0`   | -              | Count of values                                       |
| `FIELD..M`  | `<attr, *, M>` | M-th sub-value from every value (wildcard VM)         |
| `FIELD.N.M` | `<attr, N, M>` | M-th sub-value (SVM position, 1-based) within value N |
| `FIELD.N.0` | -              | Count of sub-values within value N                    |

```
LIST CUSTOMERS CITY.1         → first city only
LIST CUSTOMERS CITY.2         → second city only
LIST ORDERS PHONE.1.2         → area code (sub-value 2 of first phone number)
WITH CITY.1 = "Chicago"       → primary city is Chicago
```

The base field can be a dictionary name or a numeric attribute index:

```
LIST ORDERS 3.2               → value 2 of attribute 3
```

Dot-addressing also works on **alias values** produced by `JOIN`/`TRANS` (see §3e).

---

## 3a. Display Formatting (PicFormat)

Computed or numeric columns can be rendered through a COBOL PICTURE-style mask. A column's format is resolved in this order:

1. An inline `FORMAT "<pic>"` clause on that display expression.
2. For plain field references, the field's dictionary `format` attribute (§4, attribute 4).
3. No format — value shown as-is.

### Mask Characters

| Char          | Meaning                                                                                   |
|---------------|-------------------------------------------------------------------------------------------|
| `9`           | Digit position, zero-filled                                                               |
| `A`           | Alphabetic (letter or space); mismatch is overflow                                        |
| `X`           | Any character                                                                             |
| `V`           | Implied decimal point, marks integer/fraction boundary, not printed                       |
| `.`           | Explicit decimal point, marks boundary and is itself printed                              |
| `S`           | Leading sign, prints `-` for negative, space for positive                                 |
| `CR` / `DB`   | Trailing conditional indicator, printed only when value is negative, otherwise two spaces |
| `(n)`         | Repeats the preceding character n times: `9(6)` ≡ `999999`                                |
| anything else | Printed verbatim: `$`, `,`, `-`, `/`, etc.                                                |

### Rendering Modes

The mask shape determines the mode automatically:

- **Text** — mask has `A` or `X` tokens and no digit tokens. Left-justifies, pads with spaces.
- **Digit-code** — mask has `9` tokens with no `V` or `.`. Takes digit characters as-is, zero-pads left. Useful for phone numbers, zero-filled codes, IDs.
- **Decimal** — mask has a `V` or `.` boundary. Parses as a number, rounds to the fractional-digit count (half-up), and lays out integer and fraction digits.

### Overflow

If a value doesn't fit the mask, the cell renders as `#` characters matching the mask's total printed width — the same convention spreadsheets use. Null or empty values render as `∅` rather than `####`.

### Examples

```
PIC              VALUE           DISPLAY
A(20)            "Acme Inc"      "Acme Inc            "
9(6).99          10.86           "000010.86"
S9(5)V99         -42.5           "-0004250"
$99999.99CR      -123.4          "$00123.40CR"
$99999.99CR       123.4          "$00123.40  "
999-999-9999     5551234567      "555-123-4567"
9(6).99          1234567         "#########"    (overflow)
```

---

## 3b. Pick BASIC DML

Write operations are available directly in the query language using Pick BASIC–style syntax. They are accepted anywhere queries are accepted: the CLI, the REST `/api/query` endpoint, and `QueryEngine.execute()`.

All DML statements return a `QueryResult` with a single `RESULT` column confirming the operation.

### Full-Record Write

Mirrors Pick BASIC `WRITE rec ON file, id`.

```
WRITE "<record>" ON <file>, "<id>"
```

The record value uses the same delimiter encoding as CLI write targets:

| Delimiter | Represents                                              |
|-----------|---------------------------------------------------------|
| `\|`      | Attribute Mark — separates attributes                   |
| `,`       | Value Mark — separates multi-values within an attribute |
| `;`       | Sub-Value Mark — separates sub-values within a value    |

```
WRITE "John Doe|Chicago,Naperville|150.00" ON CUSTOMERS, "C101"
WRITE "A|1|Customer Name" ON DICT.CUSTOMERS, "NAME"
```

### Attribute / Value Write

Mirrors Pick BASIC `WRITEV val ON file, id, attr [, val]`.

```
WRITEV "<value>" ON <file>, "<id>", <attr>
WRITEV "<value>" ON <file>, "<id>", <attr>, <val>
```

`<attr>` is either a 1-based attribute index or a dictionary field name. `<val>` is a 1-based VM position; when omitted, the entire attribute is replaced.

```
WRITEV "Chicago" ON CUSTOMERS, "C101", CITY      → replace the CITY attribute
WRITEV "Chicago" ON CUSTOMERS, "C101", 3         → same by index
WRITEV "New York" ON CUSTOMERS, "C101", 3, 1     → replace first value of attribute 3
```

### Append

Append a new attribute, a new multi-value, or a new sub-value. No direct Pick BASIC equivalent — closest to the dynamic-array `INSERT` function.

```
APPEND VALUE    "<value>" TO <file>, "<id>"                     ← add new attribute
APPEND VALUE    "<value>" TO <file>, "<id>", <attr>             ← add new MV to attribute
APPEND SUBVALUE "<value>" TO <file>, "<id>", <attr>, <val>      ← add new SVM to value
```

The `VALUE` / `SUBVALUE` qualifier is optional for `APPEND VALUE`; if omitted it defaults to value-level append.

```
APPEND VALUE "Boston" TO CUSTOMERS, "C101", CITY
APPEND SUBVALUE "ext.123" TO CUSTOMERS, "C101", 4, 1
```

### Delete

Mirrors Pick BASIC `DELETE file, id`. Appends a tombstone; the item is invisible to normal reads but its history is preserved.

```
DELETE <file>, "<id>"
DELETE CUSTOMERS, "C101"
```

### Create File

```
CREATE-FILE <file>
CREATE-FILE INVOICES
```

Returns a confirmation message. If the file already exists, it reports that rather than erroring.

### Info Queries

| Statement                 | Description                                                               |
|---------------------------|---------------------------------------------------------------------------|
| `LIST.FILES`              | Show all files with their record counts                                   |
| `LIST.ITEM <file> "<id>"` | Detail view of one record (equivalent to `LIST <file> WITH @ID = "<id>"`) |
| `LIST.STATS`              | Show the database file path, CAS blob count, and total CAS bytes          |

```
LIST.FILES
LIST.ITEM CUSTOMERS "C101"
LIST.STATS
```

---

## 3c. History Mode and Time Travel

### HISTORY Mode

`HISTORY` expands each record into one row per stored revision (including tombstones). All pseudo-columns are available, and `@CURRENT`, `@DELETED`, `@TX`, and `@TS` are automatically included in the default column list.

```
LIST CUSTOMERS HISTORY
LIST ORDERS HISTORY WITH @DELETED = "true"
LIST ORDERS HISTORY WITH @TX > 500
LIST ORDERS HISTORY WITH @TS BETWEEN "2024-01-01" AND "2024-06-30"
LIST ORDERS HISTORY NAME WITH @CURRENT = "true"     → only the latest revision per record
```

History display defaults: `ID`, `TX`, `TS`, `DELETED`, `CURRENT`, then all data attributes.

If `truncateHistoryBefore` has been called for a file, some earlier revisions will not appear. A truncation sentinel is shown in the `.history` CLI command; it is silently skipped in HISTORY queries.

### AS OF — Time Travel

Return a snapshot of the database as it existed at a past transaction or timestamp.

```
AS OF @TX <n>            snapshot at transaction n (inclusive)
AS OF @TS "<date>"       snapshot at midnight UTC on a date
AS OF @TS "<datetime>"   snapshot at an ISO-8601 timestamp
```

Accepted date and datetime formats:

```
"2024-06-01"
"2024-06-01T12:30"
"2024-06-01T12:30:00"
"2024-06-01T12:30:00Z"
```

```
LIST CUSTOMERS AS OF @TX 1500
LIST ORDERS AS OF @TS "2024-01-01"
COUNT CUSTOMERS WITH STATE = "IL" AS OF @TS "2023-12-31T23:59:59Z"
```

`HISTORY` and `AS OF` are mutually exclusive.

---

## 3d. Admin / Maintenance Commands

Admin commands are available everywhere queries are accepted (CLI, REST `/api/query`, `QueryEngine.execute()`). They return a `QueryResult` — either a single-row `RESULT` confirmation or a two-column `METRIC / VALUE` table.

### COMPACT TOMBSTONES

Removes soft-deleted records from the in-memory index so they no longer appear in `LIST`, `COUNT`, or `LIST.FILES` results. WAL entries are not touched — revision history (including the deletion events themselves) is still visible via `HISTORY` mode.

```
COMPACT TOMBSTONES               ← all files
COMPACT TOMBSTONES <file>        ← one file only
```

```
COMPACT TOMBSTONES
COMPACT TOMBSTONES CUSTOMERS
```

### TRUNCATE HISTORY BEFORE

Drops revision history older than a given transaction or timestamp from a file's WAL scan window. A truncation-sentinel marker is recorded per affected item so `HISTORY` queries can report that earlier revisions were dropped. Bytes are not physically reclaimed — run `VACUUM DATABASE` afterwards.

```
TRUNCATE HISTORY BEFORE @TX <n>           [<file>]
TRUNCATE HISTORY BEFORE @TS "<date>"      [<file>]
TRUNCATE HISTORY BEFORE @TS "<datetime>"  [<file>]
```

- `@TX <n>` — drop all commits with transaction number less than `n`.
- `@TS "<date>"` — drop all commits whose timestamp is before the given date or datetime. Accepted formats are the same as `AS OF @TS` (see §3c).
- Omit `<file>` to truncate across every file in the database.

```
TRUNCATE HISTORY BEFORE @TX 1000
TRUNCATE HISTORY BEFORE @TX 1000 ORDERS
TRUNCATE HISTORY BEFORE @TS "2024-01-01"
TRUNCATE HISTORY BEFORE @TS "2024-06-01T00:00:00Z" CUSTOMERS
```

### EXPORT HISTORY

Serialises the full revision history of every record in a file to a JSON blob stored in the CAS, and returns the SHA-256 hash. The exported blob can be downloaded via `GET /api/blobs/:hash` or inspected in the web dashboard's history-explorer panel.

```
EXPORT HISTORY <file>
```

```
EXPORT HISTORY ORDERS
```

### VACUUM DATABASE

Physically rewrites the database file, permanently reclaiming space from commits dropped by `TRUNCATE HISTORY BEFORE` and from orphan DATA entries left by rolled-back transactions.

The command requires two explicit acknowledgements to prevent accidental execution:

1. **Filename confirmation** — you must quote the exact value shown in the `Database file` row of `LIST.STATS`. Phase refuses to run if the name does not match.
2. **Backup choice** — you must declare what to do with the original file.

```
VACUUM DATABASE "<filename>" WITH BACKUP
VACUUM DATABASE "<filename>" WITHOUT BACKUP
```

| Mode | Effect on the original file |
|---|---|
| `WITH BACKUP` | The pre-vacuum file is renamed to `<basename>-<yyyyMMdd-HHmmss>.db` in the same directory. It is a fully valid database and can be opened directly with `--db <backup-path>`. |
| `WITHOUT BACKUP` | The original file is discarded once the compacted copy is in place. |

The operation is crash-safe: the original is untouched until the rename succeeds. If the process dies during the rewrite phase the original file is intact.

**Typical maintenance workflow:**

```
LIST.STATS
  → Database file: phase.db

TRUNCATE HISTORY BEFORE @TX 5000
  → Dropped 1240 history change(s) across all files (tx < 5000)

COMPACT TOMBSTONES
  → Compacted 18 tombstone(s) across all files

VACUUM DATABASE "phase.db" WITH BACKUP
  → Bytes before:    142 MB
  → Bytes after:      31 MB
  → Bytes reclaimed: 111 MB
  → Commits kept:    4109
  → Commits dropped: 1240
  → Backup saved to: phase-20250601-153012.db
```

---

## 3e. Cross-File Lookups: JOIN and TRANS

`JOIN` (synonym: `TRANS`) performs a cross-file lookup at query time. It scans a foreign file, matches records against a driving value, and returns one or more fields from the matched records.

### Syntax

```
JOIN <foreignFile>
  ON <expr>
  [MATCH <foreignField>]
  [BRING <field> [, <field> …] | BRING *]
  [USING EQ | LIKE | ILIKE | CONTAINS | ICONTAINS]
  [MULTI | ALL]
  [AS OF (@TX <n> | @TS "<date>")]
```

`JOIN` and `TRANS` are interchangeable keywords.

| Clause             | Description |
|--------------------|-------------|
| `ON <expr>`        | Expression evaluated against the **driving** (current) record. Its result is the lookup key. |
| `MATCH <field>`    | Field in the **foreign** file to compare against the driving value. Defaults to `@ID` (the foreign item's ID). |
| `BRING <fields>`   | Comma-separated list of fields to return from the matching foreign record. Use `*` to return all fields as a map. |
| `USING <op>`       | Match operator. Default is `EQ`. |
| `MULTI` / `ALL`    | Collect **all** matching foreign records instead of just the first. Returns a list of results. |
| `AS OF …`          | Resolve the foreign file at a specific transaction or timestamp (see §3c). |

### Match Operators (`USING`)

| Operator   | Behaviour |
|------------|-----------|
| `EQ`       | Exact equality (default). If the foreign field is multi-valued, matches if **any** element equals the driving value. |
| `LIKE`     | Wildcard match (`*`, `?`) against each element of the foreign field. |
| `ILIKE`    | Case-insensitive wildcard match. |
| `CONTAINS` | The foreign field value contains the driving value as a substring. |
| `ICONTAINS`| Case-insensitive substring match. |

When the foreign `MATCH` field stores a multi-value list, all operators fan out over its elements and return `true` if any element matches.

### Single-Field BRING

When `BRING` names exactly one field, the result is a scalar (or a list of scalars when the driving `ON` expression is itself multi-valued):

```
LIST ORDERS
  CUSTNAME = JOIN CUSTOMERS ON CUSTID BRING NAME
```

### Multi-Field BRING and Column-Major Output

When `BRING` names more than one field, the result is stored in **column-major** order: the value is a list where each element is the full multi-value sequence for one brought field. This makes dot-addressing (`alias.1`, `alias.2`, …) directly map to individual brought fields.

```
LIST STUDENTS
  #D = JOIN DEPARTMENTS ON COURSES MATCH FIELDS BRING NAME,ADDRESS USING ICONTAINS
  DEPT_NAME    = D.1     → names of matched departments (one per course)
  DEPT_ADDRESS = D.2     → addresses of matched departments
```

`D.1` is the full list of `NAME` values across all course matches; `D.2` is the full list of `ADDRESS` values.

### Multi-Value Driving Expression (`ON`)

When `ON` resolves to a multi-value list, `JOIN`/`TRANS` iterates over each element and performs a separate lookup per value. The results are collected positionally:
- With a single `BRING` field: returns a flat multi-value list, one result per driving value.
- With multiple `BRING` fields: returns a column-major list (see above).

```
LIST STUDENTS
  COURSES = SUBJECTS..1            ← extract first sub-value from each subject slot
  #D = JOIN DEPARTMENTS ON COURSES MATCH FIELDS BRING NAME,ADDRESS
  DEPT_NAMES    = D.1              ← one name per course
  DEPT_ADDRESSES = D.2             ← one address per course
```

### MULTI / ALL — Collecting All Matches

By default, `JOIN` returns only the **first** matching foreign record. Adding `MULTI` (or `ALL`) collects every match and returns a list where each element is a materialized record (a list of the brought field values).

```
LIST STUDENTS
  EXPENSES = JOIN EXPENSES ON @ID MATCH STUDENTID BRING EXPENSE,REASON MULTI
```

Each element of `EXPENSES` is a two-element list: `[expense-value, reason-value]`. Dot-addressing on the outer list gives you a slice across all matches.

### Fast-Path (ID Lookup)

When no `MATCH` clause is given, the engine uses `ON` as a direct foreign item ID and bypasses the full file scan. This is significantly faster for large files.

```
LIST ORDERS
  CUSTNAME = JOIN CUSTOMERS ON CUSTID BRING NAME   ← fast path: CUSTID is the foreign @ID
```

### Legacy TRANS() Function Syntax

For backwards compatibility, `TRANS()` is also accepted as a parenthesised function call:

```
TRANS(foreignFile, attr)
TRANS(foreignFile, id-expr, attr)
TRANS(foreignFile, id-expr, attr, type)
```

| Argument      | Description                                                                          |
|---------------|--------------------------------------------------------------------------------------|
| `foreignFile` | Name of the file to look up in                                                       |
| `id-expr`     | Field or expression supplying the lookup key; defaults to `ID` (current item's ID)   |
| `attr`        | Attribute index (integer) or dictionary field name to return from the foreign record |
| `type`        | Optional: `X` (plain), `MV` (multi-value pass-through), `C`/`MC`/`MS`               |

```
LIST ORDERS CUSTNAME = TRANS(CUSTOMERS, CUSTID, NAME)
LIST ORDERS TRANS(CUSTOMERS, 1)     → attribute 1 from CUSTOMERS, keyed by this record's @ID
```

### Examples

```
← Simple foreign-key lookup (fast path)
LIST ORDERS
  CUSTNAME = JOIN CUSTOMERS ON CUSTID BRING NAME

← Match against a multi-value field without USING (EQ fans out over list elements)
LIST STUDENTS
  #D = JOIN DEPARTMENTS ON COURSES MATCH FIELDS BRING NAME,ADDRESS,FIELDS
  DEPARTMENTS = D.1
  FIELDS      = D.3

← Case-insensitive substring match across a multi-value foreign field
LIST STUDENTS
  #D = JOIN DEPARTMENTS ON COURSES MATCH FIELDS BRING NAME,ADDRESS USING ICONTAINS
  DEPT_NAMES    = D.1
  DEPT_ADDRESSES = D.2

← Collect all expenses per student (one-to-many)
LIST STUDENTS
  EXPENSES = JOIN EXPENSES ON @ID MATCH STUDENTID BRING EXPENSE,REASON MULTI

← Time-travel lookup
LIST ORDERS
  OLD_PRICE = JOIN PRICES ON PRODUCT_ID BRING PRICE AS OF @TS "2024-01-01"
```

---

## 3f. Macro System

Phase supports user-defined macros that extend the query language with new expression forms. Macros are defined using DML and stored in a special `MACLIB` file. 

### Defining a Macro
Use `DEFINE MACRO` to create a macro. A pattern is defined using literal keywords and parameter slots marked with `&`.

```
DEFINE MACRO MAX BETWEEN &A AND &B AS "IF &A > &B THEN &A ELSE &B END IF"
```

The pattern name becomes a new keyword in the language. The macro can be invoked anywhere an expression is expected:

```
LIST ORDERS MAXIMUM = MAX BETWEEN PRICE AND COST
```

### Dropping a Macro
```
DROP MACRO MAX BETWEEN &A AND &B
```

Macros are stored in the `MACLIB` file. The Item ID is the normalised pattern (uppercase, single-spaced) and Attribute 1 contains the body.

---

## 4. Dictionary Files

Dictionary files are named `DICT.<FILE>`. Each record defines one field; the Item ID is the field name.

| Attribute | Meaning |
|---|---|
| 1 | Type: `A` (Attribute) or `S` (Synonym) |
| 2 | Attribute index (1-based) |
| 3 | Column heading |
| 4 | Display format — a PIC mask (see §3a); e.g. `9(6).99`, `$9(5).99CR` |

Dictionary records can be written with `WRITE` or `WRITEV` like any other record:

```
WRITE "A|1|Customer Name" ON DICT.CUSTOMERS, "NAME"
WRITE "A|2|City|A(20)"   ON DICT.CUSTOMERS, "CITY"
WRITE "A|5|Balance|$9(8).99CR" ON DICT.CUSTOMERS, "BALANCE"
```

---

## 5. Interactive CLI Shell

### Starting the Shell

```
phase --shell [--db path/to/db]
```

### Read Commands

| Command                | Description                                                     |
|------------------------|-----------------------------------------------------------------|
| `.help`                | Show command reference                                          |
| `.files`               | List all files                                                  |
| `.records <file>`      | List active Item IDs                                            |
| `.view <file> <id>`    | Display a record's full MultiValue tree                         |
| `.history <file> <id>` | Show full version history (all revisions, including tombstones) |
| `.stats`               | Show database file size and CAS statistics                      |

### Write Commands

| Command                         | Description                                               |
|---------------------------------|-----------------------------------------------------------|
| `.create <file>`                | Create a new empty file                                   |
| `.write <target> <id> <value>`  | Write a record or a specific attribute                    |
| `.append <target> <id> <value>` | Append a multi-value or sub-value                         |
| `.delete <file> <id>`           | Soft-delete a record (tombstone)                          |
| `.blob <path>`                  | Import a local file into the CAS; prints the SHA-256 hash |
| `.exit` / `.quit`               | Exit the shell                                            |

### Write Targets

| Target syntax | Meaning |
|---|---|
| `<file>` | Full record |
| `<field>@<file>` | One attribute, by dictionary name or 1-based index |
| `<attr>.<val>@<file>` | One VM value within an attribute |

```
.write CUSTOMERS C101 John Doe|Chicago,Naperville|150.00
.write NAME@CUSTOMERS C101 Jane Smith
.write 3@CUSTOMERS C101 Chicago
.write 3.2@CUSTOMERS C101 Naperville
.append CITY@CUSTOMERS C101 Boston
.append 3.1@CUSTOMERS C101 North Side
.write DICT.CUSTOMERS BALANCE A|5|Balance|$9(8).99CR
```

### ENGLISH Queries and DML

Any line not starting with `.` is dispatched through the query engine. This includes both `LIST`/`SORT`/`COUNT` queries and all Pick BASIC DML statements:

```
phase> LIST CUSTOMERS NAME CITY WITH CITY = "Chicago"
phase> SORT CUSTOMERS NAME BALANCE BY BALANCE
phase> COUNT CUSTOMERS WITH BALANCE > 100
phase> LIST CUSTOMERS HISTORY WITH @CURRENT = "true"
phase> WRITE "Jane Smith|Boston" ON CUSTOMERS, "C102"
phase> WRITEV "Boston" ON CUSTOMERS, "C102", CITY
phase> DELETE CUSTOMERS, "C101"
phase> CREATE-FILE INVOICES
phase> LIST.FILES
phase> LIST.ITEM CUSTOMERS "C102"
phase> LIST.STATS
```

Admin and maintenance commands are also available here:

```
phase> COMPACT TOMBSTONES
phase> COMPACT TOMBSTONES ORDERS
phase> TRUNCATE HISTORY BEFORE @TX 1000
phase> TRUNCATE HISTORY BEFORE @TS "2024-01-01" CUSTOMERS
phase> EXPORT HISTORY ORDERS
phase> VACUUM DATABASE "phase.db" WITH BACKUP
phase> VACUUM DATABASE "phase.db" WITHOUT BACKUP
```

---

## 6. REST API

### Starting the Server

```
phase [--db path/to/db] [--port 8080]
```

### Stats

| Method | Path         | Description                                                      |
|--------|--------------|------------------------------------------------------------------|
| GET    | `/api/stats` | Returns `db_file_size`, `tables_count`, `cas_count`, `cas_bytes` |

### Files

| Method | Path         | Description                              |
|--------|--------------|------------------------------------------|
| GET    | `/api/files` | Array of all file names                  |
| POST   | `/api/files` | Create a file. Body: `{"name": "TABLE"}` |

### Records

| Method | Path                                   | Description                             |
|--------|----------------------------------------|-----------------------------------------|
| GET    | `/api/files/:file/records`             | Array of active Item IDs                |
| GET    | `/api/files/:file/records/:id`         | Returns `{"id": "…", "record": […]}`  |
| POST   | `/api/files/:file/records/:id`         | Write a record. Body: `{"record": […]}`|
| DELETE | `/api/files/:file/records/:id`         | Soft-delete (creates tombstone)         |
| GET    | `/api/files/:file/records/:id/history` | Version history array                   |

File names and Item IDs in paths are normalised to uppercase automatically.

### Version History Response

`GET /api/files/:file/records/:id/history` returns an array of versions, oldest first:

```json
[
  {"tx": 12, "ts": "2024-01-01T10:00:00Z", "deleted": false,
   "record": ["Jane", "Chicago"]},
  {"tx": 35, "ts": "2024-03-15T14:22:00Z", "deleted": false,
   "record": ["Jane", "Boston"]},
  {"tx": 42, "ts": "2024-06-01T09:00:00Z", "deleted": true,
   "record": null}
]
```

If history was truncated before the oldest retained revision, a sentinel entry appears:

```json
{"truncatedAt": 10, "tx": 12, "ts": "2024-01-01T10:00:00Z"}
```

### Record Arrays

Plain string values, nested arrays for multi-values, `{"$blob": "<hash>"}` for CAS references:

```json
{"record": ["John Doe", ["Chicago", "Naperville"], {"$blob": "a3f2…"}]}
```

### Query

| Method | Path         | Description                                              |
|--------|--------------|----------------------------------------------------------|
| POST   | `/api/query` | Execute a query or DML statement. Body: `{"query": "…"}` |

Accepts both ENGLISH queries (`LIST …`, `COUNT …`, etc.) and Pick BASIC DML (`WRITE … ON …`, `DELETE …`, `CREATE-FILE …`, `LIST.FILES`, etc.). Returns `{"headers": […], "rows": […]}`.

### Blobs

| Method | Path                    | Description                                    |
|--------|-------------------------|------------------------------------------------|
| GET    | `/api/blobs`            | Array of all stored blob metadata              |
| POST   | `/api/blobs`            | Upload raw bytes. Returns `{"hash": "…"}`     |
| GET    | `/api/blobs/:hash`      | Download a blob                                |
| GET    | `/api/blobs/:hash/meta` | Return blob metadata                           |
| PATCH  | `/api/blobs/:hash/meta` | Update note, filenames, or content-type        |
| DELETE | `/api/blobs/:hash/meta` | Clear user metadata (blob bytes are preserved) |

### Dictionary

| Method | Path | Description |
|---|---|---|
| GET | `/api/files/:file/dict` | Resolved dictionary as a JSON object |

---

## 7. Running Phase

```
# Start web server (default port 8080)
phase

# Custom port and database file
phase --db mydata.db --port 9090

# Interactive shell
phase --shell --db mydata.db

# Execute a single query and exit
phase --query "LIST CUSTOMERS NAME CITY"
phase --query "WRITE \"John Doe|Chicago\" ON CUSTOMERS, \"C101\""
```

---

## Appendix: Quick Reference

### ENGLISH grammar summary

```
LIST | SORT | SELECT | COUNT | SUM | AVG | MIN | MAX
  <file>
  [ HISTORY ]
  [ <display-expr> [, …] ]
  [ WITH <condition> ]
  [ AS OF ( @TX <n> | @TS "<date>" ) ]
  [ BY <field> | BY-DSND <field> ] …
  [ SAMPLE <n> ]
  [ HEADING "<text>" ]
  [ BREAK-ON <field> ]
  [ TOTAL <field> [, …] ]
  [ EXPLODE [ ALL | col1 [, col2 …] ] ]
  [ GROUP BY field [ USING = | LIKE | ILIKE | CONTAINS | ICONTAINS ] ]

display-expr  ::= [ [#]alias = ] <expr> [ FORMAT "<pic>" ]
expr          ::= arithmetic over field-refs, literals, JOIN/TRANS lookups, and sub-expressions
condition     ::= expr [ op expr | BETWEEN expr AND expr | LIKE | MATCHES | CONTAINS | ICONTAINS ]
                  combined with AND, OR, NOT, ( )
```

### JOIN / TRANS grammar summary

```
JOIN | TRANS <foreignFile>
  ON <expr>
  [MATCH <foreignField>]
  [BRING <field> [, <field> …] | BRING *]
  [USING EQ | LIKE | ILIKE | CONTAINS | ICONTAINS]
  [MULTI | ALL]
  [AS OF (@TX <n> | @TS "<date>")]
```

### DML summary

```
WRITE "<attrs|mvs,svs;>" ON <file>, "<id>"
WRITEV "<value>" ON <file>, "<id>", <attr> [, <val>]
APPEND [VALUE | SUBVALUE] "<value>" TO <file>, "<id>" [, <attr> [, <val>]]
DELETE <file>, "<id>"
CREATE-FILE <file>
DEFINE MACRO <pattern> AS "<body>"
DROP MACRO <pattern>
LIST.FILES
LIST.ITEM <file> "<id>"
LIST.STATS
```

### Admin / maintenance summary

```
COMPACT TOMBSTONES [<file>]

TRUNCATE HISTORY BEFORE (@TX <n> | @TS "<date-or-datetime>") [<file>]

EXPORT HISTORY <file>

VACUUM DATABASE "<filename>" WITH BACKUP
VACUUM DATABASE "<filename>" WITHOUT BACKUP
```

`<filename>` must match the **exact** value shown in the `Database file` row of `LIST.STATS`.
`WITH BACKUP` renames the original to `<basename>-<yyyyMMdd-HHmmss>.db`; `WITHOUT BACKUP` discards it.

### Pseudo-column reference

| Column     | Normal mode                     | HISTORY mode                        | AS OF mode                       |
|------------|---------------------------------|-------------------------------------|----------------------------------|
| `@ID`      | Item ID                         | Item ID                             | Item ID                          |
| `@TX`      | Transaction of current revision | Transaction of this revision        | Transaction of snapshot revision |
| `@TS`      | Timestamp of current revision   | Timestamp of this revision          | Timestamp of snapshot revision   |
| `@DELETED` | Always `false`                  | `true` for tombstone revisions      | Always `false`                   |
| `@CURRENT` | Always `true`                   | `true` only for the latest revision | Always `true`                    |

### Value encoding (CLI and DML)

```
John Doe|Chicago,Naperville|150.00
         │        │
         │        └─ comma = Value Mark (multi-value within attribute 2)
         └─────────── pipe = Attribute Mark (attribute boundary)

555-1234;x12|555-9876
│       │
│       └─ semicolon = Sub-Value Mark (sub-value within value 1 of attribute 1)
└────────── pipe = next attribute
```

### Dot-addressing cheat sheet

| Syntax      | Result |
|-------------|--------|
| `FIELD`     | Entire attribute (scalar or multi-value list) |
| `FIELD.N`   | N-th value (1-based); `0` = count of values |
| `FIELD..M`  | M-th sub-value from every value (wildcard VM) |
| `FIELD.N.M` | M-th sub-value within value N; `.N.0` = count |
| `ALIAS.N`   | N-th column from a multi-field `JOIN BRING` result |
