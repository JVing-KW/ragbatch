package com.example.ragbatch;

import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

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
        return jdbc.query("select content, content_hash, loaded_at from document_raw where doc_key = ? and version = ?",
                (rs, i) -> {
                    Timestamp loadedAt = rs.getTimestamp("loaded_at");
                    return new Raw(rs.getString("content"), rs.getString("content_hash"),
                            loadedAt == null ? Instant.now() : loadedAt.toInstant());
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

    private static String truncate(String s) {
        return s == null || s.length() <= 2000 ? s : s.substring(0, 2000);
    }

    public record Request(long id, String docKey, int version, int totalChunks) {
    }

    public record Raw(String content, String contentHash, Instant loadedAt) {
    }
}
