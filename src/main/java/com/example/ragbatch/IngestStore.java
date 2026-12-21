package com.example.ragbatch;

import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.ai.document.Document;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * RagTest 와 함께 쓰는 테이블 접근 (ingest_request, document_raw, 벡터 테이블).
 * 테이블은 RagTest 가 만든다. RagTest 쪽 엔티티(IngestRequest, DocumentRaw)를 바꾸면 여기 SQL 도 맞춰야 한다.
 */
@Repository
public class IngestStore {

    private final JdbcTemplate jdbc;
    private final String vectorTable;

    public IngestStore(JdbcTemplate jdbc, @Value("${spring.ai.vectorstore.pgvector.table-name}") String vectorTable) {
        if (!vectorTable.matches("[A-Za-z_][A-Za-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("벡터 테이블 이름이 올바르지 않습니다: " + vectorTable);
        }
        this.jdbc = jdbc;
        this.vectorTable = vectorTable;
    }

    // ---------------------------------------------------------------- 대기열

    public List<Request> pending(int limit) {
        return jdbc.query("select id, doc_key, version, total_chunks from ingest_request "
                        + "where status = 'PENDING' order by id limit ?",
                (rs, i) -> new Request(rs.getLong("id"), rs.getString("doc_key"), rs.getInt("version"),
                        rs.getInt("total_chunks")),
                limit);
    }

    /** PENDING 인 요청만 RUNNING 으로 바꾼다. 다른 실행(수동 실행 등)이 먼저 가져갔으면 false */
    public boolean claim(long id) {
        return jdbc.update("update ingest_request set status = 'RUNNING', attempts = attempts + 1, "
                + "started_at = now(), finished_at = null where id = ? and status = 'PENDING'", id) == 1;
    }

    public void complete(long id) {
        jdbc.update("update ingest_request set status = 'COMPLETED', finished_at = now(), error = null where id = ?", id);
    }

    public void fail(long id, String error) {
        jdbc.update("update ingest_request set status = 'FAILED', finished_at = now(), error = ? where id = ?",
                truncate(error), id);
    }

    public void cancel(long id, String reason) {
        jdbc.update("update ingest_request set status = 'CANCELED', finished_at = now(), error = ? where id = ?",
                truncate(reason), id);
    }

    /** 이 서버가 처리 도중 꺼져서 RUNNING 으로 남은 요청을 다시 PENDING 으로 (다음 실행 때 이어서 처리) */
    public int requeueInterrupted() {
        return jdbc.update("update ingest_request set status = 'PENDING', error = '배치 서버 재시작으로 중단됨' "
                + "where status = 'RUNNING'");
    }

    // ---------------------------------------------------------------- 원본

    public Optional<Raw> raw(String docKey, int version) {
        return jdbc.query("select content, content_hash, loaded_at, doc_type from document_raw where doc_key = ? and version = ?",
                (rs, i) -> {
                    Timestamp loadedAt = rs.getTimestamp("loaded_at");
                    return new Raw(rs.getString("content"), rs.getString("content_hash"),
                            loadedAt == null ? Instant.now() : loadedAt.toInstant(), rs.getString("doc_type"));
                }, docKey, version).stream().findFirst();
    }

    public int latestVersion(String docKey) {
        Integer v = jdbc.queryForObject("select max(version) from document_raw where doc_key = ?", Integer.class, docKey);
        return v == null ? 0 : v;
    }

    // ---------------------------------------------------------------- 벡터 테이블

    /** 새 버전 청크를 다 넣은 뒤 같은 문서의 다른 버전(또는 버전 없는 예전) 청크를 지운다. 이름은 NFC/NFD 둘 다 */
    public int deleteOtherVersions(String docKey, int version) {
        return jdbc.update(("delete from %s where metadata->>'source' in (?, ?) "
                        + "and (metadata->>'version' is null or metadata->>'version' <> ?)").formatted(vectorTable),
                Normalizer.normalize(docKey, Normalizer.Form.NFC), Normalizer.normalize(docKey, Normalizer.Form.NFD),
                String.valueOf(version));
    }

    // ---------------------------------------------------------------- 법령 (조문·항 단위로 고치기, RagTest DocumentQueryService 와 같은 SQL)

    /** 이 문서의 청크 id → chunk_hash (조문·항 단위 청크가 아니면 hash 는 null) */
    public Map<String, String> chunkHashes(String docKey) {
        Map<String, String> hashes = new HashMap<>();
        jdbc.query("select id::text as id, metadata->>'chunk_hash' as hash from %s where metadata->>'source' in (?, ?)"
                        .formatted(vectorTable),
                rs -> {
                    hashes.put(rs.getString("id"), rs.getString("hash"));
                }, Normalizer.normalize(docKey, Normalizer.Form.NFC), Normalizer.normalize(docKey, Normalizer.Form.NFD));
        return hashes;
    }

    /** 내용(임베딩)은 그대로 두고 메타데이터만 바꾼다. 이미 같으면 건드리지 않는다 */
    public int updateMetadata(List<Document> chunks) {
        if (chunks.isEmpty()) {
            return 0;
        }
        int[] counts = jdbc.batchUpdate(
                "update %s set metadata = ?::json where id = ?::uuid and metadata::jsonb is distinct from ?::jsonb"
                        .formatted(vectorTable),
                chunks.stream().map(d -> {
                    String json = LawChunker.metadataJson(d.getMetadata());
                    return new Object[]{json, d.getId(), json};
                }).toList());
        return Arrays.stream(counts).map(c -> Math.max(c, 0)).sum();
    }

    public int deleteByIds(Collection<String> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        int[] counts = jdbc.batchUpdate("delete from %s where id = ?::uuid".formatted(vectorTable),
                ids.stream().map(id -> new Object[]{id}).toList());
        return Arrays.stream(counts).map(c -> Math.max(c, 0)).sum();
    }

    private static String truncate(String s) {
        return s == null || s.length() <= 2000 ? s : s.substring(0, 2000);
    }

    public record Request(long id, String docKey, int version, int totalChunks) {
    }

    /** @param docType null = 일반 문서, "law" = 법령(조문·항 단위) */
    public record Raw(String content, String contentHash, Instant loadedAt, String docType) {

        public boolean isLaw() {
            return LawChunker.DOC_TYPE.equals(docType);
        }

        public List<Document> chunks(String docKey, int version) {
            return isLaw()
                    ? LawChunker.chunksOf(docKey, version, content, contentHash, loadedAt)
                    : ChunkSplitter.chunksOf(docKey, version, content, contentHash, loadedAt);
        }
    }
}
