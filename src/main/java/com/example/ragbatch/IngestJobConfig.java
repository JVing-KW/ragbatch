package com.example.ragbatch;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.item.support.AbstractItemCountingItemStreamItemReader;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 문서 하나를 처리하는 배치 작업.
 *
 * <pre>
 * documentIngestJob (파라미터: requestId 로 작업을 구분, docKey·version)
 *   1. embedStep   : 원본(document_raw)을 청크로 나눠 {chunk-size}개씩 임베딩 → 벡터 테이블에 저장. 묶음마다 커밋
 *   2. cleanupStep : 새 버전 청크가 다 들어간 뒤 같은 문서의 이전 버전 청크를 지운다
 * </pre>
 *
 * 중간에 실패해도 이전 버전 청크는 남아 있어 검색은 계속 된다. 같은 requestId 로 다시 시작하면
 * Spring Batch 가 실패한 지점(마지막 커밋 다음 묶음)부터 이어 간다.
 */
@Configuration
public class IngestJobConfig {

    public static final String JOB_NAME = "documentIngestJob";
    private static final Logger log = LoggerFactory.getLogger(IngestJobConfig.class);

    @Bean
    Job documentIngestJob(JobRepository jobRepository, Step embedStep, Step cleanupStep) {
        return new JobBuilder(JOB_NAME, jobRepository)
                .start(embedStep)
                .next(cleanupStep)
                .build();
    }

    @Bean
    Step embedStep(JobRepository jobRepository, PlatformTransactionManager transactionManager,
                   RawChunkReader rawChunkReader, ItemWriter<Document> vectorStoreWriter,
                   @Value("${ragbatch.chunk-size:10}") int chunkSize) {
        return new StepBuilder("embedStep", jobRepository)
                .<Document, Document>chunk(chunkSize)
                .reader(rawChunkReader)
                .writer(vectorStoreWriter)
                .transactionManager(transactionManager)
                .build();
    }

    @Bean
    Step cleanupStep(JobRepository jobRepository, PlatformTransactionManager transactionManager, IngestStore store) {
        return new StepBuilder("cleanupStep", jobRepository)
                .tasklet((contribution, context) -> {
                    var params = context.getStepContext().getJobParameters();
                    String docKey = (String) params.get("docKey");
                    int version = ((Number) params.get("version")).intValue();
                    int deleted = store.deleteOtherVersions(docKey, version);
                    log.info("{} v{}: 이전 버전 청크 {}개 삭제", docKey, version, deleted);
                    return RepeatStatus.FINISHED;
                }, transactionManager)
                .build();
    }

    /** 청크 묶음을 임베딩해서 저장한다 (PgVectorStore: 임베딩 → id 기준 upsert). 같은 트랜잭션에서 커밋된다 */
    @Bean
    ItemWriter<Document> vectorStoreWriter(VectorStore vectorStore) {
        return chunk -> vectorStore.add(List.copyOf(chunk.getItems()));
    }

    @Bean
    @StepScope
    RawChunkReader rawChunkReader(IngestStore store,
                                  @Value("#{jobParameters['docKey']}") String docKey,
                                  @Value("#{jobParameters['version']}") Long version) {
        return new RawChunkReader(store, docKey, version.intValue());
    }

    /**
     * 원본 하나를 청크로 나눠 하나씩 내준다. 몇 개를 읽었는지 실행 정보에 저장되므로 재시작하면
     * 이미 커밋한 청크는 건너뛴다. 청크는 매번 같은 결과가 나오므로 다시 나눠도 순서가 같다.
     */
    public static class RawChunkReader extends AbstractItemCountingItemStreamItemReader<Document> {

        private final IngestStore store;
        private final String docKey;
        private final int version;
        private List<Document> chunks = List.of();

        RawChunkReader(IngestStore store, String docKey, int version) {
            this.store = store;
            this.docKey = docKey;
            this.version = version;
            setName("rawChunkReader");
        }

        @Override
        protected void doOpen() {
            IngestStore.Raw raw = store.raw(docKey, version)
                    .orElseThrow(() -> new IllegalStateException("원본이 없습니다: " + docKey + " v" + version));
            chunks = ChunkSplitter.chunksOf(docKey, version, raw.content(), raw.contentHash(), raw.loadedAt());
            setMaxItemCount(chunks.size());
        }

        @Override
        protected Document doRead() {
            int index = getCurrentItemCount() - 1;   // 부모 클래스가 읽기 전에 1 올려 둔다
            return index < chunks.size() ? chunks.get(index) : null;
        }

        @Override
        protected void doClose() {
            chunks = List.of();
        }
    }
}
