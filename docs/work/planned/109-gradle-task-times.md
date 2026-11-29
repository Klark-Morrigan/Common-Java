# Gradle Task Times

Issue: [#109](https://github.com/Klark-Morrigan/Common-Java/issues/109)

- [Problem](#problem)
- [Solution approach](#solution-approach)
- [Design](#design)
  - [Where it lives](#where-it-lives)
  - [The writer](#the-writer)
  - [The record](#the-record)
  - [The reader](#the-reader)
  - [Groups](#groups)
  - [Invariants](#invariants)
- [Affected files](#affected-files)
- [Steps](#steps)
  - [1. A build records each task it ran, with its outcome and times](#1-a-build-records-each-task-it-ran-with-its-outcome-and-times)
  - [2. GateProject passes command-line arguments to the build](#2-gateproject-passes-command-line-arguments-to-the-build)
  - [3. The task-times record names the Gradle version, the build's start and the tasks asked for](#3-the-task-times-record-names-the-gradle-version-the-builds-start-and-the-tasks-asked-for)
  - [4. A task-times record that cannot be written is a warning, not a failed build](#4-a-task-times-record-that-cannot-be-written-is-a-warning-not-a-failed-build)
  - [5. A build reusing the configuration cache still records its task times](#5-a-build-reusing-the-configuration-cache-still-records-its-task-times)
  - [6. GateProject builds a subproject beside the root project](#6-gateproject-builds-a-subproject-beside-the-root-project)
  - [7. A build of several projects records each task once](#7-a-build-of-several-projects-records-each-task-once)
  - [8. Only the newest ten task-times records are kept](#8-only-the-newest-ten-task-times-records-are-kept)
  - [9. The conventions record every build's task times and print the newest with reportTaskTimes](#9-the-conventions-record-every-builds-task-times-and-print-the-newest-with-reporttasktimes)
  - [10. A build asking only for reportTaskTimes writes no record](#10-a-build-asking-only-for-reporttasktimes-writes-no-record)
  - [11. The task-times report sums the tasks by group](#11-the-task-times-report-sums-the-tasks-by-group)
  - [12. The task-times report compares the newest build with the one before](#12-the-task-times-report-compares-the-newest-build-with-the-one-before)

## Problem

A build applying the conventions keeps no record of how long each of its tasks took.
So nobody can say where a build's time went, or whether a change made a group of tasks faster,
without reading Gradle's HTML profile report by hand.

That report exists only for a build run with `--profile`.
One session measured a project's lint gates before and after a change to them:
it copied twenty task rows out of the report and added them up by hand to compare 59.1 s with 42.9 s.
Earlier in the same session it had broken a 261 s build down from the same kind of report:
tests, gates, coverage, compilation, Checkstyle.

A tool calling a build from outside has no `--profile` to pass in every case,
and no stable format to read when it can.
The figures have to come from the build itself, in a form a reader can rely on.

## Solution approach

| Option | Source, licence, pricing | Fit | Integration cost, security |
| --- | --- | --- | --- |
| Gradle's own task events: a build service registered with [`BuildEventsListenerRegistry.onTaskCompletion`](https://docs.gradle.org/current/javadoc/org/gradle/build/event/BuildEventsListenerRegistry.html) | First-party API, free | Each `TaskFinishEvent` carries the task's start and end times, so a service can write one row per task when the build ends. Works with the configuration cache | Two small scripts in the conventions, applied by every consumer. No new dependency |
| Reading Gradle's `--profile` HTML report | First-party output, free | Has every task's time already | The HTML is not a stable format, so a parser breaks when Gradle changes it, and the report needs the flag on every build |
| [Talaiot](https://plugins.gradle.org/plugin/io.github.cdsap.talaiot) | Open source, one maintainer, 2.0.x in 2025; licence not checked | Tracks task and build times; publishes to InfluxDB, Prometheus or a console bar chart | A third-party plugin in every consumer's build, with a service to send to for anything kept |
| [Develocity build scans](https://scans.gradle.com) | Closed source; free scans are published to Gradle's servers, private hosting is paid | Full task timeline and much more | Sends build data off the machine to a public link: ruled out for private builds |
| [gradle-profiler](https://github.com/gradle/gradle-profiler) | Open source, Apache-2.0, Gradle's own | Benchmarks repeated builds of a scenario | Answers "is this build faster", not "where did this build's time go" |

**Direction: build on Gradle's task events.**
A build service writes each task's time to a file under `build/reports/`,
and a Gradle task beside it reads the file, sums it by group and compares two runs.
It needs no flag, and it uses only the API Gradle documents for this.

## Design

### Where it lives

The writer and the reader are scripts in the conventions, which every consumer applies,
so a consumer's build both records its task times and reports them,
and anything outside the build reaches the report by running a task.

| Path | Holds |
| --- | --- |
| `gradle/tasks/diagnostics/record-task-times.gradle` | The writer |
| `gradle/tasks/diagnostics/report-task-times.gradle` | The reader: registers `reportTaskTimes` |
| `ci-smoke/src/test-gradle/tasks/diagnostics/record-task-times/` and `.../report-task-times/` | Their TestKit suites |

### The writer

Applied by `java-conventions.gradle`.

- A build service, `TaskTimesRecorder`, implements `OperationCompletionListener`
  and keeps one row per `TaskFinishEvent` in memory.
  Its `close()` writes the record when the build ends, on a configuration-cache hit as on a miss.
- The service is registered once per build through `gradle.sharedServices.registerIfAbsent`,
  and subscribed through `BuildEventsListenerRegistry.onTaskCompletion`.
  Applied by several projects of one build, the script registers and subscribes on its first application only,
  so each task is recorded once.
- The build's start is the earliest start among its task events.
  It holds however late Gradle creates the service, and on a configuration-cache hit as on a miss,
  since nothing is read while the build is configured.
  A script plugin cannot have the registry injected, so the script declares a small plugin class
  whose constructor takes it through `@Inject`, and applies that class.
  That injection inside an applied script is the plan's one untried part; the first step proves it.
- A build that ran no task, and a build whose requested tasks are only `reportTaskTimes`, write nothing,
  so reading the times never pushes the build being read out of the kept ten.

### The record

One tab-separated file per build, under the root project's `build/reports/task-times/`,
named for the build's start in UTC to the millisecond, so two builds in one second keep two records:
`20261129T101530123Z.tsv`.
The newest ten are kept; the writer deletes older ones.

| Line | Fields |
| --- | --- |
| First | `# gradle=<version> started=<ISO 8601 UTC> tasks=<requested task names, space-separated>` |
| Every other | `<task path>` `<outcome>` `<start ms>` `<end ms>`, start and end in milliseconds since the build started |

| Outcome | From the event's result |
| --- | --- |
| `executed` | succeeded, not up to date, not from the cache |
| `up-to-date` | succeeded and up to date |
| `from-cache` | succeeded and taken from the build cache |
| `skipped` | skipped, by `onlyIf` or for having no source |
| `failed` | failed |

Rows are in finish order.
A task's time is end minus start; tasks run in parallel overlap, so their times add up to more than the build's.

### The reader

`reportTaskTimes` reads the newest record, or the newest two, and prints at lifecycle level.

| Property | Default | Meaning |
| --- | --- | --- |
| `-PtaskTimesPrevious=true` | off | Compares the newest record with the one before it |
| `-PtaskTimesTop=<n>` | 15 | Tasks listed, longest first |

```text
Task times: build of 2026-11-29 10:15 UTC, Gradle 9.4.1, tasks: build
39 tasks: 21 executed, 7 up-to-date, 4 from-cache, 7 skipped; wall 233.4 s
Group     Tasks  Seconds
tests         2    140.9
gates        20     42.9
...
Seconds  Outcome   Task
  139.8  executed  :test
```

The wall time is the latest end minus the earliest start.

With `taskTimesPrevious`, each group row and each task row gains the older record's seconds and the change.
Rows run by the newest record's seconds, most first; a task only in the older record follows, by its older seconds.
A task in one record and not the other shows a dash for the missing side.
With one record only, the task prints it, says there is no earlier build to compare, and succeeds.
With no record, the task says so and succeeds: a missing record is not a broken build.
It is never up to date, since its whole question is the newest build.

### Groups

A task belongs to the first group its name matches:

| Group | Task name |
| --- | --- |
| `compile` | `compile*`, `process*Resources`, `classes`, `*Classes` |
| `tests` | `test`, `test*` |
| `gates` | `enforce*`, `verify*`, `checkstyle*`, `detekt*` |
| `coverage` | `jacoco*`, `coverage` |
| `packaging` | `jar`, `*Jar` |
| `other` | everything else |

The table is a named constant in the reader, so a new kind of task is one row.
`compile` comes first so `testClasses`, which also matches `test*`, counts as the compiling it is.

### Invariants

- The writer never fails the build: a write it cannot make is a warning naming the file, and the build's result stands.
- The writer reads nothing a task produces, so it adds no input or output to any task and changes no up-to-date check.
- The record holds task paths, outcomes and times only: no command line, no environment, no file contents.
- The reader writes nothing.
- Both scripts apply the helpers they use themselves, since each suite applies its script alone.

## Affected files

| File | Change |
| --- | --- |
| [README.md](../../../README.md) | The `gradle/tasks/diagnostics/` line, the fixture's own suite, and a Task times section the reader steps extend |
| [java-conventions.gradle](../../../gradle/java-conventions.gradle) | Applies the writer and the reader |
| [GateProject.java](../../../ci-smoke/src/test-gradle/support/GateProject.java) | Passes command-line arguments; builds a subproject beside the root |
| [cause-chain.gradle](../../../gradle/tasks/diagnostics/cause-chain.gradle) | Read only: the fixture's suite applies it as a script that registers nothing |
| [ci-smoke/build.gradle](../../../ci-smoke/build.gradle) | Read only: `verifyEveryGateHasASuite` holds the reader's suite to the reader's path |

New files:

- `gradle/tasks/diagnostics/record-task-times.gradle`, the writer
- `gradle/tasks/diagnostics/report-task-times.gradle`, the reader
- `ci-smoke/src/test-gradle/tasks/diagnostics/record-task-times/RecordTaskTimesIntegrationTests.java`
- `ci-smoke/src/test-gradle/tasks/diagnostics/report-task-times/ReportTaskTimesIntegrationTests.java`,
  with its record fixtures under `tsv/` beside it
- `ci-smoke/src/test-gradle/support/GateProjectIntegrationTests.java`

## Steps

Every step lands with its suite cases and leaves `README.md` true.
Each TestKit case runs a whole Gradle build, about 8 s, so a case's cost is counted in builds.
In the Groovy scripts, a returned or assigned expression that wraps opens a parenthesis on its first line:
Groovy ends a statement at a newline where the line is already complete.

### 1. A build records each task it ran, with its outcome and times

**Problem.**
A build keeps no record of how long each task took, so every figure is copied by hand out of a `--profile` report.
The writer also rests on the one part of the [Design](#the-writer) no build has tried:
`BuildEventsListenerRegistry` injected into a plugin class that an applied script declares.

**Solution.**
Add `gradle/tasks/diagnostics/record-task-times.gradle`, as [The writer](#the-writer) describes,
writing the rows of [The record](#the-record) and not yet its first line.

- `TaskTimesRecorder`, a build service implementing `OperationCompletionListener` and `AutoCloseable`,
  keeps one row per `TaskFinishEvent`: the task path, the outcome from the record's outcome table,
  and the event's start and end.
- `close()` takes the build's start as the earliest event start, as [The writer](#the-writer) says,
  and writes each row's times in milliseconds since then.
  It reads no start from a parameter: a parameter is stored with a cached configuration,
  so a later build would replay the first one's start.
- `close()` writes the rows in finish order to the root project's `build/reports/task-times/<start>.tsv`,
  and writes nothing when it kept no row.
- `TaskTimesPlugin`, declared in the script, takes the registry through an `@Inject` constructor,
  registers the service with `gradle.sharedServices.registerIfAbsent`
  and subscribes it with `onTaskCompletion`.
  The script applies the plugin to its project.
- README: the `gradle/tasks/diagnostics/` line also names the build's own task times.

The script is not applied by `java-conventions.gradle` yet; step 9 applies it with the reader.

If Gradle will not inject the registry into a class an applied script declares,
the fallback is an abstract holder class with an `@Inject` getter for the registry, built with `objects.newInstance`.
A precompiled plugin is no fallback:
consumers apply the conventions by path, with no `buildSrc` or included build to compile one in.
Neither are Gradle's older build listeners, which the configuration cache refuses.
If the holder fails too, the step stops and the Design is revisited.

```mermaid
sequenceDiagram
    participant gradleScript as record-task-times.gradle
    participant timesPlugin as TaskTimesPlugin
    participant listenerRegistry as BuildEventsListenerRegistry
    participant timesRecorder as TaskTimesRecorder
    participant recordFile as The record file
    gradleScript->>timesPlugin: applies it to the project
    listenerRegistry-->>timesPlugin: injected through the constructor
    timesPlugin->>timesRecorder: registers it once per build
    timesPlugin->>listenerRegistry: subscribes it with onTaskCompletion
    listenerRegistry->>timesRecorder: one TaskFinishEvent per task
    timesRecorder->>recordFile: writes the rows when the build ends
```

**Verification** (`RecordTaskTimesIntegrationTests.java`, new suite, budget 75 s for the whole suite):
the suite runs nine builds of about 8 s each; two cases run two builds.

- Given a project applying the writer and declaring a task `recordedWork` with one action,
  when an agent runs `gradlew recordedWork`,
  then `build/reports/task-times/` holds one record named like `20261129T101530123Z.tsv`,
  whose one row reads `:recordedWork` and `executed`, with a start of 0 and an end no earlier than its start.

**Test cases** (`RecordTaskTimesIntegrationTests.java`, integration, within the suite's 75 s):
each case declares the tasks it runs, as the [cause-chain suite](../../../ci-smoke/src/test-gradle/tasks/diagnostics/cause-chain/CauseChainIntegrationTests.java) does,
and reads the newest record from the case's own project folder.

- Given a task with a declared input and output, when it runs a second time with nothing changed,
  then its row reads `up-to-date`.
- Given `org.gradle.caching=true` in `gradle.properties` and a cacheable task whose output is deleted after a first run,
  when it runs again, then its row reads `from-cache`.
- Given a task with `onlyIf { false }`, when it is asked for, then its row reads `skipped`.
- Given a task whose action throws, when the build fails, then the record still holds its row, reading `failed`.
- Given a task that depends on another, when it runs, then the other's row comes first.
- Given a build script that throws after applying the writer, when the build fails while configured,
  then no record is written.

### 2. GateProject passes command-line arguments to the build

**Problem.**
`GateProject` runs a build with one argument, the task it asks for.
The writer's next cases need more:
two tasks in one build, `--configuration-cache`, and the reader's `-P` properties.

**Solution.**
`GateProject` gains `passingArguments(String...)`.
The arguments follow the requested task in the runner's arguments, in the order given.
Like the preamble, a second call adds to the first.
README: the [Testing the scripts](../../../README.md#testing-the-scripts) section says the fixture has a suite of its own under `support/`.

```mermaid
flowchart LR
    caseCode[A suite case] -->|"runningTask"| fixture[GateProject]
    caseCode -->|"passingArguments"| fixture
    fixture -->|"task, then the arguments"| runner[GradleRunner]
```

**Verification** (`GateProjectIntegrationTests.java`, new suite, budget 15 s for the whole suite):
one build, applying the cause-chain helper as a script that registers nothing.

- Given a case declaring a task that prints the project property `sample`,
  when it runs with `passingArguments("-Psample=passed")`,
  then the output holds `sample: passed`.

**Test cases**: the existing suites, unchanged, expected cost none.
Every case runs through the changed `createRunner`, so a broken argument list fails them all.

### 3. The task-times record names the Gradle version, the build's start and the tasks asked for

**Problem.**
A record of rows alone cannot say which build it came from,
so two records cannot be told apart without their file names, and the Gradle version is lost.

**Solution.**
The writer writes the first line of [The record](#the-record) above the rows.
The plugin hands the service the Gradle version and `gradle.startParameter.taskNames` as parameters.
Both are safe to store with a cached configuration:
a different Gradle version or different tasks start a new configuration.
The start is the one the file is named for, in ISO 8601 UTC.

```mermaid
flowchart LR
    timesPlugin[TaskTimesPlugin] -->|"Gradle version, requested tasks"| timesRecorder[TaskTimesRecorder]
    timesRecorder -->|"start from the earliest event"| headerLine[The record's first line]
    timesRecorder --> rows[The rows]
```

**Verification** (`RecordTaskTimesIntegrationTests.java`, one new case, expected cost 8 s): one build.

- Given a project applying the writer, when an agent runs `gradlew recordedWork`,
  then the record's first line reads `# gradle=<a version> started=<the file name's instant> tasks=recordedWork`.

**Test cases** (`RecordTaskTimesIntegrationTests.java`, integration, expected cost 8 s): one build.

- Given two tasks asked for with `passingArguments("secondWork")`, when the build runs,
  then the first line ends `tasks=recordedWork secondWork`.

### 4. A task-times record that cannot be written is a warning, not a failed build

**Problem.**
A write that fails in `close()` would fail a build whose tasks all passed,
which the [Invariants](#invariants) rule out.

**Solution.**
`close()` catches a failed write and logs a warning naming the file it could not write.
The build's result stands.

```mermaid
flowchart LR
    closeCall["close()"] --> writeRecord[Write the record]
    writeRecord -->|written| doneState[Build result stands]
    writeRecord -->|"I/O failure"| warning[Warning naming the file]
    warning --> doneState
```

**Verification** (`RecordTaskTimesIntegrationTests.java`, one new case, expected cost 8 s): one build.

- Given `build/reports/task-times` is a file rather than a folder,
  when an agent runs `gradlew recordedWork`,
  then the build succeeds and its output warns, naming `build/reports/task-times`.

**Test cases**: none beyond the verification.

### 5. A build reusing the configuration cache still records its task times

**Problem.**
No case runs the writer with the configuration cache.
A build reusing a stored configuration runs none of the script,
so a writer leaning on configuration-time state would write nothing, or a stale start.

**Solution.**
The cases below, and whatever fix they ask for.
Step 1 takes the build's start from the task events, and step 3 stores only what the cache key covers,
so no change is expected.
A problem the cache reports on the first run fails the build, since Gradle fails on cache problems by default.

```mermaid
sequenceDiagram
    participant agentShell as An agent
    participant gradleBuild as Gradle
    participant timesRecorder as TaskTimesRecorder
    agentShell->>gradleBuild: recordedWork, first run
    gradleBuild->>gradleBuild: stores the configuration
    gradleBuild->>timesRecorder: events, then close
    agentShell->>gradleBuild: recordedWork, second run
    gradleBuild->>gradleBuild: reuses the configuration, runs no script
    gradleBuild->>timesRecorder: new service, events, then close
```

**Verification** (`RecordTaskTimesIntegrationTests.java`, one new case, expected cost 16 s): two builds.

- Given `passingArguments("--configuration-cache")`, when an agent runs `gradlew recordedWork` twice,
  then the second run says it reused the configuration cache,
  and the folder holds a second record whose row reads `:recordedWork` with a start of 0.

**Test cases** (`RecordTaskTimesIntegrationTests.java`, integration, expected cost 16 s): two builds.

- Given a second run that reuses the configuration cache, when it ends,
  then its record's first line still ends `tasks=recordedWork`.

### 6. GateProject builds a subproject beside the root project

**Problem.**
`GateProject` writes a settings file naming the root project alone,
so no case can run a build of several projects.
A consumer applies the conventions in each of its projects.

**Solution.**
`GateProject` gains `includingSubproject(String name, String configuration)`.
The settings file then includes the subproject,
and `<name>/build.gradle` applies the gate's script followed by the configuration.
A second call includes a second subproject.

```mermaid
flowchart LR
    caseCode[A suite case] -->|"includingSubproject"| fixture[GateProject]
    fixture --> settingsFile["settings.gradle: include"]
    fixture --> subBuild["sub/build.gradle: the script, then the configuration"]
    fixture --> rootBuild["build.gradle: the script, then the configuration"]
```

**Verification** (`GateProjectIntegrationTests.java`, one new case, expected cost 8 s): one build.

- Given a subproject `sub` declaring a task `printWork` that prints `ran in sub`,
  when the case runs `:sub:printWork`,
  then the output holds `ran in sub`.

**Test cases**: the existing suites, unchanged, expected cost none.
A project with no subproject writes the same settings file as before.

### 7. A build of several projects records each task once

**Problem.**
The conventions apply the writer once per project, so the plugin would subscribe the service once per project.
Each task would then be written once for every project,
or a second `registerIfAbsent` would meet a service class compiled from another project's copy of the script.

**Solution.**
The script applies the plugin only on its first application in a build.
It marks the build with an extra property on `gradle`, and a later application returns before it registers anything.
The record still lands under the root project's `build/reports/`, as [The record](#the-record) says.

```mermaid
flowchart LR
    rootApply[Applied by the root project] --> firstCheck{"Build already marked?"}
    subApply[Applied by a subproject] --> firstCheck
    firstCheck -->|no| markBuild[Mark the build, apply TaskTimesPlugin]
    firstCheck -->|yes| skipApply[Return]
    markBuild --> timesRecorder[One TaskTimesRecorder]
```

**Verification** (`RecordTaskTimesIntegrationTests.java`, one new case, expected cost 8 s): one build.

- Given a root project and a subproject `sub` that both apply the writer and declare `recordedWork`,
  when an agent runs `gradlew recordedWork`,
  then one record holds `:recordedWork` and `:sub:recordedWork`, each once.

**Test cases** (`RecordTaskTimesIntegrationTests.java`, integration, expected cost 8 s): one build.

- Given only the subproject applies the writer, when its task runs,
  then the record lands under the root project's `build/reports/task-times/`.

### 8. Only the newest ten task-times records are kept

**Problem.**
The writer adds a record for every build and deletes none, so the folder grows without end.

**Solution.**
After writing its record, `close()` lists the folder's records and deletes all but the newest ten,
as [The record](#the-record) says.
Records sort by name, since the name is the build's start in UTC.
A file that is not named as a record is left alone.
A record it cannot delete is a warning, like a failed write.

```mermaid
flowchart LR
    closeCall["close()"] --> writeRecord[Write this build's record]
    writeRecord --> listRecords[List the records, newest first]
    listRecords --> deleteOld[Delete all after the tenth]
```

**Verification** (`RecordTaskTimesIntegrationTests.java`, one new case, expected cost 8 s): one build.

- Given ten records named for builds in 2020 already in the folder,
  when an agent runs `gradlew recordedWork`,
  then ten records remain: the new one and the nine newest of the old.

**Test cases** (`RecordTaskTimesIntegrationTests.java`, integration, expected cost 8 s): one build.

- Given ten old records and a `notes.txt` in the folder, when the build ends, then `notes.txt` is still there.

### 9. The conventions record every build's task times and print the newest with reportTaskTimes

**Problem.**
The records exist only in a project that applies the writer by hand,
and reading one still means opening a tab-separated file and adding up rows.

**Solution.**
Add `gradle/tasks/diagnostics/report-task-times.gradle`, registering `reportTaskTimes` as [The reader](#the-reader) describes,
less the groups and the comparison.

- It reads the newest record under the root project's `build/reports/task-times/` when it runs.
- It prints the title line, the counts by outcome with the wall time, and the tasks longest first,
  `-PtaskTimesTop` of them, at lifecycle level.
- With no record, it says so and succeeds.
- `outputs.upToDateWhen { false }`, as `reportAwtEnvironment` does, and it writes nothing.

`java-conventions.gradle` applies the writer and the reader beside `report-awt-environment.gradle`.
`ci-smoke` applies the conventions, so its own build fails when either apply line breaks.
README: a Task times section under [Gradle conventions](../../../README.md#gradle-conventions), with its index line,
saying what is recorded, where, that ten are kept, and how to run the report;
the conventions list names the task times beside the AWT probe.

```mermaid
flowchart LR
    subgraph conventions[java-conventions.gradle]
        writerScript[record-task-times.gradle]
        readerScript[report-task-times.gradle]
    end
    writerScript --> recordFolder[(build/reports/task-times)]
    recordFolder --> readerScript
    readerScript -->|"reportTaskTimes"| logLines[Title, counts, tasks longest first]
```

**Verification** (`ReportTaskTimesIntegrationTests.java`, new suite, budget 70 s for the whole suite):
the suite runs eight builds of about 8 s each, applying the reader alone over record fixtures.

- Given a record fixture of three tasks: `:test` executed for 10.0 s, `:compileJava` up to date for 2.0 s and `:jar` skipped,
  ending 12.5 s after the build's start,
  when an agent runs `gradlew reportTaskTimes`,
  then it prints `Task times: build of 2026-11-29 10:15 UTC, Gradle 9.4.1, tasks: build`,
  then `3 tasks: 1 executed, 1 up-to-date, 1 skipped; wall 12.5 s`,
  then `:test`, `:compileJava` and `:jar` in that order.

**Test cases** (`ReportTaskTimesIntegrationTests.java`, integration, within the suite's 70 s):
each case stages its records with `holdingFixture`.

- Given a record of sixteen tasks, when the report runs, then it lists fifteen.
- Given `-PtaskTimesTop=2`, when the report runs, then it lists the two longest tasks.
- Given two records, when the report runs, then it reads the one whose name is later.
- Given no `build/reports/task-times/` folder, when the report runs,
  then it says there is no record and the build succeeds.
- Given the report run a second time with nothing changed, when it runs, then it executes rather than being up to date.
- Given a record, when the report runs, then the folder holds the same files after as before.

### 10. A build asking only for reportTaskTimes writes no record

**Problem.**
Once the conventions apply the writer, running `reportTaskTimes` is itself a build the writer records.
Ten reads would push the build being read out of the kept ten.

**Solution.**
`close()` writes nothing when the requested tasks, from step 3's parameter, are `reportTaskTimes` alone,
as [The writer](#the-writer) says.
A build asking for `reportTaskTimes` and anything else is recorded.
README: the Task times section says reading the times is not recorded.

```mermaid
flowchart LR
    closeCall["close()"] --> onlyReport{"Only reportTaskTimes asked for?"}
    onlyReport -->|yes| skipWrite[Write nothing]
    onlyReport -->|no| writeRecord[Write the record and prune to ten]
```

**Verification** (`RecordTaskTimesIntegrationTests.java`, one new case, expected cost 8 s): one build.

- Given a project applying the writer and declaring a task named `reportTaskTimes`,
  when an agent runs `gradlew reportTaskTimes`,
  then no record is written.

**Test cases** (`RecordTaskTimesIntegrationTests.java`, integration, expected cost 8 s): one build.

- Given `reportTaskTimes` asked for with `passingArguments("recordedWork")`, when the build ends,
  then a record is written holding both tasks.

### 11. The task-times report sums the tasks by group

**Problem.**
The report lists tasks one by one,
so a question such as "how long did the gates take" is still answered by adding up rows by hand.

**Solution.**
The reader holds the table in [Groups](#groups) as one named constant,
and puts each task in the first group its name matches, the path's last segment.
It prints a `Group Tasks Seconds` table between the counts and the task rows,
each group's seconds being the sum of its tasks' times, most seconds first.
README: the Task times section says what the groups are and where the table lives.

```mermaid
flowchart LR
    recordRows[The newest record's rows] --> groupTable[Task-group table constant]
    groupTable -->|"first match by task name"| groupSums[Tasks and seconds per group]
    groupSums --> logLines[Group rows, most seconds first]
```

**Verification** (`ReportTaskTimesIntegrationTests.java`, one new case, expected cost 8 s): one build.

- Given a record holding a task of each group,
  when an agent runs `gradlew reportTaskTimes`,
  then a group table follows the counts, one row per group with its task count and seconds, most seconds first.

**Test cases** (`ReportTaskTimesIntegrationTests.java`, integration, expected cost 16 s): two builds.

- Given `:testClasses`, which two groups match, when the report runs, then it counts under `compile`, the first of them.
- Given `:sub:jar` and `:assemble`, when the report runs, then they count under `packaging` and `other`.

### 12. The task-times report compares the newest build with the one before

**Problem.**
Whether a change made a group of tasks faster is still a comparison of two reports by hand,
as [Problem](#problem) shows for the lint gates.

**Solution.**
With `-PtaskTimesPrevious=true` the reader reads the newest two records,
and each group row and task row gains the older record's seconds and the change, as [The reader](#the-reader) says.
A task in one record and not the other shows a dash for the missing side.
README: the Task times section names the property.

```mermaid
flowchart LR
    newerRecord[Newest record] --> compareRows[Match groups and tasks]
    olderRecord[The record before it] --> compareRows
    compareRows --> logLines["Rows with older seconds and the change, a dash where one side is missing"]
```

**Verification** (`ReportTaskTimesIntegrationTests.java`, one new case, expected cost 8 s): one build.

- Given an older and a newer record of the same tasks,
  when an agent runs `gradlew reportTaskTimes -PtaskTimesPrevious=true`,
  then each group row and each task row shows the newer seconds, the older seconds and the change.

**Test cases** (`ReportTaskTimesIntegrationTests.java`, integration, expected cost 40 s): five builds.

- Given a task only in the newer record, when the comparison runs, then its older side shows a dash.
- Given a task only in the older record, when the comparison runs,
  then its newer side shows a dash and it follows every task of the newer record.
- Given `:test` at 10.0 s newer and 2.0 s older, and `:jar` at 3.0 s newer and 30.0 s older,
  when the comparison runs, then `:test` comes first: rows run by the newer seconds.
- Given one record only, when the comparison runs,
  then it prints that record, says there is no earlier build to compare, and succeeds.
- Given two records and no `-PtaskTimesPrevious`, when the report runs, then its rows carry no older seconds.
