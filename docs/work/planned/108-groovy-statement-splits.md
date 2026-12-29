# Groovy Statement Splits

Issue: [#108](https://github.com/Klark-Morrigan/Common-Java/issues/108)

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
- [Affected files](#affected-files)
- [Steps](#steps)
  - [1. A Gradle script whose return is split from its value fails the build](#1-a-gradle-script-whose-return-is-split-from-its-value-fails-the-build)
  - [2. A statement left holding only a value by a split line fails the build](#2-a-statement-left-holding-only-a-value-by-a-split-line-fails-the-build)
  - [3. A consumer allows one Gradle script rule in one file, with its reason](#3-a-consumer-allows-one-gradle-script-rule-in-one-file-with-its-reason)
  - [4. Common-Java's own build checks the conventions' Gradle scripts every consumer applies](#4-common-javas-own-build-checks-the-conventions-gradle-scripts-every-consumer-applies)
  - [5. Gradle CI runs the Gradle script rules as a step of its own before the build](#5-gradle-ci-runs-the-gradle-script-rules-as-a-step-of-its-own-before-the-build)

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

Common-Java's own build lives in `ci-smoke/`, so on its own the gate would read two scripts there,
and never the conventions in `../gradle/` that every consumer applies.
`ci-smoke/build.gradle` hands the gate that folder too:

```groovy
enforceGradleScriptRules {
    includeScriptsUnder '../gradle'
}
```

`includeScriptsUnder` takes a folder relative to the project directory and adds its `.gradle` files, read the same way.
A finding there names its path as written: `../gradle/tasks/lint/class-file-scan.gradle:421`.

### The value-only statement rule

`ValueOnlyStatement`, priority 2.
It flags an expression statement whose whole expression is one of:

| Expression | Groovy's node |
| --- | --- |
| A literal: a number, string or boolean | `ConstantExpression` |
| A string with `${...}` in it | `GStringExpression` |
| A signed value: `+ x`, `- x` | `UnaryPlusExpression`, `UnaryMinusExpression` |
| A bare name, outside a closure | `VariableExpression` |

anywhere in a block but the block's last statement, which a closure returns.
A signed number literal reaches the rule as a constant, since Groovy folds the sign into it.

Inside a closure a bare name is Gradle's own DSL:
`configurations {` with `shaded` and `bundled` on lines of their own declares two configurations by naming them.
So the rule leaves a bare name in a closure alone.
The splits it is for leave a literal or a signed value behind, which it still flags there.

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

## Affected files

| File | Change |
| --- | --- |
| [java-conventions.gradle](../../../gradle/java-conventions.gradle) | Applies the gate |
| [ci-smoke/build.gradle](../../../ci-smoke/build.gradle) | `testGradle`'s scripts-under-test input takes `.groovy` files; the gate reads `../gradle` too |
| [_ci-gradle.yml](../../../.github/workflows/_ci-gradle.yml) | The `lint-gradle-scripts` input and the `Lint Gradle scripts` step |
| [README.md](../../../README.md) | The gate's row and section, its allowances, and the new CI input |
| [lint-gate.gradle](../../../gradle/tasks/lint/lint-gate.gradle) | Read only: `installLintGate`, `failOnViolations`, `failOnViolationSections`, `failOnUnknownDeclarationKeys` |
| [authored-files.gradle](../../../gradle/tasks/lint/authored-files.gradle) | Read only: `createAuthoredFileTree` |
| [enforce-no-magic-literals-kotlin.gradle](../../../gradle/tasks/lint/literals/enforce-no-magic-literals-kotlin.gradle) | Read only: the shape for resolving a tool into a configuration of its own |
| [GateProject.java](../../../ci-smoke/src/test-gradle/support/GateProject.java) | Read only: the new suite drives the gate through it |

New files:

- `gradle/codenarc/gradle-script-rules.groovy` and `gradle/codenarc/rules/ValueOnlyStatementRule.groovy`
- `gradle/tasks/lint/scripts/enforce-gradle-script-rules.gradle`
- `ci-smoke/src/test-gradle/tasks/lint/scripts/enforce-gradle-script-rules/`:
  `EnforceGradleScriptRulesGateIntegrationTests.java` and its `groovy/*.groovy.txt` fixtures

## Steps

Every step updates README.md where its change makes it untrue,
and leaves Common-Java's own `build` in `ci-smoke/` passing.

### 1. A Gradle script whose return is split from its value fails the build

**Problem.**
Nothing in a build reads a Gradle script for a `return` cut off from its value,
so the split compiles and ships, as [What happened](#what-happened) shows.

**Solution.**

- `gradle/codenarc/gradle-script-rules.groovy` holds the CodeNarc rules [Which rules](#which-rules) keeps,
  in CodeNarc's Groovy ruleset form.
- `gradle/tasks/lint/scripts/enforce-gradle-script-rules.gradle` is the gate, laid out as [Where it lives](#where-it-lives) says.
  - It applies `lint-gate.gradle` and `authored-files.gradle` itself, per [Invariants](#invariants).
  - It resolves CodeNarc at the version constant into a configuration of its own,
    as `enforce-no-magic-literals-kotlin.gradle` does detekt.
  - It registers `enforceGradleScriptRules` as a task of Gradle's `CodeNarc` type,
    over the `.gradle` files [What it reads](#what-it-reads) names, with an XML report and `ignoreFailures` on.
  - Its last action reads the report and fails as [Findings and failure](#findings-and-failure) says.
  - `installLintGate` wires it into `test` and `check`.
- The gate does not apply the `codenarc` plugin.
  The plugin adds a `codenarc<SourceSet>` task to `check` for every source set,
  each reading a `config/codenarc/codenarc.xml` no consumer has.
- CodeNarc and the check on its report are one task.
  `verifyConventionsWireEveryGate` asks every task a lint script registers to sit under `test` and `check`,
  so a second task would have to be wired in as a gate of its own.
- `java-conventions.gradle` applies the gate in this step, between the `naming/` and `structure/` lines.
  `verifyConventionsWireEveryGate` fails a lint script the conventions leave out,
  so the gate cannot land without its apply line.
- `ci-smoke/build.gradle`: `testGradle`'s `scriptsUnderTest` input takes `**/*.groovy` too,
  so an edit to the ruleset re-runs the suites.
- README.md: `gradle/codenarc/` under What lives here,
  an `enforceGradleScriptRules` row in the Lint gates table,
  and a Gradle script rules section with its index line, saying what the gate reads and how it reports.

```mermaid
flowchart LR
    subgraph commonJava[Common-Java gradle]
        conventions[java-conventions.gradle]
        gateScript[enforce-gradle-script-rules.gradle]
        ruleset[gradle-script-rules.groovy]
    end
    conventions -->|applies| gateScript
    gateScript -->|registers| gateTask[enforceGradleScriptRules]
    lifecycle["test and check"] --> gateTask
    gateTask -->|reads| scripts["The project's authored .gradle files"]
    gateTask -->|config| ruleset
    gateTask -->|classpath| codenarcJar["CodeNarc, from Maven Central"]
    gateTask --> report[XML report]
    report --> verdict["failOnViolations: Gradle script rules broken"]
```

**Verification** (`EnforceGradleScriptRulesGateIntegrationTests`, within the suite's budget below):

- Given a project declaring Maven Central and holding `gradle/release.gradle`,
  whose closure puts `return` on line 2 and its GString on line 3,
  when `enforceGradleScriptRules` runs,
  then the gate fails,
  and its message holds `Gradle script rules broken:` over one line opening `gradle/release.gradle:3: DeadCode -`.

**Test cases** (`EnforceGradleScriptRulesGateIntegrationTests`, integration, new, budget 45 s):
five TestKit builds at up to 9 s each.
The first resolves CodeNarc from Maven Central into TestKit's Gradle home.

- Given the split `return` above, when the gate runs, then it fails with that one finding.
- Given the same closure written `return (` ... `)`, when the gate runs, then it passes.
- Given the split `return` in a file under `build/`, when the gate runs, then it passes:
  the file is not authored.
- Given `def sortedNames = names.sort()`, when the gate runs,
  then it fails with one finding naming `AssignCollectionSort`.
- Given an empty method, an unused parameter, a `catch (Throwable)` and a bitwise operator in a condition,
  when the gate runs, then it passes:
  each is a rule [Which rules](#which-rules) leaves out.

**Test cases** (Common-Java's own `build` in `ci-smoke/`, integration, existing, expected cost about 3 s):
one CodeNarc run over two scripts, and CodeNarc's download on a machine that has not resolved it.

- Given `ci-smoke/` applying `java-conventions.gradle`, when `build` runs,
  then `enforceGradleScriptRules` passes over `ci-smoke/build.gradle` and `ci-smoke/settings.gradle`.
- Given the same build, when `verifyConventionsWireEveryGate` runs,
  then it passes, with `enforceGradleScriptRules` under `test` and `check`.

### 2. A statement left holding only a value by a split line fails the build

**Problem.**
`DeadCode` sees only a statement after a `return`.
An assignment whose tail starts the next line, the second of [The two shapes](#the-two-shapes),
passes every CodeNarc rule the ruleset holds.

**Solution.**

- `gradle/codenarc/rules/ValueOnlyStatementRule.groovy` is the rule [The value-only statement rule](#the-value-only-statement-rule) specifies.
- The ruleset names the rule script by path.
  CodeNarc reads a `file:` path against the build's working directory, not the ruleset's folder,
  so the gate hands CodeNarc the ruleset as text, with the rule script's absolute path filled in.
  It finds the rule script beside the ruleset, relative to its own script, as it finds the ruleset.
- The rule has no suite of its own.
  A unit suite would need CodeNarc's test classes on a classpath,
  and [Invariants](#invariants) keeps the rule script off every classpath but CodeNarc's.
- README.md: the Gradle script rules section names the value-only statement rule and its message.

```mermaid
flowchart LR
    gateTask[enforceGradleScriptRules] -->|"fills in the rule script's path"| rulesetText[Ruleset text]
    ruleset[gradle-script-rules.groovy] --> rulesetText
    rulesetText -->|config| codeNarc[CodeNarc]
    codeNarc -->|loads by path| ruleScript[ValueOnlyStatementRule.groovy]
    codeNarc --> report[XML report]
```

**Verification** (`EnforceGradleScriptRulesGateIntegrationTests`, one new case, expected cost 8 s):
one TestKit build running CodeNarc.

- Given `gradle/source-scan.gradle`,
  whose closure assigns `closing < 0 ? length : closing` on line 3 and starts line 4 with `+ BLOCK_COMMENT_CLOSING.length()`,
  when `enforceGradleScriptRules` runs,
  then the gate fails with the one finding
  `gradle/source-scan.gradle:4: ValueOnlyStatement - A statement that is only a value does nothing: the line above may have ended the expression this line continues.`

**Test cases** (`EnforceGradleScriptRulesGateIntegrationTests`, two more new cases, expected cost 16 s):
two TestKit builds running CodeNarc.

- Given a method's block holding, before its last statement, a string, a GString, a bare name, `- x` and `+ 2`,
  when the gate runs, then it fails with one `ValueOnlyStatement` finding on each of those five lines.
- Given `sort { -it.durationMillis }`, a sum whose `+` ends its first line, a sum wrapped inside open parentheses,
  and `configurations {` holding `shaded` and `bundled` on lines of their own,
  when the gate runs, then it passes.

### 3. A consumer allows one Gradle script rule in one file, with its reason

**Problem.**
A consumer with a file one rule cannot fit has no way past the gate but rewriting the file,
or CodeNarc's inline comments, which [Allowances](#allowances) rules out.

**Solution.**

- The gate gains the `allowRule` declaration [Allowances](#allowances) specifies, taking `rule`, `inFile` and `reason`, all required.
  - `failOnUnknownDeclarationKeys` refuses a key it does not take, where it is written.
  - A missing `rule`, `inFile` or `reason` fails where it is written too.
  - A rule the ruleset does not hold fails once CodeNarc has run,
    checked against the rules its report lists,
    since only CodeNarc knows which rules a named ruleset holds.
- The gate drops each finding an allowance covers: the same rule, in a file its `inFile` glob matches.
- It fails through `failOnViolationSections`,
  with the stale allowances under `Allowances that exempt nothing`, as `enforceFinalClasses` does.
- `declareRuleSnapshot` makes the allowances an input, so adding one re-runs the gate.
- README.md: the Gradle script rules section shows `allowRule` and when an allowance fails the build.

```mermaid
flowchart LR
    consumerBuild["A consumer's build.gradle"] -->|allowRule| allowances[Allowances]
    report[XML report] --> findings[Findings]
    report --> ruleList[Rules the report lists]
    allowances --> matching["Match by rule and inFile glob"]
    findings --> matching
    ruleList -->|"unknown rule"| refusal[Fails naming the rule]
    matching -->|uncovered| brokenHeading["Gradle script rules broken"]
    matching -->|"matched nothing"| staleHeading["Allowances that exempt nothing"]
```

**Verification** (`EnforceGradleScriptRulesGateIntegrationTests`, one new case, expected cost 8 s):
one TestKit build running CodeNarc.

- Given `gradle/release.gradle` holding an unused variable,
  and the build declaring `allowRule rule: 'UnusedVariable', inFile: 'gradle/release.gradle', reason: 'read by the release workflow by name'`,
  when `enforceGradleScriptRules` runs,
  then the gate passes.

**Test cases** (`EnforceGradleScriptRulesGateIntegrationTests`, five more new cases, expected cost 34 s):
three TestKit builds running CodeNarc at about 8 s,
and two refused while the build is configured, at about 5 s, since CodeNarc never runs.

- Given that allowance and an unused variable in `gradle/other.gradle` too, when the gate runs,
  then it fails with one finding, in `gradle/other.gradle`.
- Given an allowance for `UnusedVariable` in a file with no unused variable, when the gate runs,
  then it fails with that allowance under `Allowances that exempt nothing`.
- Given an allowance naming `LineLength`, which the ruleset does not hold, when the gate runs,
  then it fails naming `LineLength`.
- Given an allowance spelt `inFiles:`, when the build is configured,
  then it fails naming `'inFiles'` and the keys `allowRule` takes.
- Given an allowance with no `reason`, when the build is configured, then it fails naming `reason`.

### 4. Common-Java's own build checks the conventions' Gradle scripts every consumer applies

**Problem.**
The gate reads the project's own folder, and Common-Java's project is `ci-smoke/`, which holds two scripts.
The scripts that broke, as [What happened](#what-happened) shows, sit in `../gradle/`,
so Common-Java's CI would never read them, and each consumer's would find them only once it applied them.

**Solution.**

- The gate gains the `includeScriptsUnder` declaration [What it reads](#what-it-reads) specifies.
  It takes one folder relative to the project directory, refuses one that does not exist where it is written,
  and adds the folder's `.gradle` files to the task's inputs, less the same excluded directory names.
- `ci-smoke/build.gradle` declares `includeScriptsUnder '../gradle'`.
- README.md: the Gradle script rules section shows `includeScriptsUnder` and says why Common-Java's own build declares it.

```mermaid
flowchart LR
    smokeBuild[ci-smoke/build.gradle] -->|"includeScriptsUnder '../gradle'"| gateTask[enforceGradleScriptRules]
    gateTask -->|reads| ownScripts["ci-smoke's own scripts"]
    gateTask -->|reads| conventions["../gradle/**/*.gradle"]
    gateTask --> verdict[Findings with paths as written]
```

**Verification** (`EnforceGradleScriptRulesGateIntegrationTests`, one new case, expected cost 8 s):
one TestKit build running CodeNarc.
The case drives a project in a `consumer` folder of its temporary directory,
so `holdingText('../shared/release.gradle', ...)` writes beside it.

- Given that project declaring `includeScriptsUnder '../shared'`,
  and `../shared/release.gradle` holding the split `return` of step 1,
  when `enforceGradleScriptRules` runs,
  then the gate fails with one line opening `../shared/release.gradle:3: DeadCode -`.

**Test cases** (`EnforceGradleScriptRulesGateIntegrationTests`, one more new case, expected cost 5 s):
refused while the build is configured, so CodeNarc never runs.

- Given `includeScriptsUnder '../missing'`, when the build is configured, then it fails naming `../missing`.

**Test cases** (Common-Java's own `build` in `ci-smoke/`, integration, existing, expected cost about 5 s):
one CodeNarc run over the conventions' scripts besides the two in `ci-smoke/`.

- Given `ci-smoke/build.gradle` declaring `includeScriptsUnder '../gradle'`, when `build` runs,
  then `enforceGradleScriptRules` passes; the verification above shows a folder declared this way is read.

### 5. Gradle CI runs the Gradle script rules as a step of its own before the build

**Problem.**
In CI the gate runs only inside Build and test,
so a split statement fails among the test failures rather than as a check of its own,
as [Every repository's CI](#every-repositorys-ci) wants.

**Solution.**

- `_ci-gradle.yml` gains the `lint-gradle-scripts` input and the `Lint Gradle scripts` step [The CI step](#the-ci-step) specifies.
  The step runs only when the input is true.
- `ci-gradle.yml` passes no value, so Common-Java's own run takes the default and runs the step in `ci-smoke/`.
- README.md: a `lint-gradle-scripts` row in the Reusable CI inputs table,
  and a bullet saying the step runs before Build and test and finds the gate up to date there.

```mermaid
flowchart LR
    setupGradle[Set up Gradle] --> inputCheck{"lint-gradle-scripts"}
    inputCheck -->|true| lintStep["Lint Gradle scripts: gradlew enforceGradleScriptRules"]
    inputCheck -->|false| buildStep[Build and test]
    lintStep --> buildStep
    buildStep -->|"through test"| gateTask["enforceGradleScriptRules, up to date"]
```

**Verification**
(actionlint in Common-Automation's reusable `ci-yaml.yml`, which Common-Java's `ci-yaml.yml` calls on every pull request,
and locally `scripts/run-lint-yaml-and-bash.sh`; existing check, expected cost: none, the same one run over the four workflows):

- Given `_ci-gradle.yml` with the new input and step, and `ci-gradle.yml` calling it by `./` path,
  when actionlint lints Common-Java's workflows,
  then it reports nothing:
  the step's `if:` reads a declared boolean input,
  and its `run:` passes the shellcheck actionlint runs on it.

No suite runs the workflow itself.
The pull request's own `ci-gradle` run is where the step is first seen.

**Test cases** (yamllint in the same `ci-yaml.yml` run, existing check, expected cost: none):

- Given the edited `_ci-gradle.yml`, when yamllint reads it with Common-Automation's shared config,
  then it reports nothing, no line running past 100 columns.
