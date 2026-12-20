package com.example.ragbatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.context.ApplicationContext;

class IngestRunnerTest {

    private final IngestStore store = mock(IngestStore.class);
    private final OllamaHealth health = mock(OllamaHealth.class);
    private final JobOperator jobOperator = mock(JobOperator.class);
    private final Job job = mock(Job.class);
    private final IngestRunner runner = new IngestRunner(store, health, jobOperator, mock(JobRepository.class), job,
            mock(ApplicationContext.class), 20, false);

    private static final IngestStore.Request REQ = new IngestStore.Request(5, "긴문서.txt", 2, 30);

    private JobExecution execution(BatchStatus status) {
        JobExecution e = mock(JobExecution.class);
        when(e.getStatus()).thenReturn(status);
        when(e.getAllFailureExceptions()).thenReturn(List.of(new RuntimeException("x", new IllegalStateException("Colab 꺼짐"))));
        return e;
    }

    @Test
    void Colab이_꺼져_있으면_가져가지_않고_다음_실행으로_미룬다() throws Exception {
        when(store.pending(20)).thenReturn(List.of(REQ));
        when(health.isUp()).thenReturn(false);

        assertThat(runner.runPending()).isZero();

        verify(store, never()).claim(anyLong());
        verify(jobOperator, never()).start(any(Job.class), any(JobParameters.class));
    }

    @Test
    void 처리에_성공하면_완료로_바꾼다() throws Exception {
        when(store.pending(20)).thenReturn(List.of(REQ));
        when(health.isUp()).thenReturn(true);
        when(store.claim(5)).thenReturn(true);
        when(store.latestVersion("긴문서.txt")).thenReturn(2);
        JobExecution done = execution(BatchStatus.COMPLETED);
        when(jobOperator.start(any(Job.class), any(JobParameters.class))).thenReturn(done);

        assertThat(runner.runPending()).isEqualTo(1);

        verify(store).complete(5);
    }

    @Test
    void 실패하면_원인과_함께_실패로_바꾸고_Colab이_꺼졌으면_나머지는_미룬다() throws Exception {
        var second = new IngestStore.Request(6, "다른문서.txt", 1, 12);
        when(store.pending(20)).thenReturn(List.of(REQ, second));
        when(health.isUp()).thenReturn(true, false);
        when(store.claim(5)).thenReturn(true);
        when(store.latestVersion("긴문서.txt")).thenReturn(2);
        JobExecution failed = execution(BatchStatus.FAILED);
        when(jobOperator.start(any(Job.class), any(JobParameters.class))).thenReturn(failed);

        runner.runPending();

        verify(store).fail(5, "IllegalStateException: Colab 꺼짐");
        verify(store, never()).claim(6);
    }

    @Test
    void 기다리는_동안_더_새_버전이_저장됐으면_취소한다() throws Exception {
        when(store.claim(5)).thenReturn(true);
        when(store.latestVersion("긴문서.txt")).thenReturn(3);

        assertThat(runner.process(REQ)).isEqualTo(IngestRunner.Outcome.CANCELED);

        verify(store).cancel(org.mockito.ArgumentMatchers.eq(5L), anyString());
        verify(jobOperator, never()).start(any(Job.class), any(JobParameters.class));
    }

    @Test
    void 다른_실행이_먼저_가져갔으면_건너뛴다() throws Exception {
        when(store.claim(5)).thenReturn(false);

        assertThat(runner.process(REQ)).isEqualTo(IngestRunner.Outcome.SKIPPED);

        verify(jobOperator, never()).start(any(Job.class), any(JobParameters.class));
    }
}
