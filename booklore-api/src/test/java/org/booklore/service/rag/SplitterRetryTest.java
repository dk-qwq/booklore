package org.booklore.service.rag;

import org.booklore.model.enums.RagIndexStatus;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SplitterRetryTest extends RagIndexFixture {
    @Test
    void failedFirstSplitPublishesNothingAndRetriesSameFile() {
        var failure = new IllegalStateException("splitter timeout");
        when(extractor.extract(path)).thenThrow(failure).thenReturn(List.of(new EpubChunk(0, "text", null)));
        assertSame(failure, assertThrows(IllegalStateException.class, () -> service.indexFile(1L)));
        var failed = rows.get(1L);
        assertEquals(RagIndexStatus.FAILED, failed.getStatus());
        assertNull(failed.getActiveRevision());
        assertNull(failed.getPendingRevision());
        verify(store, never()).upsertChunks(any(), anyList(), anyList());

        assertTrue(service.indexIfChanged(1L));
        var restored = rows.get(1L);
        assertEquals(RagIndexStatus.READY, restored.getStatus());
        assertEquals(service.loadSource(1L).revision(), restored.getActiveRevision());
        assertNull(restored.getFailureReason());
        assertFalse(service.indexIfChanged(1L));
        verify(store).upsertChunks(any(), anyList(), anyList());
    }
}
