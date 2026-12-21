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
                new IngestStore.Raw(ChunkSplitterTest.fixture(), "h", Instant.parse("2026-12-21T00:00:00Z"), null)));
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

    // ---------------------------------------------------------------- 법령

    private static final Instant AT = Instant.parse("2026-12-21T00:00:00Z");

    /** v1 이 들어가 있고, v2 에서 제4조 제3항·제4조 제1항이 바뀐 상태 */
    private IngestJobConfig.RawChunkReader lawReader(java.util.Map<String, String> stored) throws Exception {
        String v2 = LawChunkerTest.sample().replace("3년간", "5년간").replace("구역 관리자를 둔다", "구역 관리자 2명을 둔다");
        when(store.raw("은하수.txt", 2)).thenReturn(Optional.of(new IngestStore.Raw(v2, "h2", AT, "law")));
        when(store.chunkHashes("은하수.txt")).thenReturn(stored);
        return new IngestJobConfig.RawChunkReader(store, "은하수.txt", 2);
    }

    private static java.util.Map<String, String> v1Hashes() throws Exception {
        java.util.Map<String, String> hashes = new java.util.HashMap<>();
        LawChunker.chunksOf("은하수.txt", 1, LawChunkerTest.sample(), "h1", AT)
                .forEach(d -> hashes.put(d.getId(), (String) d.getMetadata().get("chunk_hash")));
        return hashes;
    }

    @Test
    void 법령은_바뀐_조항만_읽는다() throws Exception {
        var reader = lawReader(v1Hashes());
        reader.open(new ExecutionContext());

        assertThat(readAll(reader)).extracting(d -> d.getMetadata().get("chunk_key"))
                .containsExactly("제4조 제1항", "제4조 제3항");
    }

    @Test
    void 법령은_재시작하면_다시_비교해서_이미_고친_조항을_건너뛴다() throws Exception {
        java.util.Map<String, String> stored = v1Hashes();
        var first = lawReader(stored);
        ExecutionContext context = new ExecutionContext();
        first.open(context);
        Document done = first.read();             // 제4조 제1항을 저장하고 커밋한 뒤 실패했다고 본다
        first.update(context);
        first.close();
        stored.put(done.getId(), (String) done.getMetadata().get("chunk_hash"));

        var restarted = lawReader(stored);
        restarted.open(context);                   // 저장된 읽은 개수(1)로 건너뛰면 남은 하나를 놓친다

        assertThat(readAll(restarted)).extracting(d -> d.getMetadata().get("chunk_key")).containsExactly("제4조 제3항");
    }
}
