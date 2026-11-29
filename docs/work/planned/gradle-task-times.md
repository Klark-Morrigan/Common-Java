# Gradle Task Times

- [Problem](#problem)
- [Solution approach](#solution-approach)
- [Design](#design)
  - [Where it lives](#where-it-lives)
  - [The writer](#the-writer)
  - [The record](#the-record)
  - [The reader](#the-reader)
  - [Groups](#groups)
  - [Invariants](#invariants)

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
  A script plugin cannot have the registry injected, so the script declares a small plugin class
  whose constructor takes it through `@Inject`, and applies that class.
  That injection inside an applied script is the plan's one untried part; the first step proves it.
- A build that ran no task, and a build whose requested tasks are only `reportTaskTimes`, write nothing,
  so reading the times never pushes the build being read out of the kept ten.

### The record

One tab-separated file per build, under the root project's `build/reports/task-times/`,
named for the build's start in UTC: `20261129T101530Z.tsv`.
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

With `taskTimesPrevious`, each group row and each task row gains the older record's seconds and the change.
A task in one record and not the other shows a dash for the missing side.
With no record, the task says so and succeeds: a missing record is not a broken build.
It is never up to date, since its whole question is the newest build.

### Groups

A task belongs to the first group its name matches:

| Group | Task name |
| --- | --- |
| `tests` | `test`, `test*` |
| `gates` | `enforce*`, `verify*`, `checkstyle*`, `detekt*` |
| `coverage` | `jacoco*`, `coverage` |
| `compile` | `compile*`, `process*Resources`, `classes`, `*Classes` |
| `packaging` | `jar`, `*Jar` |
| `other` | everything else |

The table is a named constant in the reader, so a new kind of task is one row.

### Invariants

- The writer never fails the build: a write it cannot make is a warning naming the file, and the build's result stands.
- The writer reads nothing a task produces, so it adds no input or output to any task and changes no up-to-date check.
- The record holds task paths, outcomes and times only: no command line, no environment, no file contents.
- The reader writes nothing.
- Both scripts apply the helpers they use themselves, since each suite applies its script alone.
