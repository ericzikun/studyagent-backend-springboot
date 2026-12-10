package com.studyagent.service.application.demo.note;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class NoteBlogAudioCleanupServiceTest {

    @Test
    void cleanupKeepsOneDayFilesAndSkipsProtectedOrInFlight(@TempDir Path root) throws IOException {
        long now = System.currentTimeMillis();
        long day = 24L * 60L * 60L * 1000L;

        Path dir1 = Files.createDirectory(root.resolve("1"));
        Path old = Files.write(dir1.resolve("old.wav"), new byte[100]);
        Path recent = Files.write(dir1.resolve("recent.wav"), new byte[200]);
        Path staleTemp = Files.write(dir1.resolve("orphan.tmp"), new byte[10]);
        setModified(old, now - 2 * day);
        setModified(recent, now - 1_000L);
        setModified(staleTemp, now - 2L * 60L * 60L * 1000L);

        Path dir2 = Files.createDirectory(root.resolve("2"));
        Path old2 = Files.write(dir2.resolve("old2.wav"), new byte[50]);
        setModified(old2, now - 2 * day);

        Path dir3 = Files.createDirectory(root.resolve("3"));
        Path protectedFile = Files.write(dir3.resolve("protected.wav"), new byte[20]);
        setModified(protectedFile, now - 2 * day);

        Path dir4 = Files.createDirectory(root.resolve("4"));
        Path inFlightFile = Files.write(dir4.resolve("inflight.wav"), new byte[20]);
        setModified(inFlightFile, now - 2 * day);

        NoteBlogAudioCleanupService.CleanupResult result =
                NoteBlogAudioCleanupService.cleanupDirectory(
                        root,
                        Set.of(3L),
                        now - day,
                        now - 60L * 60L * 1000L,
                        id -> id == 4L);

        assertThat(result.files()).isEqualTo(3);
        assertThat(result.dirs()).isEqualTo(1);
        assertThat(Files.exists(old)).isFalse();
        assertThat(Files.exists(staleTemp)).isFalse();
        assertThat(Files.exists(recent)).isTrue();
        assertThat(Files.exists(dir2)).isFalse();
        assertThat(Files.exists(protectedFile)).isTrue();
        assertThat(Files.exists(inFlightFile)).isTrue();
    }

    private static void setModified(Path file, long millis) throws IOException {
        Files.setLastModifiedTime(file, FileTime.fromMillis(millis));
    }
}