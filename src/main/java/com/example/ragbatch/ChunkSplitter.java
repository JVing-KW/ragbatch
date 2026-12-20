package com.example.ragbatch;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;

/**
 * 원본을 청크로 나눈다. <b>RagTest 의 DocumentIngestionService.chunksOf 와 똑같아야 한다.</b>
 * (분할 크기 500 토큰 / 겹침 50, id = (문서 이름, 버전, 순번)의 UUID, 메타데이터 4개)
 * 다르면 RagTest 가 센 청크 수와 맞지 않고, 재시작·재업로드 때 청크가 중복된다.
 * ChunkSplitterTest 가 RagTest 에서 뽑은 값과 비교한다.
 */
public final class ChunkSplitter {

    private static final TokenTextSplitter SPLITTER = TokenTextSplitter.builder()
            .withChunkSize(500)
            .withChunkOverlap(50)
            .build();

    private ChunkSplitter() {
    }

    public static List<Document> chunksOf(String name, int version, String text, String hash, Instant uploadedAt) {
        Map<String, Object> metadata = Map.of(
                "source", name,
                "uploaded_at", uploadedAt.toString(),
                "version", version,
                "content_hash", hash);
        List<Document> split = SPLITTER.apply(List.of(new Document(text, metadata)));
        List<Document> chunks = new ArrayList<>(split.size());
        for (int i = 0; i < split.size(); i++) {
            Document d = split.get(i);
            chunks.add(Document.builder().id(chunkId(name, version, i)).text(d.getText()).metadata(d.getMetadata()).build());
        }
        return chunks;
    }

    static String chunkId(String name, int version, int index) {
        return UUID.nameUUIDFromBytes((name + "\u0000" + version + "\u0000" + index).getBytes(StandardCharsets.UTF_8))
                .toString();
    }
}
