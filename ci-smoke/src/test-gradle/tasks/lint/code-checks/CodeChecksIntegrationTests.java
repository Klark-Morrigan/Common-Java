import org.gradle.testkit.runner.TaskOutcome;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

// Integration test for the switch a consumer turns the code checks off with, for a build compiling
// code it does not own - a port of another author's mod, say. Restyling that code to pass the checks
// would bury the port's own changes in its diff against upstream.
//
// The trailing-whitespace gate is the one driven here, on no ground other than that a violation of
// it is a single trailing space: what is being tested is the switch, not the rule.
class CodeChecksIntegrationTests {

    private static final GateUnderTest GATE =
        new GateUnderTest(
            "enforceNoTrailingWhitespace",
            "lint/code-checks");

    private static final String SAMPLE_PATH = GateProject.MAIN_JAVA_ROOT + "/Sample.java";
    private static final String SOURCE_WITH_TRAILING_SPACE = "class Sample { \n}\n";

    private static final String SWITCHES_THE_CODE_CHECKS_OFF = "ext.shouldCheckCode = false\n";

    @Nested
    class ShouldCheckCode {

        // Off is the exception a consumer states; a build that states nothing keeps every check.
        @Test
        void runsTheCodeChecksWhenTheBuildSetsNothing(@TempDir Path projectDir) {

            // ARRANGE
            var project = project(projectDir);

            // ACT
            project.runExpectingGateToFail();
        }

        @Test
        void skipsTheCodeChecksWhenTheBuildSwitchesThemOff(@TempDir Path projectDir) {

            // ARRANGE
            var expectedOutcome = TaskOutcome.SKIPPED;

            var project = project(projectDir)
                .withBuildPreamble(SWITCHES_THE_CODE_CHECKS_OFF);

            // ACT
            var actualResult = project.runExpectingSuccess();

            // ASSERT
            assertThat(actualResult.task(GATE.taskPath()).getOutcome())
                .isEqualTo(expectedOutcome);
        }

        // Checkstyle is a code check too, though the conventions apply it as a plugin rather than a gate.
        @Test
        void skipsCheckstyleWhenTheBuildSwitchesTheCodeChecksOff(@TempDir Path projectDir) {

            // ARRANGE
            var expectedOutcome = TaskOutcome.SKIPPED;

            var project = project(projectDir)
                .withBuildPreamble("apply plugin: 'checkstyle'\n")
                .withBuildPreamble(SWITCHES_THE_CODE_CHECKS_OFF)
                .runningTask("checkstyleMain");

            // ACT
            var actualResult = project.runExpectingSuccess();

            // ASSERT
            assertThat(actualResult.task(":checkstyleMain").getOutcome())
                .isEqualTo(expectedOutcome);
        }
    }

    private static GateProject project(Path projectDir) {

        return GateProject
            .driving(GATE, projectDir)
            .applyingTheJavaPlugin()
            .holdingText(SAMPLE_PATH, SOURCE_WITH_TRAILING_SPACE);
    }
}
