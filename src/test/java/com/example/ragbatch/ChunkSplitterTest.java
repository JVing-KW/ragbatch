package com.example.ragbatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

/**
 * RagTest 와 청크 규칙이 같은지 확인한다. 기대값은 RagTest 의 DocumentIngestionService.chunksOf 로
 * 같은 입력을 나눠서 뽑은 것이다 (2026-12-21). RagTest 의 청크 규칙을 바꾸면 기대값도 다시 뽑는다.
 */
class ChunkSplitterTest {

    static String fixture() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 20; i++) {
            sb.append("제").append(i).append("장. ")
                    .append(("청크 규칙 비교용 문단 " + i + " 입니다. Spring Batch and RAG. ").repeat(30)).append("\n\n");
        }
        return sb.toString().strip();
    }

    @Test
    void RagTest와_같은_청크_같은_id를_만든다() throws Exception {
        List<Document> chunks = ChunkSplitter.chunksOf("골든.txt", 3, fixture(), "h", Instant.parse("2026-12-21T00:00:00Z"));

        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Document d : chunks) {
            // parent_document_id 는 분할할 때마다 새로 정해지는 임의 값이라 비교에서 뺀다
            var metadata = new TreeMap<>(d.getMetadata());
            metadata.remove("parent_document_id");
            md.update((d.getId() + "|" + d.getText() + "|" + metadata + "\n").getBytes(StandardCharsets.UTF_8));
        }
        assertThat(chunks).hasSize(36);
        assertThat(chunks.getFirst().getId()).isEqualTo("990da958-f40f-38ae-9bd5-ef9d4fa212fc");
        assertThat(HexFormat.of().formatHex(md.digest()))
                .isEqualTo("7e86051aec47d81a4b61e4c5f4fb108723a752a4aa08b2af3da4102e9c442700");
    }
}
