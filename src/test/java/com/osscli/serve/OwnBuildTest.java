package com.osscli.serve;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OwnBuildTest {

    @Test
    @DisplayName("a jar that is still the one started from is not replaced")
    void theSameJarIsNotReplaced(@TempDir Path dir) throws Exception {
        Path jar = Files.writeString(dir.resolve("oss.jar"), "first build");

        assertFalse(OwnBuild.of(jar).replaced());
    }

    @Test
    @DisplayName("an upgrade that removes the build's directory is noticed")
    void aRemovedJarIsReplaced(@TempDir Path dir) throws Exception {
        Path jar = Files.writeString(dir.resolve("oss.jar"), "first build");
        OwnBuild build = OwnBuild.of(jar);

        Files.delete(jar);

        assertTrue(build.replaced());
    }

    @Test
    @DisplayName("an upgrade that writes a new jar over the old one is noticed")
    void anOverwrittenJarIsReplaced(@TempDir Path dir) throws Exception {
        Path jar = Files.writeString(dir.resolve("oss.jar"), "first build");
        OwnBuild build = OwnBuild.of(jar);

        Files.writeString(jar, "the second build, longer");

        assertTrue(build.replaced());
    }

    @Test
    @DisplayName("a jar of the same size written later is still a different build")
    void aSameSizedLaterJarIsReplaced(@TempDir Path dir) throws Exception {
        Path jar = Files.writeString(dir.resolve("oss.jar"), "first build");
        OwnBuild build = OwnBuild.of(jar);

        Files.writeString(jar, "other build");
        Files.setLastModifiedTime(jar, FileTime.fromMillis(build.modified() + 60_000));

        assertTrue(build.replaced());
    }
}
