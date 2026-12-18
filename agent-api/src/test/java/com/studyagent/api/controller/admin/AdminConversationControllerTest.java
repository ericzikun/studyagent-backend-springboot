package com.studyagent.api.controller.admin;

import com.studyagent.api.common.Result;
import com.studyagent.api.dto.admin.response.AdminConversationPageVO;
import com.studyagent.api.dto.admin.response.AdminConversationRowVO;
import com.studyagent.common.quota.FeatureCode;
import com.studyagent.infra.service.admin.AdminOwnerProfileEnricher;
import com.studyagent.service.application.verla.VerlaConversationDashboardStatusService;
import com.studyagent.service.application.verla.admin.AdminConversationBrowseService;
import com.studyagent.service.application.verla.admin.AdminOwnerProfile;
import com.studyagent.service.application.verla.admin.VerlaAdminAccessService;
import com.studyagent.service.application.verla.dto.VerlaConversationListSlice;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.state.ConversationStatus;
import com.studyagent.service.domain.verla.state.IntentLifecycle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminConversationControllerTest {

    private VerlaAdminAccessService adminAccessService;
    private AdminConversationBrowseService browseService;
    private AdminOwnerProfileEnricher ownerProfileEnricher;
    private VerlaConversationDashboardStatusService dashboardStatusService;
    private com.studyagent.service.domain.verla.repo.VerlaArtifactRepository artifactRepository;
    private com.studyagent.service.application.demo.DemoNoteService demoNoteService;
    private com.studyagent.service.application.demo.note.NoteBlogTtsService blogTtsService;
    private AdminConversationController controller;

    @BeforeEach
    void setUp() {
        adminAccessService = mock(VerlaAdminAccessService.class);
        browseService = mock(AdminConversationBrowseService.class);
        ownerProfileEnricher = mock(AdminOwnerProfileEnricher.class);
        dashboardStatusService = mock(VerlaConversationDashboardStatusService.class);
        artifactRepository = mock(com.studyagent.service.domain.verla.repo.VerlaArtifactRepository.class);
        demoNoteService = mock(com.studyagent.service.application.demo.DemoNoteService.class);
        blogTtsService = mock(com.studyagent.service.application.demo.note.NoteBlogTtsService.class);
        controller = new AdminConversationController(
                adminAccessService,
                browseService,
                ownerProfileEnricher,
                dashboardStatusService,
                mock(com.studyagent.service.application.verla.VerlaConversationService.class),
                mock(com.studyagent.service.domain.verla.repo.VerlaMessageRepository.class),
                artifactRepository,
                mock(com.studyagent.service.application.verla.VerlaAttachmentService.class),
                mock(com.studyagent.service.application.verla.VerlaFileChatService.class),
                mock(com.studyagent.service.application.verla.AssignmentRuntimeSnapshotService.class),
                mock(com.studyagent.service.application.verla.AiWritingRuntimeSnapshotService.class),
                mock(com.studyagent.service.application.verla.VerlaCodeProjectService.class),
                mock(com.studyagent.service.domain.file.OssStorageService.class),
                demoNoteService,
                blogTtsService);
    }

    @Test
    void simulationContent_shouldReturnHtmlWithHiddenGuard() {
        VerlaConversation conversation = VerlaConversation.builder()
                .id(11L)
                .userId("user_2")
                .primaryIntent("SIMULATION")
                .title("Pendulum lab")
                .build();
        when(browseService.requireReadable(11L)).thenReturn(conversation);
        when(artifactRepository.findByConversation(11L)).thenReturn(List.of(
                com.studyagent.service.domain.verla.VerlaArtifact.builder()
                        .kind("simulation_html")
                        .artifactUid("artifact_11")
                        .bodyOrRef("<html><head><title>lab</title></head><body>x</body></html>")
                        .sizeBytes(64L)
                        .build()));

        Result<Map<String, Object>> result = controller.getSimulationContent("admin", 11L);

        assertThat(result.getData().get("title")).isEqualTo("Pendulum lab");
        assertThat((String) result.getData().get("html"))
                .contains("data-verla-hidden-guard")
                .contains("<title>lab</title>");
    }

    @Test
    void list_shouldReturnAdminConversationRowsForAllUsers() {
        VerlaConversation conversation = detectionConversation();
        when(browseService.listConversations(null, 1, 20, null, null, false))
                .thenReturn(new VerlaConversationListSlice(List.of(conversation), 1, 1, 20));
        when(dashboardStatusService.resolveAll(anyList()))
                .thenReturn(Map.of(conversation.getId(), "completed"));
        when(ownerProfileEnricher.resolveProfiles(anyList()))
                .thenReturn(Map.of("user_2", AdminOwnerProfile.builder()
                        .clerkUserId("user_2")
                        .displayName("Alice")
                        .email("alice@example.com")
                        .country("US")
                        .membershipType("plus")
                        .tier("plus")
                        .planCode("plus_monthly")
                        .quotaVip(false)
                        .admin(false)
                        .build()));
        when(ownerProfileEnricher.resolveFeatureCode(any())).thenReturn(FeatureCode.AI_DETECTION);
        when(ownerProfileEnricher.resolveRemainingQuota(eq("user_2"), eq(FeatureCode.AI_DETECTION), eq(false)))
                .thenReturn(12L);
        when(browseService.resolveUserQueries(anyList()))
                .thenReturn(Map.of(conversation.getId(), "Detect AI in this essay\n{\"phase\":\"x\"}"));
        when(browseService.resolveUploadUrls(anyList()))
                .thenReturn(Map.of(conversation.getId(),
                        List.of("https://studyagent.oss-us-west-1.aliyuncs.com/verla/v2/attachments/101/a.pdf")));

        Result<AdminConversationPageVO> result = controller.list(
                "admin_user", 1, 20, null, null, null, false);

        verify(adminAccessService).assertAdmin("admin_user");
        assertThat(result.getData().getRecords()).hasSize(1);
        AdminConversationRowVO row = result.getData().getRecords().get(0);
        assertThat(row.getWorkspaceTaskType()).isEqualTo("ai-detection");
        assertThat(row.getOwnerDisplayName()).isEqualTo("Alice");
        assertThat(row.getOwnerEmail()).isEqualTo("alice@example.com");
        assertThat(row.getOwnerCountry()).isEqualTo("US");
        assertThat(row.getMembershipType()).isEqualTo("plus");
        assertThat(row.getRemainingQuota()).isEqualTo(12L);
        assertThat(row.getUserQuery()).isEqualTo("Detect AI in this essay\n{\"phase\":\"x\"}");
        assertThat(row.getUploadedFileUrls())
                .containsExactly("https://studyagent.oss-us-west-1.aliyuncs.com/verla/v2/attachments/101/a.pdf");
    }

    @Test
    void list_shouldPassExcludeInternalUsersFlag() {
        when(browseService.listConversations(null, 1, 20, null, null, true))
                .thenReturn(new VerlaConversationListSlice(List.of(), 0, 1, 20));
        when(dashboardStatusService.resolveAll(anyList())).thenReturn(Map.of());
        when(ownerProfileEnricher.resolveProfiles(anyList())).thenReturn(Map.of());

        controller.list("admin_user", 1, 20, null, null, null, true);

        verify(browseService).listConversations(null, 1, 20, null, null, true);
    }

    @Test
    void get_shouldResolveWorkspaceTaskType() {
        VerlaConversation conversation = assignmentConversation();
        when(browseService.requireReadable(101L)).thenReturn(conversation);
        when(dashboardStatusService.resolve(conversation)).thenReturn("progressing");
        when(ownerProfileEnricher.resolveProfiles(anyList()))
                .thenReturn(Map.of("user_1", AdminOwnerProfile.builder()
                        .clerkUserId("user_1")
                        .displayName("Bob")
                        .membershipType("free")
                        .tier("free")
                        .quotaVip(false)
                        .admin(false)
                        .build()));
        when(ownerProfileEnricher.resolveFeatureCode(conversation)).thenReturn(FeatureCode.TASK_CREATE);
        when(ownerProfileEnricher.resolveRemainingQuota(eq("user_1"), eq(FeatureCode.TASK_CREATE), eq(false)))
                .thenReturn(3L);

        Result<AdminConversationRowVO> result = controller.get("admin_user", 101L);

        assertThat(result.getData().getWorkspaceTaskType()).isEqualTo("assignment");
        assertThat(result.getData().isReadOnly()).isTrue();
        assertThat(result.getData().getOwnerDisplayName()).isEqualTo("Bob");
        assertThat(result.getData().getRemainingQuota()).isEqualTo(3L);
    }

    @Test
    void get_shouldDistinguishNoteAndExamPrepWorkspaceTaskType() {
        VerlaConversation conversation = baseConversation("NOTE_MAKER");
        when(browseService.requireReadable(101L)).thenReturn(conversation);
        when(dashboardStatusService.resolve(conversation)).thenReturn("completed");
        when(ownerProfileEnricher.resolveProfiles(anyList())).thenReturn(Map.of());
        when(ownerProfileEnricher.resolveFeatureCode(conversation)).thenReturn(FeatureCode.DEMO_NOTE_MAKER);
        com.studyagent.service.domain.demo.note.NoteConversation examNote =
                new com.studyagent.service.domain.demo.note.NoteConversation();
        examNote.setId(55L);
        examNote.setVerlaConversationId(101L);
        examNote.setFeatures("mindmap,quiz,exam_prep");
        when(demoNoteService.findByVerlaConversationId(101L)).thenReturn(examNote);

        Result<AdminConversationRowVO> examResult = controller.get("admin_user", 101L);
        assertThat(examResult.getData().getWorkspaceTaskType()).isEqualTo("exam-prep");

        com.studyagent.service.domain.demo.note.NoteConversation plainNote =
                new com.studyagent.service.domain.demo.note.NoteConversation();
        plainNote.setId(56L);
        plainNote.setVerlaConversationId(101L);
        plainNote.setFeatures("mindmap,quiz");
        plainNote.setNoteMd("# Notes");
        when(demoNoteService.findByVerlaConversationId(101L)).thenReturn(plainNote);

        Result<AdminConversationRowVO> noteResult = controller.get("admin_user", 101L);
        assertThat(noteResult.getData().getWorkspaceTaskType()).isEqualTo("note");
    }

    @Test
    void getNoteSnapshot_shouldReturnNoteConversationWithoutOwnershipCheck() {
        VerlaConversation conversation = baseConversation("NOTE_MAKER");
        when(browseService.requireReadable(101L)).thenReturn(conversation);
        com.studyagent.service.domain.demo.note.NoteConversation noteConv =
                new com.studyagent.service.domain.demo.note.NoteConversation();
        noteConv.setId(88L);
        noteConv.setVerlaConversationId(101L);
        noteConv.setClerkUserId("user_owner");
        noteConv.setTitle("Exam Prep");
        noteConv.setNoteMd("# Study");
        when(demoNoteService.findByVerlaConversationId(101L)).thenReturn(noteConv);
        when(demoNoteService.listMessages(88L)).thenReturn(List.of());
        when(demoNoteService.parsePendingProposal(noteConv)).thenReturn(null);

        var result = controller.getNoteSnapshot("admin_user", 101L);

        verify(adminAccessService).assertAdmin("admin_user");
        assertThat(result.getData().getId()).isEqualTo(88L);
        assertThat(result.getData().getTitle()).isEqualTo("Exam Prep");
        assertThat(result.getData().getNoteMd()).isEqualTo("# Study");
    }

    private static VerlaConversation assignmentConversation() {
        return baseConversation("ASSIGNMENT");
    }

    private static VerlaConversation detectionConversation() {
        VerlaConversation conversation = baseConversation("AI_DETECTION");
        conversation.setUserId("user_2");
        return conversation;
    }

    private static VerlaConversation baseConversation(String intent) {
        LocalDateTime now = LocalDateTime.of(2026, 7, 1, 12, 0);
        return VerlaConversation.builder()
                .id(101L)
                .userId("user_1")
                .title("Sample task")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .primaryIntent(intent)
                .intentLifecycle(IntentLifecycle.COMMITTED.getDbValue())
                .turnCount(2)
                .lastMessageAt(now)
                .lastActiveAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }
}
