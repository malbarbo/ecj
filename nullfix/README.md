# NullFix

Fixed-point inference of `@Nullable` declarations for the batch compiler of this repository
(ecj), by ecj's own annotation-based null analysis. The result is a nullness map of ecj:
which fields, parameters and returns really hold `null`. The map of the current source is in
`map/`. The commits of this fork use it to remove nulls that nothing uses, and their diff of
`map/` shows what each one changed.

## How it works

`run.sh <label> <max-rounds> <package>... | all` copies the batch compiler's `src`, puts
`@NonNullByDefault` on the named packages (`all` = every package under
`org.eclipse.jdt.internal.compiler`, the root one included), and runs
`src/nullfix/NullFix.java` on top of an ecj compiled from the same source, with
`-annotationpath eea`. `run.sh --map` does it for `all` in the two modes, the default one and
the one that annotates array components too, and replaces `map/`. It needs a JDK 25, which
`nix develop` gives, and about two minutes. Each round:

1. compiles the tree with `-warn:+nullAnnot(...)`, inside a `Compiler` subclass that sees
   each unit's problems while its bindings are still resolved;
   `+syntacticAnalysis` is on: a field tested against null is
   trusted in the next expression / statement, until a call — an option of THIS tool's
   compile, not a change to the analysed code. JDT never checks a `null` two conditionals
   deep against its target, so every such literal it did not report
   is handled as the `RequiredNonNullButProvidedNull` it misses (`NullFix.nestedNulls`;
   `probe-syn/` holds the reproducer and an AST lister of the sites);
2. resolves every warning that says "a position the default made `@NonNull` holds null"
   to a **position**: the top of a field / parameter / return / record component, an array
   level (`T @Nullable[]`, `T[] @Nullable[]`, `T @Nullable...`), the leaf
   (`@Nullable T[]`, `@Nullable T` for a type variable), or a type argument of a
   declaration, local variables included (`List<@Nullable X> xs`):
   - a value flowing into a declaration (`RequiredNonNullButProvided*`,
     `NullityMismatchingTypeAnnotation*`) -> the receiving position. Receiving positions are
     indexed per unit: arguments (a varargs element -> the element type; an anonymous
     class's constructor -> the super constructor it calls), field / local initializers,
     array initializers, assignments (`a[i] = v` -> the array's component), returns, and
     lambda bodies. A type-annotation mismatch is diffed structurally, both ways: positions
     the value makes nullable go on the receiver, positions the receiver requires nullable go
     on the value's declarations (type arguments are invariant);
   - a null comparison called redundant or always false (`RedundantNullCheck*`,
     `*ComparisonYieldsFalse`) -> the declaration the value comes from: a field, a
     parameter, a method's return, an array component, a for-each element (the
     collection's component or `Iterable` argument), and for a local every **reaching
     definition** (backwards to the first one that dominates the check, by conditional
     regions, plus later ones in an enclosing loop; a heuristic). Against a non-null
     *type* (`RedundantNullCheckAgainstNonNullType`) on a local -> the local's own type;
   - `UninitializedNonNullField` -> the field;
   - parameter overrides contradicting their supertype -> the overridden parameter;
   - an override returning `@Nullable` (`IllegalReturnNullityRedefinition`,
     `CannotImplementIncompatibleNullness`) -> every overridden source return; for a binary
     supertype whose return is (or contains) one of its type variables -> the type argument
     in the overriding class's `extends` / `implements` (or the diamond's target);
3. writes `@Nullable` there without moving any line: the import goes on the package line, so
   upstream line numbers hold.

**Generics.** A binary generic member reached through a declared type maps its type
variables through the supertypes: `list.add(null)` -> `List<@Nullable X> list`,
`map.put(k, null)` -> `Map<K, @Nullable V>`, `Function.apply` through the lambda's target.
A method type variable flows from the argument to the call's own receiver
(`Collections.unmodifiableMap`, `singletonList`, `Optional.ofNullable`,
`ExecutorService.submit(() -> ...)`).

**JDK contracts.** `eea/` holds external annotations, written for this project (signatures
only), for the JDK members that return `null` by contract over a class type variable:
`Map.get` / `remove` / `put` / `computeIfAbsent` (and the map classes overriding them),
`Queue` / `Deque` `poll` / `peek`, `Reference.get`, `ThreadLocal.get`, `Optional.orElse`,
`Class.getAnnotation`, `Diagnostic.getSource`. Without them `NonNullByDefault`'s type
arguments make `map.get(k) != null` read as redundant.

It stops when a round writes nothing.

## Output (`results/<label>/`)

- `nullable.tsv` — every position made `@Nullable`: round, kind (`field`, `param`,
  `return`, `component`; `local<>` / `field<>` / ... for a type argument of one; `super<>`
  for an `extends` / `implements` argument), declaration, file, line, the first warning
  that forced it and where it was reported.
- `dereferences.tsv` — at the fixed point, every place the code dereferences a value now
  known nullable without a check: the code's implicit "this is not null here" invariants
  (or real NPEs).
- `unresolved_sites.tsv` — every signal left without a position, with the reason.
- `ignored.tsv` — the null problems the tool does not act on, counted (unchecked conversions
  from unannotated JDK code, "can only be null" comparisons, ...).
- `rounds.tsv`, `signals.tsv`, `unresolved.tsv` (reasons, counted), `annotated.patch`.
- Provenance, for `src/nullfix/cascade.py`:
  - `facts.tsv` — ROOT facts per declaration (positions folded into their declaration):
    `null` (a null literal flows in), `check` (ecj called a direct null check on it
    redundant), `check-shared` (a redundant check on a value with several possible
    declarations), `uninit` (a constructor leaves the field null), `potential` / `type` (a
    nullable value from outside the source: the JDK, a local's null definition),
    `override-legacy`, `element` (an array slot flows in). Collected in every round: a
    declaration's own facts warn until the round that annotates it. The extra compile also
    looks behind casts, conditionals and a local's reaching definitions for a null literal
    (`null`) or an array slot (`element`) flowing into a nullable declaration, which no
    declaration carries (`c ? x : null`, `X x = null; ...; f(x)`, `(T) stack[p]`).
  - `edges.tsv` — declaration A makes declaration B nullable: from the warnings of every
    round, plus one extra compile over the fixed point that walks every flow (assignment,
    argument, return, initializer, override), warned or not.
  - `writes.tsv` — every write of a source field: where (`initializer`, `constructor` on
    `this`, `after-new` on a local whose reaching definitions all allocate, `method`) and
    the value (`null`, `new`, other).
  - `trust_edges.tsv` / `trust_facts.tsv` — what the analysis TRUSTS: every flow between
    declarations, nullable or not, and every array slot flowing into one.
    `@NonNullByDefault` takes an array component as non-null (`new T[n]` leaves it null), so
    a declaration whose writes come from a slot is non-null only on the analysis' word.

## Roots and cascades (`cascade.py results/<label>`)

A declaration is explained when it has a root fact or an edge from an explained one. A
root's CASCADE is how many declarations stop being explained without its facts.
`roots.tsv` lists every rooted declaration by family, cascade first. Families:

| family | means | cost of making it non-null |
|---|---|---|
| `check-only` | only direct null checks make it nullable | delete defensive checks (read: the value may be null where the analysis is blind) |
| `check-shared-only` | only checks on values with several sources, taken in a round that found nothing else | none: the map had to pick |
| `uninit:two-phase` | never null-written; written by constructors and right after `new` | pass the value to the constructor |
| `uninit:some-constructors` | written only by some constructors | write it in the others |
| `uninit:written-later` | written by a method later (a phase, a lazy cache) | real state |
| `uninit+check` | left null and tested | real state (lazy) |
| `uninit:never-written` | no source write (NLS `Messages`: reflection) | none |
| `null`, `null:one-site` | a null literal flows in | the sentinel is real |
| `jdk-override`, `outside-value` | from the JDK or a local's null | none here |
| `element` | an array slot flows in (and maybe checks) | read the array's protocol |

Two prefixes refine the families a behaviour-keeping edit can remove (`check-*`, `uninit*`):

- `fed:` — the roots no such edit can take (`null`, `element`, `jdk-override`, ...) explain the
  declaration anyway: removing its own facts removes nothing, unless the edit also cuts the
  edge that feeds it. The `fed_by` column names the nearest such roots, as
  `fact@site<-declaration` (`Initializer.block`: `null@Parser.java:3044<-Initializer#<init> block`).
- `slot:` — not fed, but through declarations the analysis calls non-null its values come from
  an array slot; `fed_by` names it (`DoStatement.action`: `element@Parser.java:8742`). Removable
  only with a proof that the slot is set.

A redundant check on a value with several sources (a local with several reaching
definitions, a conditional) needs only ONE of them nullable, so its findings wait for a
round that finds nothing else (by then another root has often made one source nullable) and
never mark a `static final` field with a non-null initializer while another source is left.

To test a prediction, run the inference with the root facts of some declarations dropped:
`NULLFIX_SUPPRESS=<file of declarations> run.sh <label> 60 all`. The outcome can differ a
little from the prediction, because a type-annotation mismatch can be resolved on either
side, and another order of the rounds picks the other one.

## Results

| source | `@Nullable` positions | in arrays mode |
|---|---|---|
| Eclipse `S4_40_0_M2` with the five first edits, which remove no null | 8504 | 11480 |
| this fork | 5785 | 8615 |

The annotated tree compiles with 0 errors.
