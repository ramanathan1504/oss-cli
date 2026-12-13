package com.osscli.serve;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The jar this process was started from, as it was when it started.
 *
 * <p>A page that runs for weeks outlives the build it came from. An upgrade removes that build's
 * directory, and the page goes on answering from memory while every button fails, because each one
 * starts this same jar again and the jar is gone. Nothing connects "the page stopped working" to
 * "I upgraded yesterday". Noticing the jar has changed and stopping is what lets the service manager
 * start the new build in its place.
 */
record OwnBuild(Path jar, long size, long modified) {

    /** The running jar, or null when this is not running from one or it cannot be read. */
    static OwnBuild running() {
        try {
            Path jar = Path.of(OwnBuild.class
                    .getProtectionDomain()
                    .getCodeSource()
                    .getLocation()
                    .toURI());
            return jar.toString().endsWith(".jar") ? of(jar) : null;
        } catch (Exception e) {
            return null;
        }
    }

    static OwnBuild of(Path jar) throws IOException {
        return new OwnBuild(jar, Files.size(jar), Files.getLastModifiedTime(jar).toMillis());
    }

    /** Whether the jar is gone, or is no longer the file this process started from. */
    boolean replaced() {
        try {
            return Files.size(jar) != size || Files.getLastModifiedTime(jar).toMillis() != modified;
        } catch (IOException e) {
            return true;
        }
    }
}
