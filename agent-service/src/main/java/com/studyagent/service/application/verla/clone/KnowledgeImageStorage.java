package com.studyagent.service.application.verla.clone;

/** Only object keys are persisted. Refresh signed links on owner reads. */
public interface KnowledgeImageStorage {
    boolean isEnabled();
    void putPrivateImage(String key, byte[] bytes, String mime);
    byte[] getObjectBytes(String key);
    String signImage(String key);
}
