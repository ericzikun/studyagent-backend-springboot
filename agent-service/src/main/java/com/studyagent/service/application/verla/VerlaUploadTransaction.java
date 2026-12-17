package com.studyagent.service.application.verla;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;

/** Start the write transaction only after reading the HTTP body. */
@Component
public class VerlaUploadTransaction {
    @FunctionalInterface
    public interface Write {
        void run() throws IOException;
    }

    @Transactional(rollbackFor = IOException.class)
    public void execute(Write write) throws IOException {
        write.run();
    }
}
