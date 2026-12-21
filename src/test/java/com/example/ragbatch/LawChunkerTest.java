package com.example.ragbatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

/**
 * RagTest 의 LawChunker 와 같은 결과가 나오는지 확인한다. FINGERPRINT 는 RagTest 의 LawChunkerTest 와 같은 값이다.
 * 예제(src/test/resources/law/sample-law.txt)는 실제 법령이 아닌 같은 형식의 가상 문서다.
 */
class LawChunkerTest {

    /** RagTest LawChunkerTest.FINGERPRINT 와 같아야 한다 */
    static final String FINGERPRINT = "9d2634d7b09a30299662c9337995b7bda62b5f31480728a978b7e88957bfb2e5";
    static final Instant AT = Instant.parse("2026-12-21T00:00:00Z");

    static String sample() throws IOException {
        try (InputStream in = LawChunkerTest.class.getResourceAsStream("/law/sample-law.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }

    @Test
    void RagTest와_같은_청크() throws IOException {
        List<Document> chunks = LawChunker.chunksOf("은하수.txt", 1, sample(), "rawhash", AT);
        StringBuilder sb = new StringBuilder();
        for (Document d : chunks) {
            sb.append(d.getId()).append('\n').append(d.getText()).append('\n')
                    .append(LawChunker.metadataJson(d.getMetadata())).append('\n');
        }
        assertThat(chunks).hasSize(9);
        assertThat(LawChunker.sha256(sb.toString())).isEqualTo(FINGERPRINT);
    }

    @Test
    void 개정본은_바뀐_조항만_임베딩_대상() throws IOException {
        List<Document> v1 = LawChunker.chunksOf("은하수.txt", 1, sample(), "a", AT);
        Map<String, String> existing = new java.util.HashMap<>();
        v1.forEach(d -> existing.put(d.getId(), (String) d.getMetadata().get("chunk_hash")));

        List<Document> v2 = LawChunker.chunksOf("은하수.txt", 2, sample().replace("3년간", "5년간"), "b", AT);
        LawChunker.Diff diff = LawChunker.diff(v2, existing);

        assertThat(diff.toEmbed()).extracting(Document::getId)
                .containsExactly(LawChunker.chunkId("은하수.txt", "제4조 제3항"));
        assertThat(diff.unchanged()).hasSize(8);
        assertThat(diff.removed()).isEmpty();
    }
}
