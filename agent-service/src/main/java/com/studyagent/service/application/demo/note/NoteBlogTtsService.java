package com.studyagent.service.application.demo.note;

import com.studyagent.service.application.verla.tts.VideoTutorTtsService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 博客语音：按自然段调用现有 CosyVoice（Java 直连）合成 WAV 片段，落本地缓存，
 * 返回带 HMAC 签名的音频 URL。PCM 为 24k/mono/s16le，时长按样本数计算。
 */
@Slf4j
@Service
public class NoteBlogTtsService {

    private static final Pattern IMAGE = Pattern.compile("!\\[[^\\]]*\\]\\([^)]*\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)\\]\\([^)]*\\)");
    private static final Pattern HTML = Pattern.compile("<[^>]+>");
    private static final Pattern MATH = Pattern.compile("\\$[^$]*\\$");
    private static final Pattern MARK = Pattern.compile("[#>*_`~]+");
    private static final Pattern LIST = Pattern.compile("(?m)^\\s*([-+*]|\\d+[.)])\\s+");
    private static final Pattern SPACES = Pattern.compile("[ \\t]+");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n\\s*\\n");
    private static final Pattern SENTENCE = Pattern.compile("(?<=[。！？!?；;])");
    private static final Pattern FILE_NAME = Pattern.compile("^[a-f0-9]{64}\\.wav$");
    /** 播客文稿的说话人标记：`**主持人**：……` / `**Host**: ...`。 */
    private static final Pattern SPEAKER_LINE =
            Pattern.compile("^\\s*\\*\\*([^*\\n]{1,24})\\*\\*\\s*[：:]\\s*(.+)$");

    private final VideoTutorTtsService tts;
    private final NoteBlogAudioProperties props;
    private com.studyagent.common.analytics.AnalyticsService analytics;

    @org.springframework.beans.factory.annotation.Autowired
    void setAnalytics(com.studyagent.common.analytics.AnalyticsService analytics) {
        this.analytics = analytics;
    }
    private final String secret;
    /**
     * 所有预生成/按需请求共享的合成池：以前每次 cache() 新建 4 线程，
     * 两个预生成任务叠加就是 8 路 CosyVoice 并发，且多副本还会翻倍。
     */
    private final ThreadPoolExecutor synthExecutor;
    /**
     * cache 编排线程：同一篇播客的分段提交/等待从调用线程（尤其是 on-demand HTTP 线程）
     * 挪到这里，HTTP 线程只做有界等待，不被几分钟的合成拖住。
     */
    private final ThreadPoolExecutor cacheExecutor;
    /** 同一会话 + 同一文稿只允许一个合成流程；预取/按需共享同一个结果。 */
    private final ConcurrentHashMap<String, CompletableFuture<CachedPayload>> cacheInFlight =
            new ConcurrentHashMap<>();
    /** 生效的合成并发；窗口大小按它计算。 */
    private final int synthConcurrency;
    private final MeterRegistry meterRegistry;
    private final Counter segmentRetries;
    private final Counter segmentFailures;
    private final Counter synthRejected;
    private final Counter cacheRejected;

    public NoteBlogTtsService(VideoTutorTtsService tts, NoteBlogAudioProperties props,
                              MeterRegistry meterRegistry) {
        this.tts = tts;
        this.props = props;
        this.meterRegistry = meterRegistry;
        this.secret = props.getSecret() == null || props.getSecret().isBlank()
                ? UUID.randomUUID().toString().replace("-", "")
                : props.getSecret().trim();
        if (props.isEnabled() && (props.getSecret() == null || props.getSecret().isBlank())) {
            log.warn("[note/blog-tts] secret is empty; using an ephemeral one (URLs invalid after restart)");
        }
        int configuredConcurrency = Math.max(1, props.getSynthConcurrency());
        int ttsConcurrency = tts.maxConcurrency();
        // 线程数超过 CosyVoice 槽位只会让多出来的任务在 tryAcquire 里空等；
        // 长段合成的耗时常超过槽位等待上限，最终会误报 "tts busy" 并取消整篇播客。
        int concurrency = resolveSynthConcurrency(configuredConcurrency, ttsConcurrency);
        this.synthConcurrency = concurrency;
        int queueCapacity = Math.max(1, props.getSynthQueueCapacity());
        this.synthExecutor = new ThreadPoolExecutor(
                concurrency, concurrency, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                runnable -> {
                    Thread thread = new Thread(runnable, "note-blog-tts");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        log.info("[note/blog-tts] synth executor concurrency={} (configured={} ttsGateway={}) "
                        + "queueCapacity={}",
                concurrency, configuredConcurrency, ttsConcurrency, queueCapacity);

        int cacheWorkers = Math.max(1, Math.max(props.getCacheWorkerCount(), props.getWorkerCount()));
        int cacheQueueCapacity = Math.max(1, props.getCacheQueueCapacity());
        this.cacheExecutor = new ThreadPoolExecutor(
                cacheWorkers, cacheWorkers, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(cacheQueueCapacity),
                runnable -> {
                    Thread thread = new Thread(runnable, "note-blog-cache");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
        log.info("[note/blog-tts] cache executor workers={} queueCapacity={} onDemandWait={}s",
                cacheWorkers, cacheQueueCapacity, Math.max(1, props.getOnDemandWaitSeconds()));

        this.segmentRetries = Counter.builder("verla.note.blog.tts.segment.retries")
                .description("单段合成进入重试的次数")
                .register(meterRegistry);
        this.segmentFailures = Counter.builder("verla.note.blog.tts.segment.failures")
                .description("单段合成最终失败的次数")
                .register(meterRegistry);
        this.synthRejected = Counter.builder("verla.note.blog.tts.synth.rejected")
                .description("合成队列拒绝 submit 的次数")
                .register(meterRegistry);
        this.cacheRejected = Counter.builder("verla.note.blog.tts.cache.rejected")
                .description("cache 编排队列拒绝新流程的次数")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.tts.synth.active", synthExecutor,
                        executor -> executor.getActiveCount())
                .description("合成线程池正在执行的任务数")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.tts.synth.queue.size", synthExecutor,
                        executor -> executor.getQueue().size())
                .description("合成线程池排队任务数")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.tts.synth.queue.remaining", synthExecutor,
                        executor -> executor.getQueue().remainingCapacity())
                .description("合成线程池剩余排队容量")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.tts.cache.active", cacheExecutor,
                        executor -> executor.getActiveCount())
                .description("cache 编排线程正在执行的任务数")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.tts.cache.queue.size", cacheExecutor,
                        executor -> executor.getQueue().size())
                .description("cache 编排队列长度")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.tts.cache.inflight", cacheInFlight,
                        map -> map.size())
                .description("进行中的播客合成流程数")
                .register(meterRegistry);
        Gauge.builder("verla.note.blog.tts.slots.available", tts,
                        VideoTutorTtsService::availableSlots)
                .description("CosyVoice 剩余并发槽位")
                .register(meterRegistry);
    }

    /** 合成线程不能超过 TTS 网关槽位；多出来的线程只会排队并触发 tts busy。 */
    static int resolveSynthConcurrency(int configured, int ttsGatewayConcurrency) {
        return Math.max(1, Math.min(configured, ttsGatewayConcurrency));
    }

    @PreDestroy
    public void shutdown() {
        synthExecutor.shutdownNow();
        cacheExecutor.shutdownNow();
    }

    public boolean isReady() {
        return props.isEnabled() && tts.isReady();
    }

    /** 该会话是否有合成流程在跑；本地清理必须避开正在读写的目录。 */
    public boolean isConversationInFlight(long conversationId) {
        String prefix = conversationId + ":";
        return cacheInFlight.keySet().stream().anyMatch(key -> key.startsWith(prefix));
    }

    public record Segment(int index, int paragraphIndex, String text, String url, long durationMs,
                          String speaker) {
    }

    /** 文稿里的一个说话回合；speaker 为空表示旧文章/无标记段落。 */
    record Turn(int paragraphIndex, String speaker, String text) {
    }

    /** fullUrl = 整篇拼接后的单轨 WAV；前端优先用它避免逐段切源造成卡顿/自动播放拦截。 */
    public record Payload(List<Segment> segments, long totalDurationMs, String voice,
                          String fullUrl) {
    }

    /** 本地缓存完成后的分段（fileName 用于 OSS 上传与本地签名 URL）。 */
    public record CachedSegment(int index, int paragraphIndex, String text, String fileName,
                                long durationMs, String speaker) {
    }

    public record CachedPayload(List<CachedSegment> segments, long totalDurationMs, String voice,
                                String fullFileName) {
    }

    public Payload synthesize(long conversationId, String blogMd) {
        return synthesize(conversationId, blogMd, null);
    }

    public Payload synthesize(long conversationId, String blogMd, String userId) {
        // 按需接口只做有界等待：合成流程在 cacheExecutor 里继续，HTTP 线程不被拖几分钟。
        CachedPayload cached = await(
                cacheFlow(conversationId, blogMd, userId),
                Math.max(1, props.getOnDemandWaitSeconds()));
        List<Segment> segments = new ArrayList<>(cached.segments().size());
        for (CachedSegment segment : cached.segments()) {
            segments.add(new Segment(
                    segment.index(), segment.paragraphIndex(), segment.text(),
                    signedUrl(conversationId, segment.fileName()), segment.durationMs(),
                    segment.speaker()));
        }
        String fullUrl = cached.fullFileName() == null
                ? null : signedUrl(conversationId, cached.fullFileName());
        log.info("[note/blog-tts] synthesized convId={} segments={} totalMs={} fullUrl={}",
                conversationId, segments.size(), cached.totalDurationMs(), fullUrl != null);
        return new Payload(segments, cached.totalDurationMs(), cached.voice(), fullUrl);
    }

    /**
     * 合成并落本地缓存（幂等：已存在的 sha 文件直接读时长）。
     * <p>预生成任务在后台线程调用它，再把 WAV 上传 OSS。
     */
    public CachedPayload cache(long conversationId, String blogMd) {
        return cache(conversationId, blogMd, null);
    }

    public CachedPayload cache(long conversationId, String blogMd, String userId) {
        return await(cacheFlow(conversationId, blogMd, userId), 0);
    }

    /**
     * 会话 + 文稿级的 single-flight：预取和按需同时请求同一篇播客时只跑一份合成，
     * 避免重复占用 TTS 槽位，也避免两个线程同时写同一批 WAV。
     */
    private CompletableFuture<CachedPayload> cacheFlow(long conversationId, String blogMd,
                                                       String userId) {
        String key = conversationId + ":" + sha256(blogMd);
        CompletableFuture<CachedPayload> existing = cacheInFlight.get(key);
        if (existing != null) {
            return existing;
        }

        CompletableFuture<CachedPayload> created = new CompletableFuture<>();
        existing = cacheInFlight.putIfAbsent(key, created);
        if (existing != null) {
            return existing;
        }

        try {
            cacheExecutor.execute(() -> {
                try {
                    created.complete(cacheInternal(conversationId, blogMd, userId));
                } catch (Throwable error) {
                    created.completeExceptionally(error);
                } finally {
                    cacheInFlight.remove(key, created);
                }
            });
        } catch (RejectedExecutionException e) {
            cacheRejected.increment();
            cacheInFlight.remove(key, created);
            created.completeExceptionally(new TtsUnavailable("语音合成队列繁忙，请稍后重试"));
        }
        return created;
    }

    static CachedPayload await(CompletableFuture<CachedPayload> future,
                               long timeoutSeconds) {
        try {
            return timeoutSeconds > 0
                    ? future.get(timeoutSeconds, TimeUnit.SECONDS)
                    : future.join();
        } catch (TimeoutException e) {
            // 合成过程仍在后台继续；下轮请求会命中同一 future 或已完成的分段缓存。
            throw new TtsUnavailable("语音合成正在进行，请稍后重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TtsUnavailable("语音合成被中断");
        } catch (CancellationException e) {
            throw new TtsUnavailable("语音合成已取消，请稍后重试");
        } catch (ExecutionException | CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TtsUnavailable) {
                throw (TtsUnavailable) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new TtsUnavailable("语音合成暂不可用，请稍后重试");
        }
    }

    private CachedPayload cacheInternal(long conversationId, String blogMd, String userId) {
        if (!isReady()) {
            throw new TtsUnavailable("语音服务暂不可用，请稍后重试");
        }
        List<Turn> turns = splitTurns(blogMd);
        if (turns.isEmpty()) {
            throw new TtsUnavailable("播客还没有可朗读的内容");
        }
        int sampleRate = tts.sampleRate();
        String hostVoice = blankToFallback(props.getHostVoice(), tts.voice());
        String guestVoice = blankToFallback(props.getGuestVoice(), hostVoice);

        Map<String, String> speakerVoices = new LinkedHashMap<>();
        boolean firstSpeakerAssigned = false;
        for (Turn turn : turns) {
            String speaker = turn.speaker();
            if (speaker == null || speakerVoices.containsKey(speaker)) {
                continue;
            }
            String role = speakerRole(speaker);
            String voice;
            if ("host".equals(role)) {
                voice = hostVoice;
            } else if ("guest".equals(role)) {
                voice = guestVoice;
            } else {
                // 自定义名字：第一人当主持、第二人当讲解，保证仍是一男一女
                voice = firstSpeakerAssigned ? guestVoice : hostVoice;
            }
            speakerVoices.put(speaker, voice);
            firstSpeakerAssigned = true;
        }

        Path dir = storageDir().resolve(String.valueOf(conversationId));
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new TtsUnavailable("语音缓存目录不可写");
        }

        List<String> chunkTexts = new ArrayList<>();
        List<Integer> chunkParagraphs = new ArrayList<>();
        List<String> chunkVoices = new ArrayList<>();
        List<String> chunkSpeakers = new ArrayList<>();
        List<String> fileNames = new ArrayList<>();
        LinkedHashSet<String> usedVoices = new LinkedHashSet<>();
        for (Turn turn : turns) {
            String voice = turn.speaker() == null
                    ? hostVoice
                    : speakerVoices.getOrDefault(turn.speaker(), hostVoice);
            usedVoices.add(voice);
            for (String chunk : chunkText(turn.text())) {
                if (chunkTexts.size() >= props.getMaxSegments()) {
                    break;
                }
                chunkTexts.add(chunk);
                chunkParagraphs.add(turn.paragraphIndex());
                chunkVoices.add(voice);
                chunkSpeakers.add(turn.speaker());
                fileNames.add(sha256(chunk + "|" + voice + "|" + sampleRate) + ".wav");
            }
            if (chunkTexts.size() >= props.getMaxSegments()) {
                break;
            }
        }

        long[] durations = new long[chunkTexts.size()];
        List<Integer> missing = new ArrayList<>();
        for (int i = 0; i < chunkTexts.size(); i += 1) {
            Path file = dir.resolve(fileNames.get(i));
            if (isValidWavFile(file)) {
                durations[i] = readDurationMs(file, sampleRate);
            } else {
                missing.add(i);
            }
        }
        if (!missing.isEmpty()) {
            synthesizeMissing(dir, fileNames, chunkTexts, chunkVoices, missing, durations,
                    sampleRate, conversationId, userId);
        }

        List<CachedSegment> segments = new ArrayList<>();
        for (int i = 0; i < chunkTexts.size(); i += 1) {
            segments.add(new CachedSegment(
                    i, chunkParagraphs.get(i), chunkTexts.get(i), fileNames.get(i), durations[i],
                    chunkSpeakers.get(i)));
        }
        if (segments.isEmpty()) {
            throw new TtsUnavailable("播客还没有可朗读的内容");
        }
        FullAudio full;
        try {
            full = buildFullAudio(dir, fileNames, sampleRate);
        } catch (IOException e) {
            log.warn("[note/blog-tts] full track build failed: {}", e.getMessage());
            throw new TtsUnavailable("语音合成失败，请稍后重试");
        }
        String voiceLabel = String.join("+", usedVoices);
        log.info("[note/blog-tts] voices convId={} voices={} speakers={}",
                conversationId, voiceLabel, speakerVoices.keySet());
        return new CachedPayload(segments, full.durationMs(), voiceLabel, full.fileName());
    }

    /**
     * 按窗口提交分段：一篇播客不要一次性把所有段塞进 synth 队列。
     * 单段失败时先等本窗口已提交的任务结束（成功分段已落盘），再整体失败，
     * 重试时可以直接复用这些缓存，而不是全部取消重来。
     */
    private void synthesizeMissing(Path dir, List<String> fileNames, List<String> chunkTexts,
                                   List<String> chunkVoices, List<Integer> missing,
                                   long[] durations, int sampleRate, long conversationId,
                                   String userId) {
        int windowSize = Math.max(1,
                synthConcurrency * Math.max(1, props.getSubmitWindowMultiplier()));
        // 一篇播客只在真正开始合成时上报一次，命中缓存不报；$insert_id 用会话 + 音频版本去重。
        AtomicBoolean started = new AtomicBoolean();
        String audioVersion = sha256(String.join("|", fileNames));
        for (int start = 0; start < missing.size(); start += windowSize) {
            int end = Math.min(missing.size(), start + windowSize);
            List<Future<Long>> futures = new ArrayList<>(end - start);
            List<Integer> indexes = new ArrayList<>(end - start);
            TtsUnavailable failure = null;
            try {
                for (int position = start; position < end; position += 1) {
                    int index = missing.get(position);
                    Path file = dir.resolve(fileNames.get(index));
                    String chunk = chunkTexts.get(index);
                    String voice = chunkVoices.get(index);
                    futures.add(submitSegment(
                            () -> {
                                if (userId != null && analytics != null
                                        && started.compareAndSet(false, true)) {
                                    analytics.capture(userId, "note:podcast:synthesis_started", Map.of(
                                            "user_id", userId,
                                            "note_conversation_id", conversationId,
                                            "audio_version", audioVersion,
                                            "subfeature", "podcast",
                                            "occurred_at", Instant.now().toString(),
                                            "$insert_id", "note-podcast:" + conversationId + ":" + audioVersion));
                                }
                                return synthesizeWithRetry(chunk, file, sampleRate, voice);
                            }));
                    indexes.add(index);
                }
            } catch (TtsUnavailable e) {
                failure = e;
            }

            for (int position = 0; position < futures.size(); position += 1) {
                try {
                    durations[indexes.get(position)] = futures.get(position).get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new TtsUnavailable("语音合成被中断");
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    TtsUnavailable segmentFailure = cause instanceof TtsUnavailable
                            ? (TtsUnavailable) cause
                            : new TtsUnavailable("语音合成失败，请稍后重试");
                    if (failure == null) {
                        failure = segmentFailure;
                    }
                    log.warn("[note/blog-tts] segment failed convId={} index={}: {}",
                            conversationId, indexes.get(position), segmentFailure.getMessage());
                }
            }

            if (failure != null) {
                log.warn("[note/blog-tts] synth stopped convId={} window={}-{}: {}",
                        conversationId, start, end - 1, failure.getMessage());
                throw failure;
            }
        }
    }

    /** 队列满时短暂退避再 submit；连续失败才把整篇播客判为繁忙。 */
    private Future<Long> submitSegment(Callable<Long> task) {
        int attempts = Math.max(1, props.getSubmitMaxAttempts());
        long backoff = Math.max(0L, props.getSubmitRetryBackoffMs());
        for (int attempt = 1; ; attempt += 1) {
            try {
                return synthExecutor.submit(task);
            } catch (RejectedExecutionException e) {
                synthRejected.increment();
                if (attempt >= attempts) {
                    throw new TtsUnavailable("语音合成队列繁忙，请稍后重试");
                }
                sleepOrInterrupt(backoff * attempt);
            }
        }
    }

    /** 单段合成按配置重试；文件写失败等不可重试错误直接抛出。 */
    private long synthesizeWithRetry(String text, Path file, int sampleRate, String voice) {
        int attempts = Math.max(1, props.getSegmentMaxAttempts());
        long backoff = Math.max(0L, props.getSegmentRetryBackoffMs());
        TtsUnavailable last = null;
        for (int attempt = 1; attempt <= attempts; attempt += 1) {
            try {
                return synthesizeToFile(text, file, sampleRate, voice);
            } catch (TtsUnavailable e) {
                last = e;
                if (!isRetryableSegmentFailure(e) || attempt >= attempts) {
                    break;
                }
                segmentRetries.increment();
                log.warn("[note/blog-tts] segment retry {}/{}: {}",
                        attempt + 1, attempts, e.getMessage());
                sleepOrInterrupt(backoff * attempt);
            }
        }
        segmentFailures.increment();
        throw last == null ? new TtsUnavailable("语音合成失败，请稍后重试") : last;
    }

    private static boolean isRetryableSegmentFailure(TtsUnavailable error) {
        String message = error.getMessage() == null ? "" : error.getMessage();
        // 本地缓存目录/文件写入失败重试通常无意义；TTS 传输、空音频、tts busy 可重试。
        return !message.contains("缓存写入失败");
    }

    private static void sleepOrInterrupt(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TtsUnavailable("语音合成被中断");
        }
    }

    private record FullAudio(String fileName, long durationMs) {
    }

    /**
     * 把所有分段拼成一条单轨 WAV：前端只切一次 src，拖动/连续播放没有段间空隙。
     * 每个分段首尾做 8ms 线性淡入淡出，消除 TTS 分段拼接处的爆音（“滋滋声”）。
     */
    private FullAudio buildFullAudio(Path dir, List<String> fileNames, int sampleRate)
            throws IOException {
        // 每个分段文件名已把音色算进哈希；整轨只需按分段列表+采样率区分。
        String fileName = sha256("full|" + String.join("|", fileNames)
                + "|" + sampleRate) + ".wav";
        Path full = dir.resolve(fileName);
        if (isValidWavFile(full)) {
            return new FullAudio(fileName, readDurationMs(full, sampleRate));
        }

        // 流式写入唯一临时文件并回写 WAV 头，避免把整轨几十 MB PCM 同时驻留堆内存；
        // 唯一文件名 + 原子替换同时避免并发 cache 流程互相覆盖同一个 .tmp。
        Path tmp = Files.createTempFile(dir, fileName + ".", ".tmp");
        long totalPcmBytes = 0;
        try {
            try (java.nio.channels.FileChannel out = java.nio.channels.FileChannel.open(
                    tmp,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    java.nio.file.StandardOpenOption.WRITE)) {
                out.write(ByteBuffer.wrap(new byte[44]));
                for (String name : fileNames) {
                    byte[] data = extractPcm(Files.readAllBytes(dir.resolve(name)));
                    fadeEdges(data, sampleRate);
                    ByteBuffer buf = ByteBuffer.wrap(data);
                    while (buf.hasRemaining()) {
                        out.write(buf);
                    }
                    totalPcmBytes += data.length;
                }
                if (totalPcmBytes == 0) {
                    throw new IOException("empty concatenated audio");
                }
                out.position(0);
                out.write(ByteBuffer.wrap(wavHeader((int) totalPcmBytes, sampleRate)));
            }
            moveAtomic(tmp, full);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 临时文件清理失败不影响主错误
            }
            throw e;
        }
        long durMs = durationMs((int) totalPcmBytes, sampleRate);
        log.info("[note/blog-tts] full track built file={} durationMs={}", fileName, durMs);
        return new FullAudio(fileName, durMs);
    }

    private static byte[] wavHeader(int pcmLength, int sampleRate) {
        int byteRate = sampleRate * 2;
        ByteBuffer buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + pcmLength);
        buf.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) 1);
        buf.putInt(sampleRate);
        buf.putInt(byteRate);
        buf.putShort((short) 2);
        buf.putShort((short) 16);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(pcmLength);
        return buf.array();
    }

    private static byte[] extractPcm(byte[] wavBytes) throws IOException {
        if (wavBytes.length < 12) {
            throw new IOException("invalid wav");
        }
        int pos = 12;
        while (pos + 8 <= wavBytes.length) {
            String id = new String(wavBytes, pos, 4, StandardCharsets.US_ASCII);
            int size = ByteBuffer.wrap(wavBytes, pos + 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).getInt();
            int dataStart = pos + 8;
            if ("data".equals(id)) {
                int end = Math.min(wavBytes.length, dataStart + size);
                return java.util.Arrays.copyOfRange(wavBytes, dataStart, end);
            }
            pos = dataStart + size + (size & 1);
        }
        throw new IOException("wav has no data chunk");
    }

    /** s16le mono：首尾各 8ms 线性淡入/淡出，抵消分段边界的硬切爆音。 */
    private static void fadeEdges(byte[] pcm, int sampleRate) {
        int samples = pcm.length / 2;
        int fade = Math.min(Math.round(sampleRate * 0.008f), samples / 2);
        if (fade <= 0) {
            return;
        }
        for (int i = 0; i < fade; i += 1) {
            double gain = i / (double) fade;
            scaleSample(pcm, i, gain);
            scaleSample(pcm, samples - 1 - i, gain);
        }
    }

    private static void scaleSample(byte[] pcm, int index, double gain) {
        int offset = index * 2;
        short value = (short) ((pcm[offset] & 0xff) | (pcm[offset + 1] << 8));
        int scaled = (int) Math.round(value * gain);
        scaled = Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, scaled));
        pcm[offset] = (byte) (scaled & 0xff);
        pcm[offset + 1] = (byte) ((scaled >> 8) & 0xff);
    }

    /** 读取已缓存的 WAV 字节（预生成任务上传 OSS 用）。 */
    public byte[] readCached(long conversationId, String fileName) throws IOException {
        Path file = resolveAudio(conversationId, fileName);
        if (file == null) {
            throw new IOException("cached audio missing: " + fileName);
        }
        return Files.readAllBytes(file);
    }

    public Path resolveAudio(long conversationId, String fileName) {
        if (!FILE_NAME.matcher(fileName == null ? "" : fileName).matches()) {
            return null;
        }
        Path file = storageDir().resolve(String.valueOf(conversationId)).resolve(fileName);
        return Files.isRegularFile(file) ? file : null;
    }

    public String signedUrl(long conversationId, String fileName) {
        long exp = Instant.now().getEpochSecond() + Math.max(60, props.getSignTtlSeconds());
        String signature = sign(conversationId + "/" + fileName + "/" + exp);
        return "/v1/demo/note/blog-audio/" + conversationId + "/" + fileName
                + "?exp=" + exp + "&sig=" + signature;
    }

    public boolean verify(long conversationId, String fileName, Long exp, String sig) {
        if (exp == null || sig == null || fileName == null) {
            return false;
        }
        if (Instant.now().getEpochSecond() > exp) {
            return false;
        }
        if (!FILE_NAME.matcher(fileName).matches()) {
            return false;
        }
        String expected = sign(conversationId + "/" + fileName + "/" + exp);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII),
                sig.getBytes(StandardCharsets.US_ASCII));
    }

    private long synthesizeToFile(String text, Path file, int sampleRate, String voice) {
        ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        try (VideoTutorTtsService.Stream stream = tts.openWithVoice(text, 1.0, voice)) {
            stream.writeTo(pcm);
        } catch (VideoTutorTtsService.TtsUnavailableException e) {
            throw new TtsUnavailable("语音合成失败：" + e.getMessage());
        } catch (Exception e) {
            log.warn("[note/blog-tts] synthesis failed: {}", e.getMessage());
            throw new TtsUnavailable("语音合成失败，请稍后重试");
        }
        byte[] raw = pcm.toByteArray();
        if (raw.length == 0) {
            throw new TtsUnavailable("语音合成返回空音频");
        }
        Path tmp = null;
        try {
            // 先写唯一临时文件再原子替换：并发/中断都不会留下半截 WAV 被当成缓存。
            tmp = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".tmp");
            Files.write(tmp, wav(raw, sampleRate));
            moveAtomic(tmp, file);
            tmp = null;
            try {
                Files.writeString(file.resolveSibling(file.getFileName() + ".txt"), text);
            } catch (IOException e) {
                log.debug("[note/blog-tts] sidecar write failed: {}", e.getMessage());
            }
        } catch (IOException e) {
            throw new TtsUnavailable("语音缓存写入失败");
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响合成结果
                }
            }
        }
        return durationMs(raw.length, sampleRate);
    }

    private static void moveAtomic(Path source, Path target) throws IOException {
        try {
            Files.move(source, target,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 只有完整 RIFF/WAVE 文件才算缓存命中；避免把中断写入的半截文件当成可播放音频。 */
    static boolean isValidWavFile(Path file) {
        try {
            if (!Files.isRegularFile(file) || !Files.isReadable(file) || Files.size(file) <= 44) {
                return false;
            }
            try (InputStream in = Files.newInputStream(file)) {
                byte[] header = in.readNBytes(12);
                return header.length == 12
                        && header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                        && header[8] == 'W' && header[9] == 'A' && header[10] == 'V' && header[11] == 'E';
            }
        } catch (IOException e) {
            return false;
        }
    }

    private long readDurationMs(Path file, int sampleRate) {
        try {
            long size = Files.size(file);
            return durationMs(Math.max(0, size - 44), sampleRate);
        } catch (IOException e) {
            return 0;
        }
    }

    private static long durationMs(long pcmBytes, int sampleRate) {
        return Math.round(pcmBytes * 1000.0 / (sampleRate * 2.0));
    }

    private static byte[] wav(byte[] pcm, int sampleRate) {
        ByteBuffer buffer = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(36 + pcm.length);
        buffer.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buffer.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(16);
        buffer.putShort((short) 1);
        buffer.putShort((short) 1);
        buffer.putInt(sampleRate);
        buffer.putInt(sampleRate * 2);
        buffer.putShort((short) 2);
        buffer.putShort((short) 16);
        buffer.put("data".getBytes(StandardCharsets.US_ASCII));
        buffer.putInt(pcm.length);
        buffer.put(pcm);
        return buffer.array();
    }

    private static String blankToFallback(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    /** 按标签识别角色；自定义名字返回 null，由调用方按出现顺序分配。 */
    static String speakerRole(String label) {
        if (label == null || label.isBlank()) {
            return null;
        }
        String lower = label.toLowerCase(Locale.ROOT);
        if (label.contains("主持") || lower.contains("host") || lower.contains("moderator")) {
            return "host";
        }
        if (label.contains("讲解") || label.contains("嘉賓") || label.contains("嘉宾")
                || lower.contains("guest") || lower.contains("explainer")
                || lower.contains("expert")) {
            return "guest";
        }
        return null;
    }

    /**
     * 把文稿切成说话回合。带 `**说话人**：` 的行各自成回合；没有标记的块
     * （旧文章、标题、过渡段）保留为 speaker=null，走默认音色，保证老会话可用。
     */
    static List<Turn> splitTurns(String markdown) {
        String body = markdown == null ? "" : markdown.replace("```", "\n");
        List<Turn> result = new ArrayList<>();
        int paragraphIndex = 0;
        for (String block : BLANK_LINES.split(body)) {
            String trimmed = block.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String pendingSpeaker = null;
            StringBuilder pending = new StringBuilder();
            for (String line : trimmed.split("\\R")) {
                Matcher matcher = SPEAKER_LINE.matcher(line);
                if (matcher.matches()) {
                    if (!pending.isEmpty()) {
                        result.add(new Turn(paragraphIndex, pendingSpeaker,
                                toSpoken(pending.toString())));
                        pending.setLength(0);
                    }
                    pendingSpeaker = matcher.group(1).trim();
                    pending.append(matcher.group(2));
                } else if (!line.isBlank()) {
                    if (!pending.isEmpty()) {
                        pending.append(' ');
                    }
                    pending.append(line);
                }
            }
            if (!pending.isEmpty()) {
                result.add(new Turn(paragraphIndex, pendingSpeaker, toSpoken(pending.toString())));
            }
            paragraphIndex += 1;
        }
        result.removeIf(turn -> turn.text().isBlank());
        return result;
    }

    private List<String> chunkText(String text) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String sentence : SENTENCE.split(text)) {
            if (current.length() > 0 && current.length() + sentence.length() > props.getMaxCharsPerSegment()) {
                chunks.add(current.toString().trim());
                current.setLength(0);
            }
            if (sentence.length() > props.getMaxCharsPerSegment()) {
                int offset = 0;
                while (offset < sentence.length()) {
                    int end = Math.min(offset + props.getMaxCharsPerSegment(), sentence.length());
                    chunks.add(sentence.substring(offset, end).trim());
                    offset = end;
                }
                continue;
            }
            current.append(sentence);
        }
        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }
        chunks.removeIf(String::isBlank);
        return chunks;
    }

    private static String toSpoken(String block) {
        String text = IMAGE.matcher(block).replaceAll(" ");
        text = LINK.matcher(text).replaceAll("$1");
        text = HTML.matcher(text).replaceAll(" ");
        text = MATH.matcher(text).replaceAll(" ");
        text = LIST.matcher(text).replaceAll("");
        text = MARK.matcher(text).replaceAll("");
        text = text.replace("|", " ");
        text = SPACES.matcher(text).replaceAll(" ");
        return text.replaceAll("\\s*\\n\\s*", "\n").trim();
    }

    public Path storageDir() {
        Path base = Paths.get(props.getDir());
        if (!base.isAbsolute()) {
            base = Paths.get(System.getProperty("user.dir")).resolve(base);
        }
        try {
            Files.createDirectories(base);
            return base;
        } catch (IOException e) {
            try {
                Path fallback = Files.createTempDirectory("note-blog-audio");
                log.warn("[note/blog-tts] cannot use {}; falling back to {}", base, fallback);
                return fallback;
            } catch (IOException ignored) {
                throw new TtsUnavailable("语音缓存目录不可写");
            }
        }
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("sign failed", e);
        }
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static final class TtsUnavailable extends RuntimeException {
        public TtsUnavailable(String message) {
            super(message);
        }
    }
}
