package org.booklore.service.rag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.booklore.model.enums.BookFileType;
import org.booklore.repository.BookRepository;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class RagStartupService {

    private final BookRepository bookRepository;

    @EventListener(ApplicationReadyEvent.class)
    public void initialize() {
        var books = bookRepository.findAllWithMetadata();
        log.info("Total books: {}", books.size());

        for (var book : books) {
            for (var file : book.getBookFiles()) {
                if (!file.isBookFormat() || file.getBookType() != BookFileType.EPUB) {
                    continue;
                }

                log.info(
                        "Book: {}, File = {}, Path: {}, Hash: {}",
                        book.getId(),
                        file.getId(),
                        file.getFullFilePath(),
                        file.getCurrentHash()
                );
            }
        }
    }
}
