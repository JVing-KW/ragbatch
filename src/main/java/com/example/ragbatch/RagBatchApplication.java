package com.example.ragbatch;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * RagTest 문서 배치 서버.
 * <p>
 * RagTest 가 큰 문서(청크 9개 이상)를 올리면 원본(document_raw)을 저장하고 대기열(ingest_request)에 PENDING 으로 넣는다.
 * 이 서버는 정해진 시간(ragbatch.cron)에 PENDING 을 가져가 Spring Batch 로 임베딩(Colab Ollama bge-m3)하고
 * 같은 벡터 테이블에 저장한다. 두 서버는 RDS 만 함께 쓰고 서로 직접 호출하지 않는다.
 */
@SpringBootApplication
@EnableScheduling
public class RagBatchApplication {

    public static void main(String[] args) {
        SpringApplication.run(RagBatchApplication.class, args);
    }
}
