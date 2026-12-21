package org.booklore.service.rag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class RagStartupService {

    private final RagIndexService ragIndexService;

    @EventListener(ApplicationReadyEvent.class)
    public void initialize() {
        log.info("Starting RAG index synchronization");
        ragIndexService.syncAll();
    }

    @Scheduled(
            initialDelayString = "${RAG_SYNC_INTERVAL_MS:1800000}",
            fixedDelayString = "${RAG_SYNC_INTERVAL_MS:1800000}"
    )
    public void reconcile() {
        log.info("Starting scheduled RAG synchronization");
        ragIndexService.syncAll();
    }
}
