package com.studyagent.service.application.verla;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.common.verla.enums.VerlaAttachmentStatus;
import com.studyagent.common.verla.enums.VerlaCommandAction;
import com.studyagent.common.verla.enums.VerlaSessionKind;
import com.studyagent.common.verla.envelope.VerlaCommandEnvelope;
import com.studyagent.common.verla.envelope.VerlaConversationRef;
import com.studyagent.common.verla.envelope.VerlaProducerInfo;
import com.studyagent.common.verla.envelope.VerlaSessionRef;
import com.studyagent.common.verla.envelope.VerlaTurnRef;
import com.studyagent.common.verla.util.VerlaCorrelationId;
import com.studyagent.common.verla.util.VerlaPseudoSessionIds;
import com.studyagent.service.application.MqOutboxService;
import com.studyagent.service.application.verla.entitlement.EntitlementService;
import com.studyagent.service.application.verla.dto.VerlaUploadSignResult;
import com.studyagent.service.application.verla.util.VerlaAttachmentOssKeys;
import com.studyagent.service.domain.file.OssStorageService;
import com.studyagent.service.domain.verla.VerlaAttachment;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.repo.VerlaAttachmentRepository;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Verla V2 附件：仅 OSS，不落本地盘；sign → PUT 字节 → finalize → cmd.attachment.parse。
 * <p>
 * HTTP 入口统一为 {@code /v1/verla/v2/uploads/*}；与 legacy {@code /v1/file/*} 无关。
 */
@Slf4j
@Service
public class VerlaAttachmentService {

    private static final String PRODUCER_SERVICE = "java-agent-service";
    private static final String INSTANCE_ID = resolveHostname();
    private static final String DEFAULT_COMMAND_EXCHANGE = "studyagent.command";
    private static final String API_V2_UPLOAD_BASE = "/v1/verla/v2/uploads/";
    public static final String HDR_UPLOAD_TOKEN = "X-Verla-Upload-Token";

    private final VerlaConversationService conversationService;
    private final VerlaAttachmentRepository attachmentRepository;
    private final MqOutboxService mqOutboxService;
    private final OssStorageService ossStorageService;
    private final EntitlementService entitlementService;

    @Value("${verla.mq.command-exchange:" + DEFAULT_COMMAND_EXCHANGE + "}")
    private String commandExchange;

    @Value("${verla.attachment.max-bytes:33554432}")
    private long maxBytes;

    @Value("${verla.attachment.sign-ttl-seconds:3600}")
    private long signTtlSeconds;

    /** OSS 对象前缀，与 legacy upload 路径隔离 */
    @Value("${verla.attachment.oss-key-prefix:verla/v2/attachments}")
    private String ossKeyPrefix;

    /** 文档编辑器图片专用 OSS Key 前缀 */
    @Value("${verla.attachment.doc-editor-image-key-prefix:studyagent/document_editor_images}")
    private String docEditorImageKeyPrefix;

    /** Editor 预览缩略图专用 OSS Key 前缀 */
    @Value("${verla.attachment.preview-image-key-prefix:studyagent/editor_previews}")
    private String previewImageKeyPrefix;

    /**
     * 本地开发兜底：OSS 未配置时仍允许 Dashboard 走 V2 上传链路。
     * 线上保持 false，由 OSS 承载可被 Python 消费的材料。
     */
    @Value("${verla.attachment.local-fallback-enabled:false}")
    private boolean localFallbackEnabled;

    @Value("${verla.attachment.local-root:../storage}")
    private String localRoot;

    /** 逗号分隔 MIME，空表示不校验 */
    @Value("${verla.attachment.allowed-mimes:application/pdf,image/png,image/jpeg,image/webp,text/plain,text/markdown}")
    private String allowedMimesRaw;

    private Set<String> allowedMimes;
    private final VerlaUploadTickets tickets;
    private final VerlaUploadTransaction uploads;
    /** 上传后短暂保留字节，供 artifact handler 直接读取，避免回读 OSS/文件的可靠性问题。TTL 10 min。 */
    private Cache<String, byte[]> uploadedContentCache;

    public VerlaAttachmentService(VerlaConversationService conversationService,
                                  VerlaAttachmentRepository attachmentRepository,
                                  MqOutboxService mqOutboxService,
                                  OssStorageService ossStorageService,
                                  EntitlementService entitlementService,
                                  VerlaUploadTickets tickets, VerlaUploadTransaction uploads) {
        this.uploads = uploads;
        this.tickets = tickets;
        this.conversationService = conversationService;
        this.attachmentRepository = attachmentRepository;
        this.mqOutboxService = mqOutboxService;
        this.ossStorageService = ossStorageService;
        this.entitlementService = entitlementService;
    }

    @PostConstruct
    void init() {
        if (StringUtils.hasText(allowedMimesRaw)) {
            allowedMimes = Arrays.stream(allowedMimesRaw.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .map(s -> s.toLowerCase(Locale.ROOT))
                    .collect(Collectors.toSet());
        } else {
            allowedMimes = Set.of();
        }
        uploadedContentCache = Caffeine.newBuilder()
                .expireAfterWrite(Duration.ofMinutes(10))
                .maximumSize(500)
                .build();
        log.info("[Verla/attachment/V2] init maxBytes={}, signTtl={}s, ossEnabled={}, localFallback={}, ossPrefix={}, allowedMimes={}",
                maxBytes, signTtlSeconds, ossStorageService.isEnabled(), localFallbackEnabled, ossKeyPrefix, allowedMimes);
    }

    public static String uploadTokenHeaderName() {
        return HDR_UPLOAD_TOKEN;
    }

    private static final String ASSIGNMENT_UPLOAD_META = "{\"assignmentFirstSubmit\":true}";

    private static final String ORIGIN_DOC_EDITOR_IMAGE = "DOCUMENT_EDITOR_IMAGE";
    private static final String ORIGIN_EDITOR_PREVIEW_IMAGE = "EDITOR_PREVIEW_IMAGE";

    @Transactional
    public VerlaUploadSignResult requestSign(String clerkUserId, long conversationId, String filename,
                                             String mime, long sizeBytes, Long turnId, Long sessionId,
                                             String attachmentOrigin, String metaJson) {
        requireOssConfigured();
        ensureUser(clerkUserId);
        return requestSignForUser(
                clerkUserId,
                conversationId,
                filename,
                mime,
                sizeBytes,
                turnId,
                sessionId,
                StringUtils.hasText(attachmentOrigin) ? attachmentOrigin : VerlaAttachment.ORIGIN_USER_UPLOAD,
                metaJson);
    }

    @Transactional
    public VerlaUploadSignResult requestAssignmentUploadSign(String clerkUserId, long conversationId,
                                                            String filename, String mime, long sizeBytes) {
        requireOssConfigured();
        ensureUser(clerkUserId);
        VerlaConversation conversation = conversationService.loadWritable(clerkUserId, conversationId);
        String intent = conversation.getPrimaryIntent();
        if (conversation.getLastTurnId() != null || (StringUtils.hasText(intent)
                && !"ASSIGNMENT".equals(intent) && !"CREATE_ASSIGNMENT".equals(intent))) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "not a first Assignment upload");
        }
        return requestSignForUser(clerkUserId, conversationId, filename, mime, sizeBytes,
                null, null, VerlaAttachment.ORIGIN_USER_UPLOAD, ASSIGNMENT_UPLOAD_META);
    }

    @Transactional
    public VerlaUploadSignResult requestSignForInternal(String clerkUserId, long conversationId, String filename,
                                                        String mime, long sizeBytes,
                                                        Long turnId, Long sessionId,
                                                        String attachmentOrigin, String metaJson) {
        requireOssConfigured();
        if (!StringUtils.hasText(clerkUserId)) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "clerkUserId required");
        }
        return requestSignForUser(
                clerkUserId,
                conversationId,
                filename,
                mime,
                sizeBytes,
                turnId,
                sessionId,
                normalizeAttachmentOrigin(attachmentOrigin, VerlaAttachment.ORIGIN_AGENT_OUTPUT),
                metaJson);
    }

    private VerlaUploadSignResult requestSignForUser(String clerkUserId, long conversationId, String filename,
                                                     String mime, long sizeBytes, Long turnId, Long sessionId,
                                                     String attachmentOrigin, String metaJson) {
        if (!StringUtils.hasText(filename)) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "filename required");
        }
        if (!StringUtils.hasText(mime)) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "mime required");
        }
        if (sizeBytes <= 0 || sizeBytes > maxBytes) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "sizeBytes invalid");
        }
        String mimeLc = mime.toLowerCase(Locale.ROOT).trim();
        if (!allowedMimes.isEmpty() && !allowedMimes.contains(mimeLc)) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "mime not allowed: " + mime);
        }

        conversationService.getOwned(clerkUserId, conversationId);

        String objectId = "att_" + UUID.randomUUID().toString().replace("-", "");
        String uploadToken = UUID.randomUUID().toString().replace("-", "");

        String normalizedOrigin = normalizeAttachmentOrigin(attachmentOrigin, VerlaAttachment.ORIGIN_USER_UPLOAD);
        boolean isDocEditorImage = ORIGIN_DOC_EDITOR_IMAGE.equalsIgnoreCase(normalizedOrigin);
        boolean isEditorPreviewImage = ORIGIN_EDITOR_PREVIEW_IMAGE.equalsIgnoreCase(normalizedOrigin);
        if (VerlaAttachment.ORIGIN_USER_UPLOAD.equals(normalizedOrigin)) {
            entitlementService.assertCanReserveUserUpload(clerkUserId, conversationId);
        }

        String ossKey;
        if (isDocEditorImage) {
            ossKey = VerlaAttachmentOssKeys.buildDocumentEditorImage(docEditorImageKeyPrefix, objectId, filename.trim());
        } else if (isEditorPreviewImage) {
            ossKey = VerlaAttachmentOssKeys.buildEditorPreviewImage(previewImageKeyPrefix, objectId, filename.trim());
        } else {
            ossKey = VerlaAttachmentOssKeys.build(ossKeyPrefix, conversationId, objectId, filename.trim());
        }

        LocalDateTime now = LocalDateTime.now();
        VerlaAttachment row = VerlaAttachment.builder()
                .objectId(objectId)
                .conversationId(conversationId)
                .turnId(turnId)
                .sessionId(sessionId)
                .userId(clerkUserId)
                .filename(filename.trim())
                .mime(mimeLc)
                .sizeBytes(sizeBytes)
                .ossKey(ossKey)
                .storageUri("pending://" + objectId)
                .status(VerlaAttachmentStatus.UPLOADED.name())
                .attachmentOrigin(normalizedOrigin)
                .metaJson(StringUtils.hasText(metaJson) ? metaJson.trim() : null)
                .createdAt(now)
                .updatedAt(now)
                .build();
        attachmentRepository.save(row);

        tickets.issue("attachment:" + objectId, clerkUserId, uploadToken, signTtlSeconds);

        log.info("[Verla/attachment/V2] sign objectId={} conv={} sessionId={} ossKey={} origin={}", objectId, conversationId, sessionId, ossKey, normalizedOrigin);

        return VerlaUploadSignResult.builder()
                .objectId(objectId)
                .uploadPath(API_V2_UPLOAD_BASE + objectId + "/content")
                .method("PUT")
                .uploadToken(uploadToken)
                .ossKey(ossKey)
                .expiresInSeconds(signTtlSeconds)
                .build();
    }

    /**
     * 接收原始字节，写入 OSS（不落本地）。
     */
    public void uploadContent(String clerkUserId, String objectId, String uploadToken, InputStream rawIn)
            throws IOException {
        requireOssConfigured();
        ensureUser(clerkUserId);
        requireTicket(objectId, clerkUserId, uploadToken);
        uploadContentForUser(clerkUserId, objectId, rawIn);
    }

    public void uploadContentForInternal(String objectId, String uploadToken, InputStream rawIn)
            throws IOException {
        requireOssConfigured();
        uploadContentForUser(tickets.requireOwner("attachment:" + objectId, uploadToken), objectId, rawIn);
    }

    private void uploadContentForUser(String clerkUserId, String objectId, InputStream rawIn)
            throws IOException {
        VerlaAttachment att = attachmentRepository.findByObjectId(objectId);
        if (att == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "attachment");
        }
        if (!att.getUserId().equals(clerkUserId)) {
            throw new BusinessException(ApiCode.NO_PERMISSION);
        }
        byte[] body = readFullyLimited(rawIn, att.getSizeBytes());
        String checksum = sha256Hex(body);
        uploads.execute(() -> storePendingUpload(clerkUserId, objectId, body, checksum));
        uploadedContentCache.put(objectId, body);
    }

    private void storePendingUpload(String clerkUserId, String objectId, byte[] body, String checksum) throws IOException {
        VerlaAttachment att = attachmentRepository.findByObjectIdForUpdate(objectId);
        if (att == null || !clerkUserId.equals(att.getUserId())) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "attachment");
        }
        if (!VerlaAttachmentStatus.UPLOADED.name().equals(att.getStatus())) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "attachment not in UPLOADED state");
        }
        if (att.getStorageUri() != null && !att.getStorageUri().startsWith("pending://")) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "already uploaded");
        }
        if (att.getOssKey() == null || att.getOssKey().isBlank()) {
            throw new BusinessException(ApiCode.INTERNAL_ERROR, "ossKey missing on attachment row");
        }

        storeUploadContent(att, body, checksum);
    }

    private void storeUploadContent(VerlaAttachment att, byte[] body, String checksum) throws IOException {
        String objectId = att.getObjectId();
        String storageUri;
        if (ossStorageService.isEnabled()) {
            boolean ok = ossStorageService.putBytesAtKey(att.getOssKey(), body);
            if (!ok) {
                throw new BusinessException(ApiCode.INTERNAL_ERROR, "OSS upload failed");
            }
            storageUri = ossStorageService.formatVerlaStorageUri(att.getOssKey());
            if (storageUri == null) {
                throw new BusinessException(ApiCode.INTERNAL_ERROR, "could not build storage URI");
            }
        } else if (localFallbackEnabled) {
            storageUri = writeLocalFallback(att.getOssKey(), body);
        } else {
            throw storageNotConfigured();
        }

        attachmentRepository.updateByObjectIdSelective(VerlaAttachment.builder()
                .objectId(objectId)
                .storageUri(storageUri)
                .checksumSha256(checksum)
                .build());

        log.info("[Verla/attachment/V2] content stored objectId={} bytes={} uri={}", objectId, body.length, storageUri);
    }

    /**
     * Resumes the browser upload using the authenticated owner and persisted sign record.
     * Read the body before taking the row lock so a slow transfer does not hold the lock.
     */
    public void uploadAssignmentContent(String userId, String objectId, InputStream body) throws IOException {
        requireOssConfigured();
        VerlaAttachment attachment = getOwned(userId, objectId);
        requireAssignmentUpload(attachment);
        conversationService.loadWritable(userId, attachment.getConversationId());
        byte[] bytes = readFullyLimited(body, attachment.getSizeBytes());

        String checksum = sha256Hex(bytes);
        uploads.execute(() -> storeAssignmentUpload(userId, objectId, bytes, checksum));
    }

    private void storeAssignmentUpload(String userId, String objectId, byte[] bytes, String checksum) throws IOException {
        VerlaAttachment attachment = getAssignmentUploadForUpdate(userId, objectId);
        if (hasStoredContent(attachment)) {
            return;
        }
        requireAssignmentUpload(attachment);
        if (!VerlaAttachmentStatus.UPLOADED.name().equals(attachment.getStatus())) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "attachment not in UPLOADED state");
        }
        // The existing quota rules release pending reservations at the sign TTL.
        if (attachment.getCreatedAt().isBefore(LocalDateTime.now().minusSeconds(Math.max(60L, signTtlSeconds)))) {
            entitlementService.assertCanReserveUserUpload(userId, attachment.getConversationId());
        }
        storeUploadContent(attachment, bytes, checksum);
        uploadedContentCache.put(objectId, bytes);
    }

    /** Returns false when the browser still needs to supply the file bytes. */
    @Transactional
    public boolean recoverAssignmentUpload(String userId, String objectId) {
        VerlaAttachment attachment = getAssignmentUploadForUpdate(userId, objectId);
        conversationService.getOwned(userId, attachment.getConversationId());
        if (attachment.getUploadParseSkipped() != null
                || !VerlaAttachmentStatus.UPLOADED.name().equals(attachment.getStatus())) {
            return hasStoredContent(attachment);
        }
        requireAssignmentUpload(attachment);
        if (!hasStoredContent(attachment)) {
            return false;
        }
        finalizeUploadForUser(userId, objectId, null, null, false, attachment);
        return true;
    }

    private VerlaAttachment getAssignmentUploadForUpdate(String userId, String objectId) {
        ensureUser(userId);
        VerlaAttachment attachment = attachmentRepository.findActiveUserUploadForUpdate(userId, objectId);
        if (attachment == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "attachment");
        }
        return attachment;
    }

    private static void requireAssignmentUpload(VerlaAttachment attachment) {
        if (attachment.getDeletedAt() != null || attachment.getTurnId() != null || attachment.getSessionId() != null
                || !VerlaAttachment.ORIGIN_USER_UPLOAD.equals(attachment.getAttachmentOrigin())
                || attachment.getMetaJson() == null
                || !ASSIGNMENT_UPLOAD_META.equals(attachment.getMetaJson().replaceAll("\\s+", ""))) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "not a recoverable Assignment upload");
        }
    }

    private static boolean hasStoredContent(VerlaAttachment attachment) {
        return StringUtils.hasText(attachment.getStorageUri())
                && !attachment.getStorageUri().startsWith("pending://")
                && StringUtils.hasText(attachment.getChecksumSha256());
    }

    @Transactional
    public VerlaAttachment finalizeUpload(String clerkUserId, String objectId, String uploadToken,
                                          Long turnId, String clientChecksumSha256,
                                          boolean skipAttachmentParse) {
        ensureUser(clerkUserId);
        requireTicket(objectId, clerkUserId, uploadToken);
        return finalizeUploadForUser(clerkUserId, objectId, turnId, clientChecksumSha256,
                skipAttachmentParse);
    }

    @Transactional
    public VerlaAttachment finalizeUploadForInternal(String objectId, String uploadToken,
                                                     Long turnId, String clientChecksumSha256,
                                                     boolean skipAttachmentParse) {
        String owner = tickets.requireOwner("attachment:" + objectId, uploadToken);
        return finalizeUploadForUser(owner, objectId, turnId, clientChecksumSha256,
                skipAttachmentParse);
    }

    private VerlaAttachment finalizeUploadForUser(String clerkUserId, String objectId,
                                                  Long turnId, String clientChecksumSha256,
                                                  boolean skipAttachmentParse) {
        return finalizeUploadForUser(clerkUserId, objectId, turnId, clientChecksumSha256, skipAttachmentParse,
                attachmentRepository.findByObjectIdForUpdate(objectId));
    }

    private VerlaAttachment finalizeUploadForUser(String clerkUserId, String objectId,
                                                  Long turnId, String clientChecksumSha256,
                                                  boolean skipAttachmentParse, VerlaAttachment att) {
        if (att == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "attachment");
        }
        conversationService.getOwned(clerkUserId, att.getConversationId());
        if (!att.getUserId().equals(clerkUserId)) {
            throw new BusinessException(ApiCode.NO_PERMISSION);
        }
        if (att.getUploadParseSkipped() != null) {
            if (att.getUploadParseSkipped() != skipAttachmentParse
                    || (turnId != null && !turnId.equals(att.getTurnId()))
                    || (StringUtils.hasText(clientChecksumSha256)
                        && !clientChecksumSha256.trim().equalsIgnoreCase(att.getChecksumSha256()))) {
                throw new BusinessException(ApiCode.PARAM_ERROR, "conflicting finalize");
            }
            return att;
        }
        if (!VerlaAttachmentStatus.UPLOADED.name().equals(att.getStatus())) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "finalize requires UPLOADED status");
        }
        if (att.getStorageUri() == null || att.getStorageUri().startsWith("pending://")) {
            // 直传路径：Python 已用静态凭证将字节直接 PUT 到 OSS 的 att.ossKey，
            // 不经过 uploadContent 端点。此时据 ossKey 推导 storageUri 并采信客户端 checksum。
            if (StringUtils.hasText(att.getOssKey()) && StringUtils.hasText(clientChecksumSha256)) {
                String directUri = ossStorageService.formatVerlaStorageUri(att.getOssKey());
                if (!StringUtils.hasText(directUri)) {
                    throw new BusinessException(ApiCode.INTERNAL_ERROR, "could not build storage URI for direct upload");
                }
                attachmentRepository.updateByObjectIdSelective(VerlaAttachment.builder()
                        .objectId(objectId)
                        .storageUri(directUri)
                        .checksumSha256(clientChecksumSha256.trim())
                        .build());
                att = attachmentRepository.findByObjectId(objectId);
                log.info("[Verla/attachment/V2] finalize direct-upload objectId={} ossKey={} uri={}",
                        objectId, att.getOssKey(), directUri);
            } else {
                throw new BusinessException(ApiCode.PARAM_ERROR, "upload content first");
            }
        }
        if (StringUtils.hasText(clientChecksumSha256)
                && att.getChecksumSha256() != null
                && !clientChecksumSha256.trim().equalsIgnoreCase(att.getChecksumSha256())) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "checksum mismatch");
        }

        att = attachmentRepository.updateByObjectIdSelective(VerlaAttachment.builder()
                .objectId(objectId)
                .turnId(turnId)
                .uploadParseSkipped(skipAttachmentParse)
                .build());

        VerlaConversation conv = conversationService.getOwned(clerkUserId, att.getConversationId());

        if (skipAttachmentParse) {
            tickets.deleteAfterCommit("attachment:" + objectId);
            log.info("[Verla/attachment/V2] finalize objectId={} → skip cmd.attachment.parse", objectId);
            return attachmentRepository.findByObjectId(objectId);
        }

        attachmentRepository.updateParseProgress(VerlaAttachment.builder()
                .objectId(objectId)
                .status(VerlaAttachmentStatus.PARSING.name())
                .build());

        long pseudoSid = VerlaPseudoSessionIds.forAttachmentParse(objectId);
        long turnPart = att.getTurnId() != null ? att.getTurnId() : 0L;

        Map<String, Object> payload = new HashMap<>();
        payload.put("objectId", objectId);
        payload.put("filename", att.getFilename());
        payload.put("mime", att.getMime());
        payload.put("storageUri", att.getStorageUri());
        payload.put("ossKey", att.getOssKey());
        payload.put("sizeBytes", att.getSizeBytes());

        VerlaCommandEnvelope env = VerlaCommandEnvelope.builder()
                .schemaVersion(1)
                .messageId("cmd-" + UUID.randomUUID())
                .correlationId(VerlaCorrelationId.of(conv.getId(), turnPart, pseudoSid))
                .orderingKey(VerlaCorrelationId.orderingKey(pseudoSid))
                .action(VerlaCommandAction.CMD_ATTACHMENT_PARSE.getCode())
                .timestamp(Instant.now())
                .producer(VerlaProducerInfo.builder()
                        .service(PRODUCER_SERVICE)
                        .instanceId(INSTANCE_ID)
                        .build())
                .conversation(VerlaConversationRef.builder()
                        .conversationId(conv.getId())
                        .userId(conv.getUserId())
                        .build())
                .turn(VerlaTurnRef.builder().turnId(turnPart).build())
                .session(VerlaSessionRef.builder()
                        .sessionId(pseudoSid)
                        .kind(VerlaSessionKind.MATERIALS)
                        .feature("attachment_parse")
                        .build())
                .payload(payload)
                .build();

        mqOutboxService.createVerlaCommand(env, commandExchange,
                VerlaCommandAction.CMD_ATTACHMENT_PARSE.getCode());

        tickets.deleteAfterCommit("attachment:" + objectId);
        log.info("[Verla/attachment/V2] finalize objectId={} → PARSING + outbox cmd.attachment.parse", objectId);
        return attachmentRepository.findByObjectId(objectId);
    }

    public List<VerlaAttachment> listByConversation(String clerkUserId, long conversationId, int limit) {
        ensureUser(clerkUserId);
        conversationService.getOwned(clerkUserId, conversationId);
        return listByConversationInternal(conversationId, limit);
    }

    /** Admin 运维只读：跳过 conversation 所有权校验。 */
    public List<VerlaAttachment> listByConversationForAdmin(long conversationId, int limit) {
        conversationService.getForInternal(conversationId);
        return listByConversationInternal(conversationId, limit);
    }

    private List<VerlaAttachment> listByConversationInternal(long conversationId, int limit) {
        return attachmentRepository.listByConversation(conversationId, limit).stream()
                .filter(this::isVisibleToUserAttachmentList)
                .collect(Collectors.toList());
    }

    public VerlaAttachment getOwned(String clerkUserId, String objectId) {
        ensureUser(clerkUserId);
        VerlaAttachment a = attachmentRepository.findByObjectId(objectId);
        if (a == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "attachment");
        }
        conversationService.getOwned(clerkUserId, a.getConversationId());
        if (!a.getUserId().equals(clerkUserId)) {
            throw new BusinessException(ApiCode.NO_PERMISSION);
        }
        return a;
    }

    @Transactional
    public void deleteAttachment(String clerkUserId, String objectId) {
        VerlaAttachment attachment = getOwned(clerkUserId, objectId);
        if (attachment.getDeletedAt() != null) {
            return;
        }
        String normalizedOrigin = normalizeAttachmentOrigin(
                attachment.getAttachmentOrigin(),
                VerlaAttachment.ORIGIN_USER_UPLOAD);
        if (!VerlaAttachment.ORIGIN_USER_UPLOAD.equals(normalizedOrigin)) {
            throw new BusinessException(ApiCode.NO_PERMISSION, "only user uploads can be deleted");
        }
        attachmentRepository.softDeleteUserUpload(clerkUserId, objectId);
    }

    /** Py 内部接口：仅校验 conversation 存在（所有权由 internal 网络层约束） */
    public VerlaAttachment getForInternal(String objectId) {
        VerlaAttachment a = attachmentRepository.findByObjectId(objectId);
        if (a == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "attachment");
        }
        return a;
    }

    /**
     * 读取附件字节：先查内存缓存（上传后 10 min 内有效），再回落 OSS/本地文件。
     * 供 artifact handler hydrate bodyOrRef 使用，避免对 OSS/文件系统读取可靠性的依赖。
     */
    public byte[] loadAttachmentBytes(String objectId) {
        if (objectId == null || objectId.isBlank()) {
            return null;
        }
        byte[] cached = uploadedContentCache.getIfPresent(objectId);
        if (cached != null && cached.length > 0) {
            log.debug("[Verla/attachment/V2] loadAttachmentBytes cache-hit objectId={} bytes={}", objectId, cached.length);
            return cached;
        }
        VerlaAttachment att = attachmentRepository.findByObjectId(objectId);
        if (att == null) {
            return null;
        }
        try {
            return readAttachmentBytesFromStorage(att);
        } catch (Exception e) {
            log.warn("[Verla/attachment/V2] loadAttachmentBytes failed objectId={}: {}", objectId, e.getMessage());
            return null;
        }
    }

    private byte[] readAttachmentBytesFromStorage(VerlaAttachment att) throws Exception {
        if (att.getOssKey() != null && !att.getOssKey().isBlank()) {
            byte[] ossBytes = ossStorageService.getObjectBytes(att.getOssKey());
            if (ossBytes != null && ossBytes.length > 0) {
                return ossBytes;
            }
        }
        String uri = att.getStorageUri();
        if (localFallbackEnabled && uri != null && uri.startsWith("file:")) {
            return java.nio.file.Files.readAllBytes(java.nio.file.Path.of(java.net.URI.create(uri)));
        }
        log.warn("[Verla/attachment/V2] no readable path objectId={} ossKey={} storageUri={}",
                att.getObjectId(), att.getOssKey(), uri);
        return null;
    }

    /**
     * 按 ossKey 从 OSS 读取字节（供内部消费链兜底；优先由 Py 直连 OSS）。
     */
    public byte[] loadBytesFromOss(String ossKey) {
        if (ossKey == null || ossKey.isBlank()) {
            return null;
        }
        return ossStorageService.getObjectBytes(ossKey.trim());
    }

    private void requireOssConfigured() {
        if (!ossStorageService.isEnabled() && !localFallbackEnabled) {
            throw storageNotConfigured();
        }
    }

    private boolean isVisibleToUserAttachmentList(VerlaAttachment attachment) {
        if (attachment == null) {
            return false;
        }
        String normalizedOrigin = normalizeAttachmentOrigin(
                attachment.getAttachmentOrigin(),
                VerlaAttachment.ORIGIN_USER_UPLOAD);
        return !VerlaAttachment.ORIGIN_AGENT_OUTPUT.equalsIgnoreCase(normalizedOrigin)
                && !ORIGIN_DOC_EDITOR_IMAGE.equalsIgnoreCase(normalizedOrigin)
                && !ORIGIN_EDITOR_PREVIEW_IMAGE.equalsIgnoreCase(normalizedOrigin);
    }

    private String normalizeAttachmentOrigin(String attachmentOrigin, String fallback) {
        String effectiveFallback = StringUtils.hasText(fallback)
                ? fallback.trim().toUpperCase(Locale.ROOT)
                : VerlaAttachment.ORIGIN_USER_UPLOAD;
        if (!StringUtils.hasText(attachmentOrigin)) {
            return effectiveFallback;
        }
        String normalized = attachmentOrigin.trim().toUpperCase(Locale.ROOT);
        if (VerlaAttachment.ORIGIN_AGENT_OUTPUT.equals(normalized)) {
            return VerlaAttachment.ORIGIN_AGENT_OUTPUT;
        }
        if (VerlaAttachment.ORIGIN_USER_UPLOAD.equals(normalized)) {
            return VerlaAttachment.ORIGIN_USER_UPLOAD;
        }
        if (ORIGIN_DOC_EDITOR_IMAGE.equals(normalized)) {
            return ORIGIN_DOC_EDITOR_IMAGE;
        }
        if (ORIGIN_EDITOR_PREVIEW_IMAGE.equals(normalized)) {
            return ORIGIN_EDITOR_PREVIEW_IMAGE;
        }
        return effectiveFallback;
    }

    private BusinessException storageNotConfigured() {
        return new BusinessException(ApiCode.PARAM_VALIDATION_FAILED,
                "Verla V2 attachment storage is not configured; set OSS credentials or enable verla.attachment.local-fallback-enabled for local development");
    }

    private String writeLocalFallback(String objectKey, byte[] body) throws IOException {
        if (objectKey == null || objectKey.isBlank()) {
            throw new BusinessException(ApiCode.INTERNAL_ERROR, "attachment object key missing");
        }
        Path root = Paths.get(localRoot).toAbsolutePath().normalize();
        Path target = root.resolve(objectKey).normalize();
        if (!target.startsWith(root)) {
            throw new BusinessException(ApiCode.PARAM_VALIDATION_FAILED, "invalid attachment object key");
        }
        Files.createDirectories(target.getParent());
        Files.write(target, body);
        return target.toUri().toString();
    }

    private void requireTicket(String objectId, String userId, String token) {
        if (!tickets.requireOwner("attachment:" + objectId, token).equals(userId)) {
            throw new BusinessException(ApiCode.NO_PERMISSION, "bad upload token");
        }
    }

    private static void ensureUser(String clerkUserId) {
        if (!StringUtils.hasText(clerkUserId)) {
            throw new BusinessException(ApiCode.USER_NOT_LOGGED_IN);
        }
    }

    private static byte[] readFullyLimited(InputStream in, long declaredSize) throws IOException {
        if (declaredSize <= 0 || declaredSize > Integer.MAX_VALUE - 8) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "invalid declared sizeBytes");
        }
        int cap = (int) declaredSize;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.min(cap, 8192));
        byte[] buf = new byte[8192];
        long total = 0;
        while (true) {
            int n = in.read(buf);
            if (n < 0) {
                break;
            }
            total += n;
            if (total > declaredSize) {
                throw new BusinessException(ApiCode.PARAM_ERROR, "upload exceeds declared sizeBytes");
            }
            bos.write(buf, 0, n);
        }
        byte[] out = bos.toByteArray();
        if (out.length != declaredSize) {
            throw new BusinessException(ApiCode.PARAM_ERROR,
                    "upload size mismatch: expected " + declaredSize + " bytes, got " + out.length);
        }
        return out;
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String resolveHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown-host";
        }
    }

}
