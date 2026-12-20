package com.example.ragbatch;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobInstanceAlreadyCompleteException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 정해진 시간(ragbatch.cron, 한국 시간)마다 대기열을 처리한다.
 * <ul>
 *   <li>Colab(Ollama)이 꺼져 있으면 아무것도 하지 않고 다음 실행을 기다린다 (요청은 PENDING 그대로)</li>
 *   <li>요청마다 documentIngestJob 을 한 번씩, 차례로 돌린다</li>
 *   <li>처리 도중 Colab 이 꺼지면 남은 요청은 다음 실행으로 미룬다</li>
 * </ul>
 */
@Component
public class IngestRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(IngestRunner.class);

    private final IngestStore store;
    private final OllamaHealth ollamaHealth;
    private final JobOperator jobOperator;
    private final JobRepository jobRepository;
    private final Job documentIngestJob;
    private final ApplicationContext context;
    private final int maxRequestsPerRun;
    private final boolean runOnce;

    public IngestRunner(IngestStore store, OllamaHealth ollamaHealth, JobOperator jobOperator,
                        JobRepository jobRepository, Job documentIngestJob, ApplicationContext context,
                        @Value("${ragbatch.max-requests-per-run:20}") int maxRequestsPerRun,
                        @Value("${ragbatch.run-once:false}") boolean runOnce) {
        this.store = store;
        this.ollamaHealth = ollamaHealth;
        this.jobOperator = jobOperator;
        this.jobRepository = jobRepository;
        this.documentIngestJob = documentIngestJob;
        this.context = context;
        this.maxRequestsPerRun = maxRequestsPerRun;
        this.runOnce = runOnce;
    }

    /** 시작할 때: 지난번에 처리 도중 꺼진 흔적을 정리한다. run-once 면 한 번 처리하고 끝낸다 */
    @Override
    public void run(ApplicationArguments args) {
        if (!runOnce) {
            recoverInterrupted();
            log.info("배치 서버 시작. 다음 실행 시각은 cron 설정을 따릅니다");
            return;
        }
        // 수동 실행: 스케줄 서버가 처리 중일 수 있으므로 RUNNING 은 건드리지 않는다
        int code = 0;
        try {
            runPending();
        } catch (RuntimeException e) {
            log.error("수동 실행 실패", e);
            code = 1;
        }
        int exit = code;
        System.exit(SpringApplication.exit(context, () -> exit));
    }

    @Scheduled(cron = "${ragbatch.cron}", zone = "Asia/Seoul")
    public void scheduled() {
        if (!runOnce) {
            runPending();
        }
    }

    /** @return 이번 실행에서 처리를 끝낸(완료) 요청 수 */
    public synchronized int runPending() {
        var requests = store.pending(maxRequestsPerRun);
        if (requests.isEmpty()) {
            log.info("대기 중인 문서가 없습니다");
            return 0;
        }
        if (!ollamaHealth.isUp()) {
            log.warn("Colab(Ollama)이 응답하지 않아 대기 문서 {}건을 다음 실행으로 미룹니다", requests.size());
            return 0;
        }
        log.info("대기 문서 {}건 처리 시작", requests.size());
        int completed = 0;
        for (IngestStore.Request request : requests) {
            Outcome outcome = process(request);
            if (outcome == Outcome.COMPLETED) {
                completed++;
            }
            if (outcome == Outcome.FAILED && !ollamaHealth.isUp()) {
                log.warn("처리 중 Colab 이 꺼졌습니다. 남은 문서는 다음 실행으로 미룹니다");
                break;
            }
        }
        log.info("이번 실행 완료: {}건", completed);
        return completed;
    }

    enum Outcome { COMPLETED, FAILED, CANCELED, SKIPPED }

    Outcome process(IngestStore.Request request) {
        if (!store.claim(request.id())) {
            return Outcome.SKIPPED;   // 그 사이 취소됐거나 다른 실행이 가져감
        }
        // 대기하는 동안 같은 문서의 더 새 버전이 바로 저장됐으면, 오래된 버전으로 덮어쓰지 않는다
        int latest = store.latestVersion(request.docKey());
        if (latest != request.version()) {
            store.cancel(request.id(), "더 새 버전(v" + latest + ")이 있어 취소");
            log.info("#{} {} v{}: 더 새 버전 v{} 이 있어 취소", request.id(), request.docKey(), request.version(), latest);
            return Outcome.CANCELED;
        }
        JobParameters params = new JobParametersBuilder()
                .addLong("requestId", request.id())
                .addString("docKey", request.docKey(), false)
                .addLong("version", (long) request.version(), false)
                .toJobParameters();
        long started = System.currentTimeMillis();
        try {
            // 같은 requestId 로 실패한 적이 있으면 Spring Batch 가 그 지점부터 이어서 실행한다
            JobExecution execution = jobOperator.start(documentIngestJob, params);
            if (execution.getStatus() == BatchStatus.COMPLETED) {
                store.complete(request.id());
                log.info("#{} {} v{}: {}청크 완료 ({}초)", request.id(), request.docKey(), request.version(),
                        request.totalChunks(), (System.currentTimeMillis() - started) / 1000);
                return Outcome.COMPLETED;
            }
            String error = failureSummary(execution);
            store.fail(request.id(), error);
            log.warn("#{} {} v{}: 실패 - {}", request.id(), request.docKey(), request.version(), error);
            return Outcome.FAILED;
        } catch (JobInstanceAlreadyCompleteException e) {
            // 작업은 끝났는데 상태를 바꾸기 전에 서버가 꺼진 경우
            store.complete(request.id());
            return Outcome.COMPLETED;
        } catch (Exception e) {
            store.fail(request.id(), rootMessage(e));
            log.warn("#{} {} v{}: 시작 실패", request.id(), request.docKey(), request.version(), e);
            return Outcome.FAILED;
        }
    }

    /** 처리 도중 서버가 꺼지면 배치 실행 이력은 '실행 중'으로, 요청은 RUNNING 으로 남는다. 둘 다 정리한다 */
    void recoverInterrupted() {
        for (JobExecution execution : jobRepository.findRunningJobExecutions(IngestJobConfig.JOB_NAME)) {
            try {
                jobOperator.recover(execution);
                log.warn("중단된 배치 실행 #{} 을 실패로 표시했습니다 (다음 실행 때 이어서 처리)", execution.getId());
            } catch (RuntimeException e) {
                log.warn("배치 실행 #{} 정리 실패: {}", execution.getId(), e.getMessage());
            }
        }
        int requeued = store.requeueInterrupted();
        if (requeued > 0) {
            log.warn("처리 도중 중단된 요청 {}건을 다시 대기열에 넣었습니다", requeued);
        }
    }

    /** 실패한 단계의 종료 설명에서 가장 안쪽 원인(Caused by) 한 줄 */
    static String failureSummary(JobExecution e) {
        if (!e.getAllFailureExceptions().isEmpty()) {
            return rootMessage(e.getAllFailureExceptions().getFirst());
        }
        String description = e.getStepExecutions().stream()
                .map(step -> step.getExitStatus().getExitDescription())
                .filter(d -> d != null && !d.isBlank())
                .findFirst()
                .orElse(e.getExitStatus().getExitDescription());
        if (description == null || description.isBlank()) {
            return "실패 (" + e.getStatus() + ")";
        }
        String line = description.lines().findFirst().orElse("");
        for (String l : description.lines().toList()) {
            if (l.startsWith("Caused by: ")) {
                line = l.substring("Caused by: ".length());
            }
        }
        return line;
    }

    static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }
}
