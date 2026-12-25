package org.booklore.service.rag;

import io.documentnode.epub4j.domain.Book;
import io.documentnode.epub4j.domain.Resource;
import io.documentnode.epub4j.epub.EpubWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

final class RagEpubFixture {
    private RagEpubFixture() {}

    static Path write(Path dir, String... bodies) throws IOException {
        Book book = new Book();
        book.getMetadata().addTitle("Alice");
        for (int i = 0; i < bodies.length; i++) {
            String html = """
                    <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
                    <head><title>Chapter %d</title></head><body>%s</body></html>
                    """.formatted(i, bodies[i]);
            book.addSection("Chapter " + i, new Resource(html.getBytes(StandardCharsets.UTF_8), "ch" + i + ".xhtml"));
        }
        var path = Files.createTempFile(dir, "alice-", ".epub");
        try (var out = Files.newOutputStream(path)) {
            new EpubWriter().write(book, out);
        }
        return path;
    }
}
