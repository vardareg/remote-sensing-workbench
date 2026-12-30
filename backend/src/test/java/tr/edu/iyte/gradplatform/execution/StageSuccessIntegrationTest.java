package tr.edu.iyte.gradplatform.execution;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.workflow.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PortDirection.*;

@SpringBootTest
class StageSuccessIntegrationTest {
    @TempDir static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Plugins {
        @Bean
        DataIngestor split() {
            return fixture(DataIngestor.class, "split", PluginCategory.DATA_INGESTOR,
                    new PortDefinition("forward", OUTPUT, UPLOADED_GEOTIFF, true),
                    new PortDefinition("report", OUTPUT, RESULT_BUNDLE, false));
        }

        @Bean
        AnalysisTool finish() {
            return fixture(AnalysisTool.class, "finish", PluginCategory.ANALYSIS_TOOL,
                    new PortDefinition("bundle", OUTPUT, RESULT_BUNDLE, true));
        }

        private <T extends Plugin> T fixture(Class<T> type, String id, PluginCategory category, PortDefinition... outputs) {
            var plugin = mock(type);
            var ports = new ArrayList<>(List.of(outputs));
            ports.add(new PortDefinition("input", INPUT, UPLOADED_GEOTIFF, true));
            when(plugin.descriptor()).thenReturn(new PluginDescriptor(new PluginId(id), new PluginVersion("1.0.0"),
                    id, "Test fixture", category, ports, Set.of(), new ParameterSchema(Map.of())));
            when(plugin.readiness()).thenReturn(PluginReadiness.available());
            return plugin;
        }
    }

    @Autowired @Qualifier("split") DataIngestor split;
    @Autowired @Qualifier("finish") AnalysisTool finish;
    @Autowired ArtifactService artifacts;
    @Autowired PipelineRevisionService revisions;
    @Autowired SubmissionBinder binder;
    @Autowired ExecutionState state;
    @Autowired JobRunner runner;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean ExecutionStateRepository repository;

    private final String pipeline = "success-" + UUID.randomUUID();
    private UUID job;
    private DataReference input;
    private DataReference report;
    private DataReference bundle;

    @BeforeEach
    void prepare() throws IOException {
        input = publish(UPLOADED_GEOTIFF, 1);
        report = publish(RESULT_BUNDLE, 2);
        bundle = publish(RESULT_BUNDLE, 3);
        doReturn(Map.of("forward", input, "report", report)).when(split).execute(anyMap(), anyMap(), any());
        doReturn(Map.of("bundle", bundle)).when(finish).execute(anyMap(), anyMap(), any());
        clearInvocations(split, finish);
        var graph = new PipelineDefinition(pipeline, 1, "Two results", Map.of(), List.of(stage(split), stage(finish)),
                List.of(new PipelineEdge("flow", new PortReference("split", "forward"), new PortReference("finish", "input"))),
                List.of(new PipelineInput("image", UPLOADED_GEOTIFF, new PortReference("split", "input"))),
                List.of(new PipelineResult("last", RESULT_BUNDLE, new PortReference("finish", "bundle")),
                        new PipelineResult("early", RESULT_BUNDLE, new PortReference("split", "report"))));
        revisions.create(graph);
        var bound = binder.bind(pipeline, 1, Map.of("image", input.artifactId()), Optional.empty());
        job = state.create(bound, List.of("split", "finish"));
    }

    private PipelineStage stage(Plugin plugin) {
        var descriptor = plugin.descriptor();
        return new PipelineStage(descriptor.id().value(), descriptor.category(),
                new StageReference.Plugin(descriptor.id()), Map.of());
    }

    private DataReference publish(DataType type, int value) throws IOException {
        return artifacts.publish(type, "application/octet-stream", Map.of(), null, out -> out.write(value));
    }

    @AfterEach
    void cleanup() {
        for (var table : List.of("job_result", "stage_output", "execution_failure", "stage_execution", "execution_job")) {
            jdbc.update("DELETE FROM " + table + " WHERE job_id = ?", job);
        }
        jdbc.update("DELETE FROM execution_snapshot WHERE pipeline_id = ?", pipeline);
        jdbc.update("DELETE FROM pipeline_revision WHERE pipeline_id = ?", pipeline);
        for (var ref : List.of(input, report, bundle)) {
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", ref.artifactId().value());
        }
    }

    record View(String jobState, String stageState, int progress, boolean stageFinished,
                int outputs, boolean jobFinished, int results) {}
    record Read(int connection, View view) {}
    record ConcurrentReads(Read writer, Read reader) {}

    private Read read(String stage) {
        return jdbc.queryForObject("""
                SELECT pg_backend_pid(), j.state, e.state, e.progress, e.finished_at IS NOT NULL,
                    (SELECT count(*) FROM stage_output WHERE job_id = j.job_id AND stage_id = e.stage_id),
                    j.finished_at IS NOT NULL, (SELECT count(*) FROM job_result WHERE job_id = j.job_id)
                FROM execution_job j JOIN stage_execution e USING (job_id)
                WHERE j.job_id = ? AND e.stage_id = ?
                """, (rs, row) -> new Read(rs.getInt(1), new View(rs.getString(2), rs.getString(3),
                rs.getInt(4), rs.getBoolean(5), rs.getInt(6), rs.getBoolean(7), rs.getInt(8))), job, stage);
    }

    private ConcurrentReads beforeCommit(String stage) throws Exception {
        var writer = read(stage);
        var reader = CompletableFuture.supplyAsync(() -> read(stage)).get(5, TimeUnit.SECONDS);
        return new ConcurrentReads(writer, reader);
    }

    record FailureView(View producer, View dependent, Optional<ExecutionFailure> failure) {}

    private FailureView readFailure() {
        return new FailureView(read("split").view(), read("finish").view(), state.failure(job));
    }

    @Test
    void rolledBackClaimFailsQueuedJobWithoutRunningPlugins() throws Exception {
        doAnswer(call -> {
            call.callRealMethod();
            throw new DataIntegrityViolationException("forced claim rollback");
        }).when(repository).claim(job);

        runner.run(job);

        var committed = readFailure();
        var skipped = new View("FAILED", "SKIPPED", 0, true, 0, true, 0);
        assertThat(committed.producer()).isEqualTo(skipped);
        assertThat(committed.dependent()).isEqualTo(skipped);
        var failure = committed.failure().orElseThrow();
        assertThat(failure.code()).isEqualTo("EXECUTION_INFRASTRUCTURE_FAILED");
        assertThat(failure.stageId()).isNull();
        verify(split, never()).execute(anyMap(), anyMap(), any());
        verify(finish, never()).execute(anyMap(), anyMap(), any());
    }

    @Test
    void claimErrorCannotFailAnotherWorkersRunningJob() throws Exception {
        assertThat(state.claim(new ExecutionState.Claim(job))).isTrue();
        doThrow(new DataIntegrityViolationException("duplicate worker claim failed")).when(repository).claim(job);

        runner.run(job);

        assertThat(read("split").view().jobState()).isEqualTo("RUNNING");
        assertThat(state.failure(job)).isEmpty();
        verify(split, never()).execute(anyMap(), anyMap(), any());
    }

    @Test
    void transientPlanAndFailureWritesRecoverInFreshTransactionsWithoutExecutingAnyStage() throws Exception {
        var transactions = new ArrayList<Long>();
        doThrow(new TransientDataAccessResourceException("plan unavailable")).when(repository).plan(job);
        doAnswer(call -> {
            transactions.add(jdbc.queryForObject("SELECT txid_current()", Long.class));
            call.callRealMethod();
            if (transactions.size() == 1) throw new TransientDataAccessResourceException("roll back first failure");
            return null;
        }).when(repository).failRunning(eq(job), isNull(), isNull(), eq(FailureCode.EXECUTION_INFRASTRUCTURE_FAILED));

        runner.run(job);

        assertThat(transactions).hasSize(2).doesNotHaveDuplicates();
        verify(repository, times(2)).lockUnfinished(job);
        verify(repository).plan(job);
        assertThat(failure()).isEqualTo("EXECUTION_INFRASTRUCTURE_FAILED");
        assertThat(read("split").view()).isEqualTo(new View("FAILED", "SKIPPED", 0, true, 0, true, 0));
        assertThat(read("finish").view()).isEqualTo(read("split").view());
        verify(split, never()).execute(anyMap(), anyMap(), any());
        verify(finish, never()).execute(anyMap(), anyMap(), any());
    }

    private static void loseCommitResponse() {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                throw new TransientDataAccessResourceException("response lost after commit");
            }
        });
    }

    @Test
    void committedClaimWithLostResponseClosesOnlyThisWorkersJob() throws Exception {
        doAnswer(call -> {
            loseCommitResponse();
            return call.callRealMethod();
        }).when(repository).claim(job);
        runner.run(job);

        assertThat(failure()).isEqualTo("EXECUTION_INFRASTRUCTURE_FAILED");
        assertThat(read("split").view().stageState()).isEqualTo("SKIPPED");
        verify(repository, never()).plan(job);
        verify(split, never()).execute(anyMap(), anyMap(), any());
    }

    @Test
    void lostStartResponseFailsTheActuallyRunningStageAndSkipsDependents() throws Exception {
        doAnswer(call -> {
            loseCommitResponse();
            return call.callRealMethod();
        }).when(repository).startStage(job, "split");
        runner.run(job);

        var failed = readFailure();
        assertThat(failed.producer().stageState()).isEqualTo("FAILED");
        assertThat(failed.dependent().stageState()).isEqualTo("SKIPPED");
        assertThat(failed.failure().orElseThrow().stageId()).isEqualTo("split");
        verify(split, never()).execute(anyMap(), anyMap(), any());
    }

    @Test
    void aCommittedFailureIsNeitherReplacedNorExecutedTwiceAfterALostResponse() throws Exception {
        doThrow(new IOException("plugin error")).when(split).execute(anyMap(), anyMap(), any());
        doAnswer(call -> {
            loseCommitResponse();
            return call.callRealMethod();
        }).when(repository).failRunning(eq(job), eq("split"), any(), eq(FailureCode.PLUGIN_EXECUTION_FAILED));
        runner.run(job);

        verify(repository, times(2)).lockUnfinished(job);
        verify(repository).failRunning(eq(job), eq("split"), any(), eq(FailureCode.PLUGIN_EXECUTION_FAILED));
        assertThat(failure()).isEqualTo("PLUGIN_EXECUTION_FAILED");
        assertThat(read("finish").view().stageState()).isEqualTo("SKIPPED");
        verify(split).execute(anyMap(), anyMap(), any());
        verify(finish, never()).execute(anyMap(), anyMap(), any());
    }

    @Test
    void aCommittedSuccessSurvivesALostResponse() throws Exception {
        doAnswer(call -> {
            loseCommitResponse();
            return call.callRealMethod();
        }).when(repository).completeJob(eq(job), anyMap());
        runner.run(job);

        verify(repository).lockUnfinished(job);
        assertThat(read("finish").view()).isEqualTo(new View("SUCCEEDED", "SUCCEEDED", 100, true, 1, true, 2));
        assertThat(state.failure(job)).isEmpty();
        verify(split).execute(anyMap(), anyMap(), any());
        verify(finish).execute(anyMap(), anyMap(), any());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void persistentOutageLogsTheUnresolvedIdAfterThreeAttempts(CapturedOutput output) throws Exception {
        doThrow(new TransientDataAccessResourceException("storage down")).when(repository).plan(job);
        doThrow(new TransientDataAccessResourceException("storage still down")).when(repository).lockUnfinished(job);
        runner.run(job);

        verify(repository, times(3)).lockUnfinished(job);
        assertThat(output.getAll()).contains("Unresolved job " + job + " after 3 failure recording attempts");
        assertThat(read("split").view().jobState()).isEqualTo("RUNNING");
        assertThat(state.failure(job)).isEmpty();
        verify(split, never()).execute(anyMap(), anyMap(), any());
    }

    @Test
    void failureAndSkipBecomeVisibleTogetherAndCannotBeOverwritten() throws Exception {
        var writer = new AtomicReference<FailureView>();
        var reader = new AtomicReference<FailureView>();
        doThrow(new IOException("private plugin error")).when(split).execute(anyMap(), anyMap(), any());
        doAnswer(call -> {
            call.callRealMethod();
            writer.set(readFailure());
            reader.set(CompletableFuture.supplyAsync(this::readFailure).get(5, TimeUnit.SECONDS));
            return null;
        }).when(repository).failRunning(eq(job), eq("split"), any(), eq(FailureCode.PLUGIN_EXECUTION_FAILED));

        runner.run(job);

        assertThat(reader.get()).isEqualTo(new FailureView(
                new View("RUNNING", "RUNNING", 0, false, 0, false, 0),
                new View("RUNNING", "PENDING", 0, false, 0, false, 0), Optional.empty()));
        var committed = readFailure();
        assertThat(committed).isEqualTo(writer.get());
        assertThat(committed.producer()).isEqualTo(new View("FAILED", "FAILED", 0, true, 0, true, 0));
        assertThat(committed.dependent()).isEqualTo(new View("FAILED", "SKIPPED", 0, true, 0, true, 0));
        var cause = committed.failure().orElseThrow();
        assertThat(cause.code()).isEqualTo("PLUGIN_EXECUTION_FAILED");
        assertThat(cause.message()).isEqualTo("Stage execution failed.");
        assertThat(cause.stageId()).isEqualTo("split");
        assertThat(cause.pluginId()).isEqualTo("split");
        assertThat(cause.occurredAt()).isNotNull();

        state.recordFailure(new ExecutionState.Claim(job), null, FailureCode.EXECUTION_INVARIANT_FAILED);
        runner.run(job);
        assertThat(readFailure()).isEqualTo(committed);
        verify(split, times(1)).execute(anyMap(), anyMap(), any());
        verify(finish, never()).execute(anyMap(), anyMap(), any());
    }

    @Test
    void separateReaderSeesOnlyCommittedOutputSetsAndTerminalResults() throws Exception {
        var first = new AtomicReference<ConcurrentReads>();
        var last = new AtomicReference<ConcurrentReads>();
        doAnswer(call -> {
            call.callRealMethod();
            first.set(beforeCommit("split"));
            verify(finish, never()).execute(anyMap(), anyMap(), any());
            return null;
        }).when(repository).completeStage(eq(job), eq("split"), anyMap());
        doAnswer(call -> {
            call.callRealMethod();
            last.set(beforeCommit("finish"));
            return null;
        }).when(repository).completeJob(eq(job), anyMap());
        var atInvocation = new AtomicReference<View>();
        doAnswer(call -> {
            atInvocation.set(read("split").view());
            return Map.of("bundle", bundle);
        }).when(finish).execute(anyMap(), anyMap(), any());

        runner.run(job);

        var running = new View("RUNNING", "RUNNING", 0, false, 0, false, 0);
        for (var reads : List.of(first.get(), last.get())) {
            assertThat(reads.reader().connection()).isNotEqualTo(reads.writer().connection());
            assertThat(reads.reader().view()).isEqualTo(running);
        }
        var splitDone = new View("RUNNING", "SUCCEEDED", 100, true, 2, false, 0);
        assertThat(first.get().writer().view()).isEqualTo(splitDone);
        assertThat(atInvocation.get()).isEqualTo(splitDone);
        var done = new View("SUCCEEDED", "SUCCEEDED", 100, true, 1, true, 2);
        assertThat(last.get().writer().view()).isEqualTo(done);
        assertThat(read("finish").view()).isEqualTo(done);
        assertThat(jdbc.queryForList("""
                SELECT artifact_id FROM job_result JOIN stage_output USING (job_id, stage_id, port_name)
                WHERE job_id = ? ORDER BY result_name
                """, UUID.class, job)).containsExactly(report.artifactId().value(), bundle.artifactId().value());
    }

    enum Invalid { NULL_MAP, MISSING_REQUIRED, MISSING_BOUND, EXTRA, WRONG_TYPE, UNPUBLISHED, FORGED, CORRUPT, MISSING_FILE }

    @ParameterizedTest
    @EnumSource(Invalid.class)
    void rejectsTheWholeMapBeforeReleasingDependents(Invalid invalid) throws IOException {
        Map<String, DataReference> outputs = switch (invalid) {
            case NULL_MAP -> null;
            case MISSING_REQUIRED -> Map.of("report", report);
            case MISSING_BOUND -> Map.of("forward", input);
            case EXTRA -> Map.of("forward", input, "report", report, "extra", bundle);
            case WRONG_TYPE -> Map.of("forward", input, "report", input);
            case UNPUBLISHED, FORGED -> Map.of("forward", input, "report", new DataReference(
                    invalid == Invalid.UNPUBLISHED ? ArtifactId.generate() : report.artifactId(),
                    report.type(), report.mediaType(), report.sizeBytes(), report.digestAlgorithm(), report.digest(),
                    Map.of("forged", "true")));
            case CORRUPT, MISSING_FILE -> {
                var path = root.resolve("objects").resolve(report.artifactId().value().toString());
                if (invalid == Invalid.CORRUPT) {
                    Files.write(path, new byte[]{9});
                } else {
                    Files.delete(path);
                }
                yield Map.of("forward", input, "report", report);
            }
        };
        doReturn(outputs).when(split).execute(anyMap(), anyMap(), any());
        runner.run(job);
        verify(finish, never()).execute(anyMap(), anyMap(), any());
        assertThat(read("split").view()).isEqualTo(new View("FAILED", "FAILED", 0, true, 0, true, 0));
        assertThat(failure()).isEqualTo(switch (invalid) {
            case CORRUPT -> "ARTIFACT_INTEGRITY_FAILED";
            case MISSING_FILE -> "ARTIFACT_ACCESS_FAILED";
            default -> "PLUGIN_OUTPUT_CONTRACT_FAILED";
        });
    }

    @Test
    void intermediateWriteFailureRollsBackEveryOutputAndPreventsTheNextInvocation() throws IOException {
        doAnswer(call -> {
            call.callRealMethod();
            throw new DataIntegrityViolationException("Injected failure after both stage outputs");
        }).when(repository).completeStage(eq(job), eq("split"), anyMap());
        runner.run(job);
        verify(finish, never()).execute(anyMap(), anyMap(), any());
        assertThat(failure()).isEqualTo("EXECUTION_INFRASTRUCTURE_FAILED");
        assertThat(read("split").view()).isEqualTo(new View("FAILED", "FAILED", 0, true, 0, true, 0));
    }

    @Test
    void earlierResultMustStillPassIntegrityChecksWhenTheLastStageFinishes() throws IOException {
        doAnswer(call -> {
            Files.write(root.resolve("objects").resolve(report.artifactId().value().toString()), new byte[]{8});
            return Map.of("bundle", bundle);
        }).when(finish).execute(anyMap(), anyMap(), any());
        runner.run(job);
        assertTerminalRollback("ARTIFACT_INTEGRITY_FAILED");
    }

    @Test
    void doesNotSubstituteAnotherPublishedArtifactOfTheSameType() throws IOException {
        doAnswer(call -> {
            jdbc.update("UPDATE stage_output SET artifact_id = ? WHERE job_id = ? AND port_name = 'report'",
                    bundle.artifactId().value(), job);
            return Map.of("bundle", bundle);
        }).when(finish).execute(anyMap(), anyMap(), any());
        runner.run(job);
        assertTerminalRollback("EXECUTION_INVARIANT_FAILED");
    }

    @Test
    void rollbackAfterWritingAllResultsAlsoRemovesLastStageSuccess() {
        doAnswer(call -> {
            call.callRealMethod();
            throw new DataIntegrityViolationException("Injected failure before commit");
        }).when(repository).completeJob(eq(job), anyMap());
        runner.run(job);
        assertTerminalRollback("EXECUTION_INFRASTRUCTURE_FAILED");
    }

    private void assertTerminalRollback(String code) {
        assertThat(failure()).isEqualTo(code);
        assertThat(read("finish").view()).isEqualTo(new View("FAILED", "FAILED", 0, true, 0, true, 0));
        assertThat(read("split").view()).isEqualTo(new View("FAILED", "SUCCEEDED", 100, true, 2, true, 0));
    }

    private String failure() {
        return jdbc.queryForObject("SELECT code FROM execution_failure WHERE job_id = ?", String.class, job);
    }
}
