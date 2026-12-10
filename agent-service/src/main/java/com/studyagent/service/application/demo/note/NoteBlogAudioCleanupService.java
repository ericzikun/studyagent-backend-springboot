package com.studyagent.service.application.demo.note;

import com.studyagent.service.domain.demo.note.repo.DemoNoteRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.function.LongPredicate;

/**
 * 本地播客音频保留策略。
 *
 * <p>播放走 OSS，本地 WAV 只是上传源和 OSS 失败时的兜底。默认只保留最近
 * 1 天；超过保留期的文件按 mtime 删除，避免一台机器无限堆积。若某篇播客的
 * manifest 仍引用本地 /v1/ 地址，或该会话正在合成，则整个目录跳过。
 */
@Slf4j
@Service
public class NoteBlogAudioCleanupService {

    private final NoteBlogTtsService tts;
    private final DemoNoteRepository repository;
    private final NoteBlogAudioProperties props;
    private final Counter deletedFiles;
    private final Counter deletedBytes;

    public NoteBlogAudioCleanupService(NoteBlogTtsService tts, DemoNoteRepository repository,
                                       NoteBlogAudioProperties props, MeterRegistry meterRegistry) {
        this.tts = tts;
        this.repository = repository;
        this.props = props;
        this.deletedFiles = Counter.builder("verla.note.blog.audio.cleanup.deleted.files")
                .description("本地播客音频清理删除的文件数")
                .register(meterRegistry);
        this.deletedBytes = Counter.builder("verla.note.blog.audio.cleanup.deleted.bytes")
                .description("本地播客音频清理释放的字节数")
                .register(meterRegistry);
    }

    @Scheduled(
            initialDelayString = "${verla.note.blog-audio.cleanup-initial-delay-ms:300000}",
            fixedDelayString = "${verla.note.blog-audio.cleanup-interval-ms:3600000}")
    public void scheduledCleanup() {
        try {
            CleanupResult result = cleanupNow();
            if (result.files() > 0 || result.dirs() > 0) {
                log.info("[note/blog-audio] local cleanup deleted files={} bytes={} dirs={} "
                                + "retentionDays={}",
                        result.files(), result.bytes(), result.dirs(),
                        Math.max(0, props.getLocalRetentionDays()));
            }
        } catch (Exception e) {
            log.warn("[note/blog-audio] local cleanup failed: {}", e.getMessage());
        }
    }

    /** 手动触发入口（运维/测试）；按当前配置清理一次。 */
    public CleanupResult cleanupNow() {
        if (!props.isLocalCleanupEnabled()) {
            return CleanupResult.EMPTY;
        }
        long now = System.currentTimeMillis();
        long retentionMillis = Math.max(0, props.getLocalRetentionDays()) * 24L * 60L * 60L * 1000L;
        long tempMillis = Math.max(1, props.getTempFileRetentionMinutes()) * 60L * 1000L;
        Set<Long> protectedIds = new HashSet<>(repository.findConversationIdsWithLocalBlogAudio());
        CleanupResult result = cleanupDirectory(
                tts.storageDir(),
                protectedIds,
                now - retentionMillis,
                now - tempMillis,
                tts::isConversationInFlight);
        if (result.files() > 0) {
            deletedFiles.increment(result.files());
            deletedBytes.increment(result.bytes());
        }
        return result;
    }

    /**
     * 纯文件系统清理，便于单测。
     *
     * @param root           音频缓存根目录
     * @param protectedIds   manifest 仍引用本地 URL 的会话 ID
     * @param cutoffMillis   普通文件早于该 mtime 删除
     * @param tempCutoffMillis .tmp 早于该 mtime 删除
     * @param inFlight       会话是否有合成任务在跑
     */
    static CleanupResult cleanupDirectory(Path root, Set<Long> protectedIds, long cutoffMillis,
                                         long tempCutoffMillis, LongPredicate inFlight) {
        if (root == null || !Files.isDirectory(root)) {
            return CleanupResult.EMPTY;
        }
        int[] totals = new int[2];
        long[] bytes = new long[1];
        try (DirectoryStream<Path> directories = Files.newDirectoryStream(root)) {
            for (Path dir : directories) {
                if (!Files.isDirectory(dir)) {
                    continue;
                }
                Long conversationId = parseConversationId(dir);
                if (conversationId == null || protectedIds.contains(conversationId)
                        || inFlight.test(conversationId)) {
                    continue;
                }
                Deleted deleted = deleteOldFiles(dir, cutoffMillis, tempCutoffMillis);
                totals[0] += deleted.files();
                bytes[0] += deleted.bytes();
                if (deleted.files() > 0 && isEmptyDirectory(dir)) {
                    try {
                        Files.deleteIfExists(dir);
                        totals[1] += 1;
                    } catch (IOException e) {
                        log.debug("[note/blog-audio] empty dir delete failed {}: {}",
                                dir, e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            log.warn("[note/blog-audio] cleanup scan failed {}: {}", root, e.getMessage());
        }
        return new CleanupResult(totals[0], bytes[0], totals[1]);
    }

    private static Deleted deleteOldFiles(Path dir, long cutoffMillis, long tempCutoffMillis) {
        int files = 0;
        long bytes = 0;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path file : entries) {
                if (!Files.isRegularFile(file)) {
                    continue;
                }
                long modified;
                try {
                    modified = Files.getLastModifiedTime(file).toMillis();
                } catch (IOException e) {
                    continue;
                }
                boolean stale = modified < cutoffMillis;
                boolean staleTemp = isTempFile(file) && modified < tempCutoffMillis;
                if (!stale && !staleTemp) {
                    continue;
                }
                long size = 0;
                try {
                    size = Files.size(file);
                    if (Files.deleteIfExists(file)) {
                        files += 1;
                        bytes += size;
                    }
                } catch (IOException e) {
                    log.debug("[note/blog-audio] cleanup file failed {}: {}", file, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.debug("[note/blog-audio] cleanup dir scan failed {}: {}", dir, e.getMessage());
        }
        return new Deleted(files, bytes);
    }

    private static boolean isTempFile(Path file) {
        return file.getFileName().toString().endsWith(".tmp");
    }

    private static boolean isEmptyDirectory(Path dir) {
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            return !entries.iterator().hasNext();
        } catch (IOException e) {
            return false;
        }
    }

    private static Long parseConversationId(Path dir) {
        try {
            return Long.parseLong(dir.getFileName().toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public record CleanupResult(int files, long bytes, int dirs) {
        static final CleanupResult EMPTY = new CleanupResult(0, 0, 0);
    }

    private record Deleted(int files, long bytes) {
    }
}