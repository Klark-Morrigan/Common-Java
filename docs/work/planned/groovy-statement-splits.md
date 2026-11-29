# Groovy Statement Splits

- [Problem](#problem)
  - [The two shapes](#the-two-shapes)
  - [What happened](#what-happened)
  - [Why the suites are not enough](#why-the-suites-are-not-enough)
- [Solution approach](#solution-approach)
  - [The trial](#the-trial)
  - [Which rules](#which-rules)
  - [Every repository's CI](#every-repositorys-ci)
- [Design](#design)
  - [Where it lives](#where-it-lives)
  - [What it reads](#what-it-reads)
  - [The value-only statement rule](#the-value-only-statement-rule)
  - [Findings and failure](#findings-and-failure)
  - [Allowances](#allowances)
  - [The CI step](#the-ci-step)
  - [Invariants](#invariants)

## Problem

Groovy ends a statement at a line break when the line so far is already a whole statement,
so a returned or assigned expression wrapped onto the next line is silently cut off.
The scripts under `gradle/` are laid out by hand, and nothing reports such a break:
the script compiles, and the gate it belongs to stops reporting.

### The two shapes

```groovy
// Returns null. The string below is a statement of its own that does nothing.
return
    "${sourceFile}:${lineNumber}: ${finding}"

// Assigns closing alone. The second line is a unary plus on a number.
position = closing < 0 ? length : closing
    + BLOCK_COMMENT_CLOSING.length()
```

Java reads both as one statement, which is why they look right to anyone used to Java.
In Groovy each wrapped expression needs an opening parenthesis on its first line,
or its operator at the end of the line above.

### What happened

A hand reformat of the gate scripts moved three returned strings onto the line after `return`:

- `describeUnreadableClass` in `class-file-scan.gradle` answered null for every unreadable class;
- `describeOpenClass` in `enforce-final-classes.gradle` answered null for every finding;
- the ordering violation in `enforce-methods-ordered-by-visibility.gradle` was never returned.

Three gates stopped reporting, and 18 TestKit cases failed.
The same reformat left two assignments in `source-scan.gradle` continued by a leading `+`.
No case failed on those, and they were found only by searching for the shape.

### Why the suites are not enough

The suites caught the three returns because each of those lines sat on a path a case asserts a message from.
A split on a path no case reads the result of passes every suite and ships:
the two assignments are the proof.
A consumer then inherits a gate that compiles, runs and finds nothing.

The break is visible in the text of the script, before anything runs.
Every repository built with Gradle lays out its own `.gradle` files by hand,
so the check belongs wherever those repositories' CI runs, not in Common-Java alone.

## Solution approach

| Option | Source, licence | Fit | Integration cost |
| --- | --- | --- | --- |
| [CodeNarc](https://codenarc.org/), with Gradle's built-in `codenarc` plugin | Open source, Apache-2.0; 3.x releases built for Groovy 4 | Its [`DeadCode`](https://codenarc.org/codenarc-rules-basic.html) rule flags a statement after a `return`, the first shape. A rule of its own, loaded from a Groovy script, flags the second. Its other rules find more defects of the same kind | A `CodeNarc` task, a ruleset, one rule script, and the CodeNarc artefacts from Maven Central |
| A text check in `ci-smoke/build.gradle`, beside the two `verify*` tasks | Built here | The first shape only | A pattern cannot see parentheses, so it cannot tell the second shape from a correct continuation |
| IntelliJ's [unreachable statement inspection](https://jetbrains.com/help/inspectopedia/GroovyUnreachableStatement.html) | Closed source, in the IDE | The first shape, in the editor only | Nothing runs in the build or CI, so it gates nothing |

**Recommendation: CodeNarc, with the defect-finding rulesets and one rule of its own,
run by every repository's Gradle CI.**

### The trial

A throwaway `CodeNarc` task in `ci-smoke`, since removed, read 59 scripts:
Common-Java's `gradle/` and `ci-smoke/`, the build scripts of two consumer repositories,
and a fixture holding both shapes, their correct forms, and a control.
Gradle 9.4.1 resolved CodeNarc from Maven Central, and it read every script plugin without a parse error.

- `DeadCode` flagged the split `return` and left `return (` ... `)` alone.
- A text pattern for a line opening with `+` or `-` flagged the split,
  but also the correct parenthesised form and 31 continuations inside open parentheses,
  where Groovy keeps reading. It was dropped.
- A rule loaded from a Groovy script file, flagging a statement that is only a value
  (a constant, a string, a variable, a signed value) anywhere but a block's last statement,
  flagged both forms of the split and the control, and nothing else in the 58 real scripts.
  A block's last statement is left alone, since a closure returns it: `sort { -it.durationMillis }` is correct.
  A first version, looking for a signed expression alone, missed `+ 2`: Groovy folds a signed number into a constant.

### Which rules

Two rules would leave out defects CodeNarc finds for free, and all of its rules would bury them.
The trial with every ruleset enabled raised about 3,800 findings.
Over 2,700 came from the `formatting`, `convention` and `groovyism` rulesets,
which ask for typed variables over `def`, spaces around map colons and no blank line opening a block:
the opposite of the house style, which the repositories' own gates hold.

The rulesets that find defects raised a handful, so the ruleset is those, less the rules that only fired wrongly:

| Rules | Findings in the 58 real scripts |
| --- | --- |
| `basic` | `DeadCode` none; `BitwiseOperatorInConditional` one, on a masked class-file read, which is no defect; `EmptyMethod` two, on a listener's empty callbacks |
| `unused` | `UnusedMethodParameter` two, on the same callbacks |
| `exceptions`, less `CatchThrowable` | none; the font probe catches `Throwable` on purpose |
| `AssignCollectionSort`, `AssignCollectionUnique` | one, a real defect: `failOnUnreadableClasses` sorted its caller's list in place. Fixed while trialling |
| The value-only statement rule | none |

`BitwiseOperatorInConditional`, `EmptyMethod` and `UnusedMethodParameter` are excluded;
the rest stay, so a repository passes on day one.

### Every repository's CI

The ruleset and the rule script live in Common-Java, beside the other lint gates.
A gate script applied by `java-conventions.gradle` runs CodeNarc over the project's own `.gradle` files,
read through `authored-files.gradle`, and joins `test` and `check` like every other gate,
so a local build fails where CI would.

[_ci-gradle.yml](../../../.github/workflows/_ci-gradle.yml), the reusable workflow every Gradle repository calls,
runs the gate as a step of its own before the build and tests,
so a split statement fails as a named check rather than inside the test run.
A caller whose build does not apply the conventions turns the step off with an input.

## Design

### Where it lives

| Path | Holds |
| --- | --- |
| `gradle/codenarc/gradle-script-rules.groovy` | The ruleset: the rules [Which rules](#which-rules) keeps, and the value-only statement rule |
| `gradle/codenarc/rules/ValueOnlyStatementRule.groovy` | The rule script, loaded by CodeNarc from the ruleset by path |
| `gradle/tasks/lint/scripts/enforce-gradle-script-rules.gradle` | The gate: registers `enforceGradleScriptRules` |
| `ci-smoke/src/test-gradle/tasks/lint/scripts/enforce-gradle-script-rules/` | Its TestKit suite and `.groovy.txt` fixtures |

The gate finds the ruleset relative to its own script, as `java-conventions.gradle` finds `checkstyle.xml`,
so it holds for every consumer checked out beside Common-Java.
The CodeNarc version is a named constant in the gate:
a release built for Groovy 4, the Groovy Gradle 9 runs.

### What it reads

Every authored `.gradle` file of the project, read through `createAuthoredFileTree`:
the root build and settings scripts, `gradle/**`, and any other the project keeps,
less the directories `authoredScanExcludedDirectoryNames` names, `build` and `.gradle` among them.
Kotlin build scripts (`.gradle.kts`) are out of scope: CodeNarc reads Groovy only.

A consumer needs no declaration: every Gradle repository writes its scripts by hand.

### The value-only statement rule

`ValueOnlyStatement`, priority 2.
It flags an expression statement whose whole expression is one of:

| Expression | Groovy's node |
| --- | --- |
| A literal: a number, string or boolean | `ConstantExpression` |
| A string with `${...}` in it | `GStringExpression` |
| A signed value: `+ x`, `- x` | `UnaryPlusExpression`, `UnaryMinusExpression` |
| A bare name | `VariableExpression` |

anywhere in a block but the block's last statement, which a closure returns.
A signed number literal reaches the rule as a constant, since Groovy folds the sign into it.

Its message: "A statement that is only a value does nothing: the line above may have ended the expression this line continues."

### Findings and failure

The CodeNarc task writes its XML report and never fails by itself.
The gate reads the report and fails through `failOnViolations`, as every other gate does,
one finding per line under the heading `Gradle script rules broken`:

```text
gradle/tasks/lint/class-file-scan.gradle:421: AssignCollectionSort - sort() mutates the original list, but the return value is being assigned
```

The path is relative to the project directory.
Any finding of any priority fails the build.

### Allowances

A rule a consumer cannot meet in one file is allowed there in its build, with its reason,
never with CodeNarc's inline `// codenarc-disable` comments,
since an allowance is a line a reviewer reads in the diff:

```groovy
enforceGradleScriptRules {
    allowRule rule: 'UnusedVariable', inFile: 'gradle/release.gradle', reason: 'read by the release workflow by name'
}
```

`inFile` is a project-relative glob.
`allowRule` refuses a key it does not take, and a rule the ruleset does not hold.
An allowance that matched no finding fails the build under its own heading, `Allowances that exempt nothing`,
as `enforceFinalClasses`' stale allowances do.

### The CI step

[_ci-gradle.yml](../../../.github/workflows/_ci-gradle.yml) gains:

| Input | Type | Default | Purpose |
| --- | --- | --- | --- |
| `lint-gradle-scripts` | boolean | `true` | Runs `enforceGradleScriptRules` as its own step |

The step, named `Lint Gradle scripts`, runs after Set up Gradle and before Build and test,
in the working directory, with the flags Build and test uses:
`./gradlew enforceGradleScriptRules --no-daemon --console=plain --warning-mode all --build-cache`.
The gate's stamp is cached, so Build and test, which runs it again through `test`, finds it up to date.

### Invariants

- The gate applies `lint-gate.gradle` and `authored-files.gradle` itself, since its suite applies it alone.
- `java-conventions.gradle` applies it, so `verifyConventionsWireEveryGate` holds it to `test` and `check`.
- The rule script is on no classpath but CodeNarc's: nothing else compiles or loads it.
- The ruleset holds no style rule. Style is the house gates' job, and a style rule here would fight them.
- A repository that applies the conventions passes the day the gate lands:
  the trial's 58 real scripts raised no finding the ruleset keeps, once `failOnUnreadableClasses` was fixed.
