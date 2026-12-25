package org.booklore.service.rag;

import org.booklore.model.enums.RagIndexStatus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MultiLevelIndexTest extends RagIndexFixture {
    private final EpubLocator start = new EpubLocator(0, "a.xhtml", "开头", 0, 0, 1, "甲", "", "");
    private final EpubChunk leaf = new EpubChunk(0, "甲", start);

    @Test
    void embedsAndPublishesTheExpandedListAndSkipsAnUnchangedRevision() {
        var originals = List.of(leaf);
        var expanded = List.of(leaf, new EpubChunk(1, "概括", start, 1));
        var vectors = List.of(List.of(1f), List.of(2f));
        when(extractor.extract(path)).thenReturn(originals);
        when(summaries.expandWithSummaries(anyLong(), eq(originals), any())).thenReturn(expanded);
        when(embeddings.embedDocuments("book.epub", List.of("甲", "概括"))).thenReturn(vectors);
        when(store.countChunks(eq(1L), anyString())).thenReturn(2L);

        assertEquals(2, service.indexFile(1L));
        assertEquals(RagIndexStatus.READY, rows.get(1L).getStatus());
        assertEquals(2, rows.get(1L).getChunkCount());
        assertFalse(service.indexIfChanged(1L));
        verify(summaries).expandWithSummaries(anyLong(), eq(originals), any());
        verify(embeddings).embedDocuments("book.epub", List.of("甲", "概括"));
        verify(store).upsertChunks(eq(service.loadSource(1L)), eq(expanded), eq(vectors));
    }

    @Test
    void resumeOnlyEmbedsHolesAndPublishesTheFullCount() {
        var missing = new EpubChunk(1, "乙", start);
        var chunks = List.of(leaf, missing, new EpubChunk(2, "摘要", start, 1));
        when(summaries.expandWithSummaries(anyLong(), anyList(), any())).thenReturn(chunks);
        when(store.reusableChunks(any(), eq(chunks))).thenReturn(java.util.Set.of(0, 2));
        when(store.countChunks(eq(1L), anyString())).thenReturn(3L);
        when(embeddings.embedDocuments("book.epub", List.of("乙"))).thenReturn(List.of(List.of(1f)));

        assertEquals(3, service.indexFile(1L));
        verify(embeddings, only()).embedDocuments("book.epub", List.of("乙"));
        verify(store).upsertChunks(any(), eq(List.of(missing)), anyList());
        assertEquals(3, rows.get(1L).getChunkCount());
    }

    @Test
    void summaryFailureCannotPublishOnlyTheLeaves() {
        when(extractor.extract(path)).thenReturn(List.of(leaf));
        when(summaries.expandWithSummaries(anyLong(), eq(List.of(leaf)), any())).thenThrow(new IllegalStateException("summary failed"));
        assertThrows(IllegalStateException.class, () -> service.indexFile(1L));
        assertEquals(RagIndexStatus.FAILED, rows.get(1L).getStatus());
        assertNull(rows.get(1L).getActiveRevision());
        verify(store, never()).upsertChunks(any(), anyList(), anyList());
    }
}
