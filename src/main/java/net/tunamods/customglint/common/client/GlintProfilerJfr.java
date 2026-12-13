package net.tunamods.customglint.common.client;

import jdk.jfr.Configuration;
import jdk.jfr.Recording;

import javax.annotation.Nullable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * A Java Flight Recorder recording of one scenario's measured frames, for {@code /glintprofile jfr}: the profile
 * report says how many KB a section allocates, a recording says which code allocated them. Allocation samples carry
 * their stack, at a high rate so a few hundred frames give a steady picture. Read with the JDK's {@code jfr} tool.
 */
final class GlintProfilerJfr {
    private GlintProfilerJfr() {}

    // Samples a second; JFR's own "profile" setting takes 300, too few to rank call sites over a two-second run.
    private static final String ALLOCATION_RATE = "10000/s";
    // "profile" samples each thread's stack every 10 ms, a few dozen per scenario, too few to say where a fraction of
    // a millisecond a frame goes.
    private static final String EXECUTION_PERIOD = "1 ms";

    static Path newRunDir() {
        return GlintProfilerClient.profileDir().resolve("jfr-" + GlintProfilerClient.stamp());
    }

    @Nullable
    static Recording start() {
        return start(true);
    }

    // The same events, kept in memory and never written: see GlintProfilerScreen.jfrHold.
    @Nullable
    static Recording hold() {
        return start(false);
    }

    @Nullable
    private static Recording start(boolean toDisk) {
        try {
            Recording r = new Recording(Configuration.getConfiguration("profile"));
            r.enable("jdk.ObjectAllocationSample").with("throttle", ALLOCATION_RATE).withStackTrace();
            r.enable("jdk.ExecutionSample").with("period", EXECUTION_PERIOD).withStackTrace();
            // A thread inside a native call (a GL call into the driver) is only in these samples, and "profile" takes
            // one every 20 ms, too few to show the time a draw or an upload spends in the driver.
            r.enable("jdk.NativeMethodSample").with("period", EXECUTION_PERIOD).withStackTrace();
            r.setToDisk(toDisk);
            r.start();
            return r;
        } catch (Exception | LinkageError e) {
            GlintProfilerClient.LOGGER.warn("[customglint] could not start a flight recording", e);
            GlintProfilerClient.say("No flight recording: " + e);
            return null;
        }
    }

    static void stop(Recording r, Path dir, String name) {
        try {
            r.stop();
            Files.createDirectories(dir);
            r.dump(dir.resolve(name + ".jfr"));
        } catch (Exception e) {
            GlintProfilerClient.LOGGER.warn("[customglint] could not write the flight recording for {}", name, e);
        } finally {
            r.close();
        }
    }

    static void discard(@Nullable Recording r) {
        if (r != null) r.close();
    }
}
