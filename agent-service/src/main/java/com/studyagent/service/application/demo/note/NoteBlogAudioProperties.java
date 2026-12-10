package com.studyagent.service.application.demo.note;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** 笔记博客语音的本地缓存与签名 URL 配置。 */
@Data
@Component
@ConfigurationProperties(prefix = "verla.note.blog-audio")
public class NoteBlogAudioProperties {

    private boolean enabled = true;

    /** 相对路径按进程工作目录解析；容器里就是 /app/storage/note_blog_audio。 */
    private String dir = "storage/note_blog_audio";

    /** 为空时启动随机生成（重启后旧 URL 失效，重新播放会重新签名）。 */
    private String secret = "";

    /** 签名有效期：默认 2 小时，覆盖一篇博客的连续播放。 */
    private int signTtlSeconds = 7200;

    /** 单篇博客最多合成多少段，避免异常长文打爆 TTS 网关（长版深度播客约 40-70 段）。 */
    private int maxSegments = 120;

    /** 单段朗读字数上限（CosyVoice 侧建议 <= 280）。 */
    private int maxCharsPerSegment = 260;

    /**
     * 播客主持人音色（女）。独立于 video-tutor 的 Theo/Nora，
     * 改播客音色不会影响白板老师。
     */
    private String hostVoice = "longanhuan_v3";

    /** 播客讲解人音色（男）。 */
    private String guestVoice = "longanzhi_v3";

    /** 预生成后台任务线程数；每个任务负责一篇博客的分段上传。 */
    private int workerCount = 2;

    /** 预生成任务队列容量；满了直接置 FAILED，交给前端按需合成兜底。 */
    private int queueCapacity = 200;

    /** 全局 TTS 合成并发（所有预生成/按需请求共享）。 */
    private int synthConcurrency = 8;

    /** 共享合成线程池的排队上限；分段按窗口提交后不需要过深的队列。 */
    private int synthQueueCapacity = 64;

    /** 单次提交窗口 = synth 并发 × 该倍数；避免一篇播客把队列塞满。 */
    private int submitWindowMultiplier = 2;

    /** 单段合成最大尝试次数（含首次）。 */
    private int segmentMaxAttempts = 3;

    /** 单段重试的线性退避基数（毫秒）。 */
    private long segmentRetryBackoffMs = 800L;

    /** synth 队列满时，submit 的重试次数与退避基数。 */
    private int submitMaxAttempts = 3;
    private long submitRetryBackoffMs = 200L;

    /** cache 编排线程数；预取/按需共享，实际取 max(本值, workerCount)，避免预取 worker 等编排线程。 */
    private int cacheWorkerCount = 2;

    /** cache 编排队列上限；满了按需接口快速失败，预取任务标记失败。 */
    private int cacheQueueCapacity = 16;

    /** 按需 TTS 接口最长等待秒数；超时返回“合成中”，合成继续在后台跑。 */
    private int onDemandWaitSeconds = 30;

    /** PROCESSING 超过多少分钟视为任务已丢失，回收为 FAILED。 */
    private int staleProcessingMinutes = 120;

    /** 本地音频缓存保留天数；默认只保留最近 1 天（播放走 OSS，本地仅作上传源/兜底）。 */
    private int localRetentionDays = 1;

    /** 本地音频清理开关。关掉后不再删除旧文件，只保留代码逻辑。 */
    private boolean localCleanupEnabled = true;

    /** 临时文件保留分钟数；超时未移动的 .tmp 直接清理。 */
    private int tempFileRetentionMinutes = 60;

    /** 清理任务首次/周期执行间隔（毫秒）。 */
    private long cleanupInitialDelayMs = 300_000L;
    private long cleanupIntervalMs = 3_600_000L;

    /** 回收器首次/周期执行间隔（毫秒）。 */
    private long reaperInitialDelayMs = 60_000L;
    private long reaperIntervalMs = 600_000L;
}
