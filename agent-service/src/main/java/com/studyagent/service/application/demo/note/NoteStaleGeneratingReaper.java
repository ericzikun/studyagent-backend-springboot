package com.studyagent.service.application.demo.note;

import com.studyagent.service.application.demo.DemoNoteService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 笔记 generating 残留态兜底回收。
 * <p>prepare 与 dispatch 现已同事务，正常情况下不会再留下「有消息、无 turn」的
 * generating 行；但进程重启、旧版本遗留数据或未来新增的 dispatch 异常路径仍可能
 * 产生残留。正常回合上限 900s，超过阈值（默认 30 分钟）仍未收口即视为异常。
 */
@Slf4j
@Service
public class NoteStaleGeneratingReaper {

    private final DemoNoteService demoNoteService;
    private final int staleMinutes;

    public NoteStaleGeneratingReaper(
            DemoNoteService demoNoteService,
            @Value("${verla.note.stale-generating-minutes:30}") int staleMinutes) {
        this.demoNoteService = demoNoteService;
        this.staleMinutes = staleMinutes;
    }

    @Scheduled(
            initialDelayString = "${verla.note.stale-generating-reaper-initial-delay-ms:120000}",
            fixedDelayString = "${verla.note.stale-generating-reaper-interval-ms:600000}")
    public void reap() {
        try {
            int recovered = demoNoteService.failStaleGenerating(staleMinutes);
            if (recovered > 0) {
                log.warn("[Notes] reaped {} stale GENERATING conversations", recovered);
            }
        } catch (Exception e) {
            log.warn("[Notes] stale generating reaper failed: {}", e.getMessage());
        }
    }
}
