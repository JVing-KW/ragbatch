package com.example.ragbatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.batch.infrastructure.item.ExecutionContext;

class RawChunkReaderTest {

    private final IngestStore store = mock(IngestStore.class);

    private IngestJobConfig.RawChunkReader reader() {
        when(store.raw("골든.txt", 2)).thenReturn(Optional.of(
                new IngestStore.Raw(ChunkSplitterTest.fixture(), "h", Instant.parse("2026-12-21T00:00:00Z"))));
        return new IngestJobConfig.RawChunkReader(store, "골든.txt", 2);
    }

    private static List<Document> readAll(IngestJobConfig.RawChunkReader reader) throws Exception {
        List<Document> items = new ArrayList<>();
        for (Document d; (d = reader.read()) != null; ) {
            items.add(d);
        }
        return items;
    }

    @Test
    void 원본의_청크를_순서대로_모두_읽는다() throws Exception {
        var reader = reader();
        reader.open(new ExecutionContext());

        List<Document> items = readAll(reader);

        assertThat(items).hasSize(36);
        assertThat(items).allSatisfy(d -> assertThat(d.getMetadata()).containsEntry("version", 2));
    }

    @Test
    void 재시작하면_저장된_위치_다음부터_읽는다() throws Exception {
        var first = reader();
        ExecutionContext context = new ExecutionContext();
        first.open(context);
        for (int i = 0; i < 20; i++) {
            first.read();
        }
        first.update(context);   // 20개까지 커밋된 상태를 저장
        first.close();

        var restarted = reader();
        restarted.open(context);
        List<Document> rest = readAll(restarted);

        var fresh = reader();
        fresh.open(new ExecutionContext());
        List<String> expected = readAll(fresh).subList(20, 36).stream().map(Document::getId).toList();
        assertThat(rest).extracting(Document::getId).isEqualTo(expected);
    }
}
