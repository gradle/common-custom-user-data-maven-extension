package com.gradle;

import com.gradle.CustomBuildScanEnhancements.SuspensionDetection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

// SIGSTOP freezes the Maven JVM the way a sleeping laptop does: every thread stops, and the wall clock keeps running
@EnabledOnOs({OS.LINUX, OS.MAC})
@Execution(ExecutionMode.CONCURRENT)
public class SuspensionDetectionIT {

    private static final Pattern SUSPENDED_LINE = Pattern.compile("The build process was suspended for (\\d+) ms");
    // Longer than the detection threshold plus one sample interval, so the delay always counts
    private static final long SUSPEND_MILLIS = 13_000;
    // Holds every environment variable that CiUtils.isCi reads, so keep the two in step
    private static final List<String> CI_VARIABLES = Arrays.asList(
        "CI", "JENKINS_URL", "HUDSON_URL", "TEAMCITY_VERSION", "CIRCLE_BUILD_URL", "bamboo_resultsUrl", "GITHUB_ACTIONS",
        "GITLAB_CI", "TRAVIS_JOB_ID", "BITRISE_BUILD_URL", "GO_SERVER_URL", "TF_BUILD", "BUILDKITE");

    @TempDir
    Path projectDir;

    private Path signals;
    private ProcessBuilder maven;

    @BeforeEach
    public void createProject() throws IOException {
        signals = projectDir.resolve("signals");
        Files.createDirectories(signals);
        write(".mvn/extensions.xml", String.join("\n",
            "<extensions>",
            "    <extension>",
            "        <groupId>com.gradle</groupId>",
            "        <artifactId>develocity-maven-extension</artifactId>",
            "        <version>2.6.1</version>",
            "    </extension>",
            "</extensions>",
            ""));
        write(".mvn/develocity.xml", String.join("\n",
            "<develocity>",
            "    <buildScan>",
            "        <publishing>",
            "            <onlyIf>false</onlyIf>",
            "        </publishing>",
            "    </buildScan>",
            "</develocity>",
            ""));
        write("pom.xml", String.join("\n",
            "<project>",
            "    <modelVersion>4.0.0</modelVersion>",
            "    <groupId>com.example</groupId>",
            "    <artifactId>suspended</artifactId>",
            "    <version>1.0</version>",
            "    <packaging>pom</packaging>",
            "    <build>",
            "        <plugins>",
            "            <plugin>",
            "                <artifactId>maven-antrun-plugin</artifactId>",
            "                <version>3.1.0</version>",
            "                <executions>",
            "                    <execution>",
            "                        <id>await-release</id>",
            "                        <phase>validate</phase>",
            "                        <goals><goal>run</goal></goals>",
            "                        <configuration>",
            "                            <target>",
            "                                <touch file=\"signals/started\"/>",
            "                                <waitfor maxwait=\"2\" maxwaitunit=\"minute\">",
            "                                    <available file=\"signals/release\"/>",
            "                                </waitfor>",
            "                            </target>",
            "                        </configuration>",
            "                    </execution>",
            "                </executions>",
            "            </plugin>",
            "        </plugins>",
            "    </build>",
            "</project>",
            ""));
    }

    @BeforeEach
    public void prepareLocalBuild() {
        Path mvn = Paths.get(System.getProperty("it.maven.home"), "bin", "mvn");
        maven = new ProcessBuilder(new ArrayList<>(Arrays.asList(mvn.toString(), "-B", "-X",
            "-Dmaven.ext.class.path=" + System.getProperty("it.extension.jar"),
            "validate")))
            .directory(projectDir.toFile())
            .redirectErrorStream(true)
            .redirectOutput(projectDir.resolve("build.log").toFile());
        // On CI, the environment of the test process includes CI variables
        maven.environment().keySet().removeAll(CI_VARIABLES);
        maven.environment().remove("DEVELOCITY_SUSPENSIONDETECTION_ENABLED");
    }

    @Test
    public void reportsTheSuspendedTime() throws Exception {
        assertSuspended(runSuspended());
    }

    @Test
    public void reportsNothingWhenTheBuildWasNotSuspended() throws Exception {
        Files.createFile(signals.resolve("release"));

        assertNotSuspended(awaitMaven(maven.start()));
    }

    @Test
    public void reportsNothingOnCi() throws Exception {
        maven.environment().put("CI", "true");

        assertNotSuspended(runSuspended());
    }

    @Test
    public void reportsNothingWhenTurnedOffBySystemProperty() throws Exception {
        maven.command().add("-Ddevelocity.suspensionDetection.enabled=false");

        assertNotSuspended(runSuspended());
    }

    @Test
    public void reportsNothingWhenTurnedOffByEnvironmentVariable() throws Exception {
        maven.environment().put("DEVELOCITY_SUSPENSIONDETECTION_ENABLED", "false");

        assertNotSuspended(runSuspended());
    }

    @Test
    public void reportsTheSuspendedTimeWhenTheSwitchHasAValueOtherThanFalse() throws Exception {
        maven.command().add("-Ddevelocity.suspensionDetection.enabled=no");

        assertSuspended(runSuspended());
    }

    private static void assertSuspended(String output) {
        Matcher matcher = SUSPENDED_LINE.matcher(output);
        assertTrue(matcher.find(), output);
        long suspendedMillis = Long.parseLong(matcher.group(1));
        long minimumMillis = SUSPEND_MILLIS - SuspensionDetection.SAMPLE_INTERVAL_MILLIS;
        assertTrue(suspendedMillis >= minimumMillis, "suspended for " + suspendedMillis + " ms, expected at least " + minimumMillis);
        assertFalse(matcher.find(), "reported more than once: " + output);
    }

    private static void assertNotSuspended(String output) {
        assertFalse(SUSPENDED_LINE.matcher(output).find(), output);
    }

    private String runSuspended() throws Exception {
        Process build = maven.start();
        awaitStarted(build);
        // bin/mvn execs the JVM, so this pid is the JVM running the build
        String pid = Long.toString(build.pid());

        signal("-STOP", pid);
        try {
            Thread.sleep(SUSPEND_MILLIS);
        } finally {
            signal("-CONT", pid);
        }

        Files.createFile(signals.resolve("release"));
        return awaitMaven(build);
    }

    private void awaitStarted(Process maven) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
        while (!Files.exists(signals.resolve("started"))) {
            if (!maven.isAlive()) {
                throw new AssertionError("The build finished before it reached the pause:\n" + readLog());
            }
            if (System.nanoTime() > deadline) {
                throw new TimeoutException("The build never reached the pause");
            }
            Thread.sleep(50);
        }
    }

    private String awaitMaven(Process maven) throws Exception {
        if (!maven.waitFor(2, TimeUnit.MINUTES)) {
            maven.destroyForcibly();
            throw new TimeoutException("The build did not finish:\n" + readLog());
        }
        String output = readLog();
        assertEquals(0, maven.exitValue(), output);
        return output;
    }

    private String readLog() throws IOException {
        return new String(Files.readAllBytes(projectDir.resolve("build.log")), StandardCharsets.UTF_8);
    }

    private static void signal(String signal, String pid) throws IOException, InterruptedException {
        Process kill = new ProcessBuilder("kill", signal, pid).inheritIO().start();
        assertEquals(0, kill.waitFor(), "kill " + signal + " " + pid);
    }

    private void write(String path, String content) throws IOException {
        Path file = projectDir.resolve(path);
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

}
