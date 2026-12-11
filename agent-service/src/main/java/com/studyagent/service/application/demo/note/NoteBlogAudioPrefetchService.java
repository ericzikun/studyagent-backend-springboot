package com.studyagent.service.application.demo.note;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.service.application.demo.DemoNoteService;
import com.studyagent.service.domain.demo.note.NoteConversation;
import com.studyagent.service.domain.file.OssStorageService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 播客音频预生成：extras 落库后异步合成 WAV、上传 OSS，并把 manifest 写回会话行。
 * <p>前端打开播客 tab 时直接播 OSS/签名 URL；合成失败只把状态置 FAILED，
 * 前端会回退到按需的 /blog/tts 接口，不影响笔记主流程。
 */
@Slf4j
@Service
public class NoteBlogAudioPrefetchService {

    private static final String OSS_PREFIX = "verla/v2/note-blog-audio";

    private final NoteBlogTtsService tts;
    private final OssStorageService oss;
    private final DemoNoteService demoNoteService;
    private final ObjectMapper objectMapper;
    private final NoteBlogAudioProperties props;
    private final ThreadPoolExecutor executor;
    /** 同一会话同一 blog 内容只允许一个任务并发跑。 */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final Counter prefetchRejected;

    public NoteBlogAudioPrefetchService(
            NoteBlogTtsService tts,
            OssStorageService oss,
            DemoNoteService demoNoteService,
            ObjectMapper objectMapper,
            NoteBlogAudioProperties props,
            MeterRegistry meterRegistry) {
        this.tts = tts;
        this.oss = oss;
        this.demoNoteService = demoNoteService;
        this.objectMapper = objectMapper;
        this.props = props;
        int workers = Math.max(1, props.getWorkerCount());
        int queueCapacity = Math.max(1, props.getQueueCapacity());
        this.executor = new ThreadPoolExecutor(
                workers, workers, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                runnable -> {
                    Thread thread = new Thread(runnable, "note-blog-audio");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        log.info("[note/blog-audio] prefetch executor workers={} queueCapacity={}",
                workers, queueCapacity);

        this.prefetchRejected = Counter.builder("verla.note.blog.prefetch.rejected")
                .description("预取队列拒绝新任务的次数")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.prefetch.active", executor,
                        pool -> pool.getActiveCount())
                .description("预取线程正在执行的任务数")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.prefetch.queue.size", executor,
                        pool -> pool.getQueue().size())
                .description("预取队列长度")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.prefetch.queue.remaining", executor,
                        pool -> pool.getQueue().remainingCapacity())
                .description("预取队列剩余容量")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.prefetch.inflight", inFlight,
                        set -> set.size())
                .description("进行中的预取任务数")
                .register(meterRegistry);
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    /** 进程崩溃/重启会丢内存队列，定时把长时间 PROCESSING 的行回收为 FAILED。 */
    @Scheduled(
            initialDelayString = "${verla.note.blog-audio.reaper-initial-delay-ms:60000}",
            fixedDelayString = "${verla.note.blog-audio.reaper-interval-ms:600000}")
    public void reapStaleProcessing() {
        try {
            int recovered = demoNoteService.failStaleBlogAudio(props.getStaleProcessingMinutes());
            if (recovered > 0) {
                log.warn("[note/blog-audio] reaped {} stale PROCESSING rows", recovered);
            }
        } catch (Exception e) {
            log.warn("[note/blog-audio] stale reaper failed: {}", e.getMessage());
        }
    }

    /** extras 事务提交后再起任务，避免后台线程读到未提交的 blog_md。 */
    public void schedule(NoteConversation conversation, String blogMd) {
        if (conversation == null || conversation.getId() == null
                || blogMd == null || blogMd.isBlank()) {
            return;
        }
        long demoId = conversation.getId();
        String sourceHash = sha256(blogMd);
        String key = demoId + ":" + sourceHash;
        if (!inFlight.add(key)) {
            return;
        }
        Runnable task = () -> {
            try {
                prefetch(demoId, sourceHash, blogMd, conversation.getClerkUserId());
            } finally {
                inFlight.remove(key);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            submit(task, key, demoId, sourceHash);
                        }
                    });
        } else {
            submit(task, key, demoId, sourceHash);
        }
    }

    private void submit(Runnable task, String key, long demoId, String sourceHash) {
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            inFlight.remove(key);
            prefetchRejected.increment();
            log.warn("[note/blog-audio] prefetch queue full demoId={} queueSize={}; "
                            + "falling back to on-demand TTS",
                    demoId, executor.getQueue().size());
            try {
                demoNoteService.markBlogAudioFailed(demoId, sourceHash, "prefetch_queue_full");
            } catch (Exception inner) {
                log.warn("[note/blog-audio] failed to persist queue-full status demoId={}", demoId);
            }
        }
    }

    private void prefetch(long demoId, String sourceHash, String blogMd, String userId) {
        try {
            if (!tts.isReady()) {
                demoNoteService.markBlogAudioFailed(demoId, sourceHash, "tts unavailable");
                return;
            }
            NoteBlogTtsService.CachedPayload cached = tts.cache(demoId, blogMd, userId);
            // 先上传整轨 full.wav 到 OSS；前端优先播 fullUrl，分段仅用于段落高亮/时长对齐，
            // 无需串行上传几十个分段 WAV 到 OSS（可省下十余秒 IO）。仅当整轨未上传成功时才兜底上传分段。
            String fullUrl = uploadFileToOss(demoId, sourceHash, cached.fullFileName());
            if (fullUrl == null && cached.fullFileName() != null) {
                fullUrl = tts.signedUrl(demoId, cached.fullFileName());
            }
            boolean uploadSegmentsToOss = (fullUrl == null);
            List<Map<String, Object>> segments = new ArrayList<>(cached.segments().size());
            for (NoteBlogTtsService.CachedSegment segment : cached.segments()) {
                String url = uploadSegmentsToOss ? uploadToOss(demoId, sourceHash, segment) : null;
                if (url == null) {
                    url = tts.signedUrl(demoId, segment.fileName());
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("index", segment.index());
                item.put("paragraphIndex", segment.paragraphIndex());
                item.put("text", segment.text());
                item.put("url", url);
                item.put("durationMs", segment.durationMs());
                if (segment.speaker() != null) {
                    item.put("speaker", segment.speaker());
                }
                segments.add(item);
            }
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("status", "READY");
            manifest.put("voice", cached.voice());
            manifest.put("totalDurationMs", cached.totalDurationMs());
            manifest.put("fullUrl", fullUrl);
            manifest.put("sourceHash", sourceHash);
            manifest.put("segments", segments);
            demoNoteService.markBlogAudioReady(
                    demoId, sourceHash, objectMapper.writeValueAsString(manifest));
            log.info("[note/blog-audio] ready demoId={} segments={} totalMs={}",
                    demoId, segments.size(), cached.totalDurationMs());
        } catch (Exception e) {
            log.warn("[note/blog-audio] prefetch failed demoId={}: {}", demoId, e.getMessage());
            try {
                demoNoteService.markBlogAudioFailed(demoId, sourceHash, e.getMessage());
            } catch (Exception inner) {
                log.warn("[note/blog-audio] failed to persist FAILED status demoId={}", demoId);
            }
        }
    }

    /** 上传单段 WAV；OSS 未启用或失败时返回 null，由调用方退回本地签名 URL。 */
    private String uploadToOss(long demoId, String sourceHash,
                               NoteBlogTtsService.CachedSegment segment) {
        return uploadFileToOss(demoId, sourceHash, segment.fileName());
    }

    private String uploadFileToOss(long demoId, String sourceHash, String fileName) {
        if (!oss.isEnabled() || fileName == null || fileName.isBlank()) {
            return null;
        }
        try {
            byte[] bytes = tts.readCached(demoId, fileName);
            String ossKey = OSS_PREFIX + "/" + demoId + "/" + sourceHash.substring(0, 16)
                    + "/" + fileName;
            if (!oss.putBytesAtKey(ossKey, bytes)) {
                return null;
            }
            return oss.getOssUrl(ossKey);
        } catch (Exception e) {
            log.warn("[note/blog-audio] OSS upload failed demoId={} file={}: {}",
                    demoId, fileName, e.getMessage());
            return null;
        }
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("sha-256 unavailable", e);
        }
    }
}
