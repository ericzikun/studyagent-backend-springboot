package com.studyagent.service.application;

import com.studyagent.service.domain.file.File;
import com.studyagent.service.domain.file.FileDomainService;
import com.studyagent.service.domain.file.FileRepository;
import com.studyagent.service.domain.file.OssStorageService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class FileApplicationServiceTest {
    private final FileRepository files = mock(FileRepository.class);
    private final OssStorageService oss = mock(OssStorageService.class);
    private final FileApplicationService service = new FileApplicationService(files, new FileDomainService(), oss);

    @Test
    void anotherInstanceCanReadImmediatelyWithoutLocalFile(@TempDir Path dir) throws Exception {
        ReflectionTestUtils.setField(service, "uploadPath", dir.toString());
        when(oss.isEnabled()).thenReturn(true);
        when(oss.uploadFile(any(), anyString(), eq("a.txt"))).thenReturn("uploads/key");
        when(oss.formatVerlaStorageUri("uploads/key")).thenReturn("oss://bucket/uploads/key");
        when(oss.getObjectBytes("uploads/key")).thenReturn("hello".getBytes());
        when(files.save(any())).thenAnswer(inv -> {
            File f = inv.getArgument(0);
            assertThat(f.getOssKey()).isEqualTo("uploads/key");
            assertThat(f.getStoragePath()).isEqualTo("oss://bucket/uploads/key");
            assertThat(f.getStorageType()).isEqualTo(2);
            when(files.findByObjectId(f.getObjectId())).thenReturn(Optional.of(f));
            return f;
        });
        String id = service.uploadFile("aGVsbG8=", "a.txt");
        assertThat(dir).isEmptyDirectory();
        var other = new FileApplicationService(files, new FileDomainService(), oss);
        assertThat(other.exportFile(id)).isEqualTo("aGVsbG8=");
    }

    @Test
    void failedUploadNeverPublishesMetadata(@TempDir Path dir) {
        ReflectionTestUtils.setField(service, "uploadPath", dir.toString());
        when(oss.isEnabled()).thenReturn(true);
        assertThatThrownBy(() -> service.uploadFile("aGVsbG8=", "a.txt")).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(files);
    }

    @Test
    void legacyRowPrefersOssOverStaleLocalBytes(@TempDir Path dir) throws Exception {
        Path old = Files.writeString(dir.resolve("old"), "stale");
        when(oss.isEnabled()).thenReturn(true);
        when(oss.getObjectBytes("key")).thenReturn("current".getBytes());
        File f = File.builder().objectId("old").storagePath(old.toString()).ossKey("key").build();
        assertThat(service.loadFileContent(f).orElseThrow()).isEqualTo("current".getBytes());
    }
}
