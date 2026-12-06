import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

// Drives the shared end-of-run test report through a real 'test' task: a project with one suite, the
// report attached to its test task, and the log the run prints. What is asserted is what a reader of
// a long CI log is handed at its bottom.
class ReportTestOutcomesIntegrationTests {

    private static final GateUnderTest GATE =
        new GateUnderTest(
            "test",
            "diagnostics/report-test-outcomes");

    private static final String SUITE_PATH = "src/test/java/SampleTests.java";

    // The JUnit stack the conventions pin, declared before the script is applied as a consumer's own
    // conventions would.
    private static final String JUNIT_PROJECT = "apply plugin: 'java'\n"
        + "repositories { mavenCentral() }\n"
        + "dependencies {\n"
        + "    testImplementation platform('org.junit:junit-bom:5.13.1')\n"
        + "    testImplementation 'org.junit.jupiter:junit-jupiter'\n"
        + "    testRuntimeOnly 'org.junit.platform:junit-platform-launcher'\n"
        + "}\n"
        + "test { useJUnitPlatform() }\n";

    private static final String REPORTED_TEST_TASK = "reportTestOutcomesOf(test)\n";
    private static final String PASSING_COUNT = "Tests: 1 total, 1 passed, 0 failed, 0 skipped";

    // How the count line names its task: bare after a run, and marked when the task ran no test.
    private static final String TASK_THAT_RAN = " (:test)";
    private static final String TASK_THAT_DID_NOT_RUN = " (:test, not run this build: counts of its last run)";

    // Turns the build cache on for the project alone, without a command-line flag.
    private static final String ENABLES_THE_BUILD_CACHE = "org.gradle.caching=true\n";

    private static GateProject projectHolding(Path projectDir, String suiteFixture) {

        return GateProject
            .driving(GATE, projectDir)
            .withBuildPreamble(JUNIT_PROJECT)
            .configuringTheGate(REPORTED_TEST_TASK)
            .holdingFixture(
                SUITE_PATH,
                "java/" + suiteFixture);
    }

    // The passing suite with a constant unique to this run, so its compiled class - which is what the
    // test task's cache key reads - cannot match one an earlier run left in the shared build cache.
    // A comment would not do: it changes the source but not the class.
    private static String readUniquePassingSuite() {

        var uniqueConstant = "    static final String RUN_ID = \"" + UUID.randomUUID() + "\";\n\n";

        return GateProject
            .loadFixture("java/all-passing")
            .replace("class SampleTests {\n", "class SampleTests {\n\n" + uniqueConstant);
    }

    private static GateProject cachingProjectHolding(Path projectDir, String suiteSource) {

        return GateProject
            .driving(GATE, projectDir)
            .withBuildPreamble(JUNIT_PROJECT)
            .configuringTheGate(REPORTED_TEST_TASK)
            .holdingText(SUITE_PATH, suiteSource)
            .holdingText("gradle.properties", ENABLES_THE_BUILD_CACHE);
    }

    @Nested
    class ReportTestOutcomesOf {

        @Test
        void listsTheLongestTestsOfAPassingRun(@TempDir Path projectDir) {

            // ARRANGE
            var expectedHeading = "Top 10 longest tests:";
            var expectedEntry = "SampleTests.passes()";
            var unexpectedHeading = "Failed tests";
            var project = projectHolding(projectDir, "all-passing");

            // ACT
            var actualResult = project.runExpectingGateToPass();

            // ASSERT
            assertThat(actualResult.getOutput())
                .contains(expectedHeading)
                .contains(expectedEntry)
                .doesNotContain(unexpectedHeading);
        }

        // The names first, numbered, then each one's trace under the same number, so a name picked
        // out of the list is looked up rather than searched for.
        @Test
        void relistsEachFailureByNameThenByTrace(@TempDir Path projectDir) {

            // ARRANGE
            var expectedList = "Failed tests (1):";
            var expectedEntry = " 1. SampleTests.fails()";
            var expectedDetails = "Failure details:";
            var expectedAssertion = "the sum ==> expected: <2> but was: <1>";
            var project = projectHolding(projectDir, "one-passing-one-failing");

            // ACT
            var actualResult = project.runExpectingGateToFail();

            // ASSERT
            assertThat(actualResult.getOutput())
                .contains(expectedList)
                .contains(expectedEntry)
                .contains(expectedDetails)
                .contains(expectedAssertion);
        }

        // The throwable a reader sees first often says nothing, so the chain is walked to the cause
        // that does.
        @Test
        void walksAFailureToItsLastCause(@TempDir Path projectDir) {

            // ARRANGE
            var expectedCause = "Caused by: java.io.IOException: the real fault";
            var project = projectHolding(projectDir, "failure-with-a-cause");

            // ACT
            var actualResult = project.runExpectingGateToFail();

            // ASSERT
            assertThat(actualResult.getOutput())
                .contains(expectedCause);
        }

        // Gradle prints its own count only when a test fails, so a green run would otherwise say
        // nothing about how many tests it ran.
        @Test
        void countsTheTestsOfAPassingRun(@TempDir Path projectDir) {

            // ARRANGE
            var expectedCount = PASSING_COUNT + TASK_THAT_RAN;
            var project = projectHolding(projectDir, "all-passing");

            // ACT
            var actualResult = project.runExpectingGateToPass();

            // ASSERT
            assertThat(actualResult.getOutput())
                .contains(expectedCount);
        }

        // An up-to-date test task runs no test, so the count is the one its last run stored, and the
        // line says so rather than pass it off as this build's.
        @Test
        void countsTheTestsOfAnUpToDateRun(@TempDir Path projectDir) {

            // ARRANGE
            var expectedOutcome = TaskOutcome.UP_TO_DATE;
            var expectedCount = PASSING_COUNT + TASK_THAT_DID_NOT_RUN;

            projectHolding(projectDir, "all-passing")
                .runExpectingGateToPass();

            var project = projectHolding(projectDir, "all-passing");

            // ACT
            var actualResult = project.runExpectingSuccess();

            // ASSERT
            assertThat(actualResult.task(GATE.taskPath()).getOutcome())
                .isEqualTo(expectedOutcome);

            assertThat(actualResult.getOutput())
                .contains(expectedCount);
        }

        // A fresh checkout gets the test task back from the build cache, and the count must come back
        // with it.
        @Test
        void countsTheTestsOfARunFromTheBuildCache(@TempDir Path projectDir) {

            // ARRANGE
            var expectedOutcome = TaskOutcome.FROM_CACHE;
            var expectedCount = PASSING_COUNT + TASK_THAT_DID_NOT_RUN;
            var uniqueSuite = readUniquePassingSuite();

            cachingProjectHolding(projectDir, uniqueSuite)
                .runExpectingGateToPass();

            GateProject.deleteBuildDirectory(projectDir);

            var project = cachingProjectHolding(projectDir, uniqueSuite);

            // ACT
            var actualResult = project.runExpectingSuccess();

            // ASSERT
            assertThat(actualResult.task(GATE.taskPath()).getOutcome())
                .isEqualTo(expectedOutcome);

            assertThat(actualResult.getOutput())
                .contains(expectedCount);
        }

        @Test
        void countsEachOutcomeOnItsOwn(@TempDir Path projectDir) {

            // ARRANGE
            var expectedCount = "Tests: 3 total, 1 passed, 1 failed, 1 skipped";
            var project = projectHolding(projectDir, "one-of-each-outcome");

            // ACT
            var actualResult = project.runExpectingGateToFail();

            // ASSERT
            assertThat(actualResult.getOutput())
                .contains(expectedCount);
        }

        // Last, so a reader or a tool that keeps only the tail of the log still has it.
        @Test
        void printsTheCountBelowTheFailures(@TempDir Path projectDir) {

            // ARRANGE
            var expectedDetails = "Failure details:";
            var expectedCount = "Tests: 2 total";
            var project = projectHolding(projectDir, "one-passing-one-failing");

            // ACT
            var actualResult = project.runExpectingGateToFail();

            // ASSERT
            var actualOutput = actualResult.getOutput();

            assertThat(actualOutput.indexOf(expectedCount))
                .isGreaterThan(actualOutput.indexOf(expectedDetails));
        }

        // A run dying on its environment fails every test with one fault, so the traces stop at ten
        // and the rest are counted rather than printed.
        @Test
        void capsTheTracesAtTenFailures(@TempDir Path projectDir) {

            // ARRANGE
            var expectedList = "Failed tests (12):";
            var expectedRemainder = "... and 2 more, in the task's HTML test report";
            var project = projectHolding(projectDir, "twelve-failing");

            // ACT
            var actualResult = project.runExpectingGateToFail();

            // ASSERT
            assertThat(actualResult.getOutput())
                .contains(expectedList)
                .contains(expectedRemainder);
        }
    }
}
