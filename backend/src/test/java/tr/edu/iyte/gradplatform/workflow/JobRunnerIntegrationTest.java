package tr.edu.iyte.gradplatform.workflow;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.web.client.RestClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.execution.ExecutionState;
import tr.edu.iyte.gradplatform.execution.JobDetails;
import tr.edu.iyte.gradplatform.execution.JobSubmissionService;
import tr.edu.iyte.gradplatform.execution.ProcessingEngineResolver;
import tr.edu.iyte.gradplatform.plugin.contract.*;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static tr.edu.iyte.gradplatform.plugin.contract.CapabilityCatalogue.RASTER_PREPARE;
import static tr.edu.iyte.gradplatform.workflow.PipelineFixtures.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "iyte.execution.workers=2"})
class JobRunnerIntegrationTest {
    @TempDir static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    record Call(String plugin, Map<String, DataReference> inputs, Map<String, Object> settings, boolean inTransaction) {}

    enum Fault {
        LOST_READINESS("PLUGIN_UNAVAILABLE", false),
        MISSING("ARTIFACT_ACCESS_FAILED", false),
        CORRUPT("ARTIFACT_INTEGRITY_FAILED", false),
        EXCEPTION("PLUGIN_EXECUTION_FAILED", true),
        INVALID_OUTPUT("PLUGIN_OUTPUT_CONTRACT_FAILED", true),
        PUBLICATION("ARTIFACT_PUBLICATION_FAILED", true);

        final String code;
        final boolean invoked;

        Fault(String code, boolean invoked) {
            this.code = code;
            this.invoked = invoked;
        }
    }

    static class Trace {
        final BlockingQueue<Call> calls = new LinkedBlockingQueue<>();
        volatile String pauseAt;
        volatile Fault fault;
        volatile CountDownLatch release;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Tools {
        @Bean
        ProcessingEngine taggedCopy(CapabilityCatalogue catalogue) {
            var contract = catalogue.require(RASTER_PREPARE);
            return new TaggedCopy(new PluginDescriptor(new PluginId("test.tagged-copy"), new PluginVersion("2.1.0"),
                    "Tagged copy", "Mark the prepared raster to identify this test provider.",
                    PluginCategory.PROCESSING_ENGINE, contract.ports(), Set.of(RASTER_PREPARE), contract.parameterSchema()));
        }

        @Bean Trace trace() { return new Trace(); }
        @Bean AnalysisTool profile(Trace trace) { return new Tool(PROFILE, trace); }
        @Bean AnalysisTool vegetation(Trace trace) { return new Tool(NDVI, trace); }
        @Bean AnalysisTool water(Trace trace) { return new Tool(NDWI, trace); }
        @Bean AnalysisTool join(Trace trace) { return new Tool(JOIN, trace); }
    }

    private record TaggedCopy(PluginDescriptor descriptor) implements ProcessingEngine {
        @Override
        public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                  ExecutionContext context) throws IOException {
            var source = inputs.get("sourceRaster");
            var metadata = new HashMap<>(source.metadata());
            metadata.put("testProvider", descriptor.id().value());
            var access = context.artifacts();
            try (var input = access.openInput("sourceRaster")) {
                var prepared = access.publish("preparedRaster", source.mediaType(), metadata,
                        access.inputRasterMetadata("sourceRaster"), input::transferTo);
                return Map.of("preparedRaster", prepared);
            }
        }
    }

    private record Tool(PluginDescriptor descriptor, Trace trace) implements AnalysisTool {
        @Override
        public PluginReadiness readiness() {
            return descriptor.equals(NDVI) && trace.fault == Fault.LOST_READINESS
                    ? PluginReadiness.unavailable("Private maintenance detail /tmp/storage") : PluginReadiness.available();
        }

        @Override
        public Map<String, DataReference> execute(Map<String, DataReference> inputs, Map<String, Object> settings,
                                                  ExecutionContext context) throws IOException {
            var name = descriptor.id().value();
            if (descriptor.equals(NDVI)) {
                context.reportProgress(1);
                context.reportProgress(47);
                context.reportProgress(47);
            }
            trace.calls.add(new Call(name, inputs, settings, TransactionSynchronizationManager.isActualTransactionActive()));
            if (name.equals(trace.pauseAt)) {
                try {
                    if (!trace.release.await(15, SECONDS)) {
                        throw new IOException("Test gate timed out");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            var access = context.artifacts();
            if (descriptor.equals(NDVI)) {
                if (trace.fault == Fault.EXCEPTION) {
                    throw new IllegalStateException("Private database detail /tmp/storage");
                }
                if (trace.fault == Fault.INVALID_OUTPUT) {
                    return Map.of("result", inputs.get("raster"));
                }
                if (trace.fault == Fault.PUBLICATION) {
                    return Map.of("result", access.publish("result", "image/tiff", Map.of(),
                            access.inputRasterMetadata("raster"), stream -> {
                                stream.write(1);
                                throw new IOException("Private writer detail /tmp/storage");
                            }));
                }
            }
            if (descriptor.equals(NDVI) || descriptor.equals(NDWI)) {
                try (var image = access.openInput("raster")) {
                    return Map.of("result", access.publish("result", "image/tiff", Map.of("tool", name),
                            access.inputRasterMetadata("raster"), image::transferTo));
                }
            }
            var output = descriptor.equals(JOIN) ? "bundle" : "result";
            return Map.of(output, access.publish(output, "application/json", Map.of("tool", name),
                    stream -> stream.write(new byte[]{'{', '}'})));
        }
    }

    @LocalServerPort int port;
    @Autowired Trace trace;
    @Autowired ExecutionState state;
    @Autowired JobSubmissionService submissions;
    @Autowired PipelineRevisionService revisions;
    @Autowired ArtifactService artifacts;
    @Autowired JdbcTemplate jdbc;

    private final String id = "runner-" + UUID.randomUUID();
    private final List<UUID> jobs = new ArrayList<>();
    private ArtifactId upload;

    @BeforeEach
    void prepare() throws IOException {
        trace.calls.clear();
        trace.pauseAt = null;
        trace.fault = null;
        trace.release = new CountDownLatch(1);
        var graph = branching();
        revisions.create(new PipelineDefinition(id, 1, graph.name(), graph.parameters(), graph.stages().reversed(),
                graph.edges().reversed(), graph.inputs(), graph.results()));
        try (var input = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            upload = artifacts.publish(DataType.UPLOADED_GEOTIFF, "image/tiff", Map.of(), null, input::transferTo).artifactId();
        }
    }

    @AfterEach
    void cleanup() {
        trace.release.countDown();
        for (var job : jobs) {
            terminal(job);
            var outputs = jdbc.queryForList("SELECT artifact_id FROM stage_output WHERE job_id = ?", UUID.class, job);
            for (var table : List.of("job_result", "stage_output", "execution_failure", "stage_execution", "execution_job")) {
                jdbc.update("DELETE FROM " + table + " WHERE job_id = ?", job);
            }
            outputs.forEach(output -> {
                jdbc.update("DELETE FROM artifact WHERE preview_of = ?", output);
                jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", output);
            });
        }
        jdbc.update("DELETE FROM execution_snapshot WHERE pipeline_id = ?", id);
        jdbc.update("DELETE FROM pipeline_revision WHERE pipeline_id = ?", id);
        jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", upload.value());
    }

    @Test
    void runsOneLinearRevisionWithBothExplicitEngines() throws IOException {
        var graph = linear();
        revisions.append(id, new PipelineDefinition(id, 1, graph.name(), graph.parameters(), graph.stages(),
                graph.edges(), graph.inputs(), graph.results()));
        var mock = runLinear("mock-engine");
        var lightweight = runLinear("lightweight-engine");
        assertThat(mock.digest()).isEqualTo(artifacts.resolve(upload, DataType.UPLOADED_GEOTIFF).digest());
        assertThat(mock.metadata()).containsEntry("sampleType", "uint16");
        assertThat(lightweight.artifactId()).isNotEqualTo(mock.artifactId());
        assertThat(lightweight.digest()).isNotEqualTo(mock.digest());
        assertThat(lightweight.metadata()).containsEntry("sampleType", "float32");
        assertThat(trace.calls).isEmpty();
    }

    private DataReference runLinear(String provider) throws IOException {
        var job = submissions.submit(id, 2, Map.of("image", upload), Optional.of(new PluginId(provider)));
        jobs.add(job);
        assertThat(terminal(job)).isEqualTo("SUCCEEDED");
        assertThat(states(job)).containsExactly("SUCCEEDED", "SUCCEEDED");
        var view = poll(job);
        assertThat(view.provider().pluginId()).isEqualTo(provider);
        assertThat(view.provider().selection()).isEqualTo(ProcessingEngineResolver.Selection.EXPLICIT);
        assertThat(view.stages().getLast().pluginId()).isEqualTo(provider);
        var prepared = artifacts.resolve(new ArtifactId(output(job, "prepare")), DataType.PREPARED_RASTER);
        assertThat(prepared.artifactId().value()).isNotEqualTo(output(job, "ingest"));
        assertThat(view.results().get("prepared").artifactId()).isEqualTo(prepared.artifactId().value());
        return prepared;
    }

    @Test
    void samplesStoredCoordinatesFromTheBoundPreparedRaster(@Autowired JsonMapper json) throws IOException {
        var graph = linear();
        var profile = new PipelineStage("sample", PluginCategory.ANALYSIS_TOOL,
                new StageReference.Plugin(new PluginId("spectral-profile")),
                Map.of("longitude", 26.625, "latitude", 38.32));
        var edge = new PipelineEdge("toSample", graph.results().getFirst().source(),
                new PortReference("sample", "raster"));
        var result = new PipelineResult("spectrum", DataType.SPECTRAL_PROFILE, new PortReference("sample", "result"));
        revisions.append(id, new PipelineDefinition(id, 1, "Sample pixel", Map.of(),
                List.of(graph.stages().getFirst(), graph.stages().getLast(), profile),
                List.of(graph.edges().getFirst(), edge), graph.inputs(), List.of(result)));

        for (var engine : List.of("mock-engine", "lightweight-engine")) {
            var job = submissions.submit(id, 2, Map.of("image", upload), Optional.of(new PluginId(engine)));
            jobs.add(job);
            assertThat(terminal(job)).isEqualTo("SUCCEEDED");
            var published = poll(job).results().get("spectrum");
            assertThat(published).isEqualTo(new JobDetails.Output(output(job, "sample"), "SPECTRAL_PROFILE"));
            var ref = artifacts.resolve(new ArtifactId(published.artifactId()), DataType.SPECTRAL_PROFILE);
            try (var input = artifacts.open(ref, ref.type())) {
                var body = json.readTree(input);
                assertThat(body.get("preparedRasterId").asString()).isEqualTo(output(job, "prepare").toString());
                assertThat(body.at("/pixel/column").asInt()).isEqualTo(2);
                assertThat(body.at("/pixel/row").asInt()).isEqualTo(1);
                assertThat(body.at("/bands/2/value").asDouble())
                        .isEqualTo(engine.equals("mock-engine") ? 3006.0 : 3006.0 / 65536);
            }
        }
    }

    private PipelineDefinition saveRequiredGraph(JsonMapper json) throws IOException {
        PipelineDefinition graph;
        try (var input = getClass().getResourceAsStream("/fixtures/required-plugins-pipeline.json")) {
            graph = json.readValue(input, PipelineDefinition.class);
        }
        return revisions.append(id, new PipelineDefinition(id, 1, graph.name(), graph.parameters(),
                graph.stages(), graph.edges(), graph.inputs(), graph.results()));
    }

    @Test
    void runsTestOnlyProviderOnTheSameRevisionAsTheDefault(@Autowired JsonMapper json,
                                                           @Autowired ProcessingEngineResolver resolver)
            throws IOException {
        var saved = saveRequiredGraph(json);
        var provider = new PluginId("test.tagged-copy");
        var selected = resolver.resolve(RASTER_PREPARE, Optional.of(provider));
        assertThat(selected.provider()).isEqualTo(provider);
        assertThat(selected.version()).isEqualTo(new PluginVersion("2.1.0"));
        assertThat(selected.selection()).isEqualTo(ProcessingEngineResolver.Selection.EXPLICIT);

        var inputs = Map.of("image", upload);
        var baseline = submissions.submit(id, saved.revision(), inputs, Optional.empty());
        jobs.add(baseline);
        assertThat(terminal(baseline)).isEqualTo("SUCCEEDED");
        var extended = submissions.submit(id, saved.revision(), inputs, Optional.of(provider));
        jobs.add(extended);
        assertThat(terminal(extended)).isEqualTo("SUCCEEDED");

        var original = state.snapshot(baseline).orElseThrow().binding();
        var binding = state.snapshot(extended).orElseThrow().binding();
        var defaultEngine = original.engine().orElseThrow();
        assertThat(defaultEngine.selection()).isEqualTo(ProcessingEngineResolver.Selection.DEFAULT);
        assertThat(defaultEngine.provider()).isNotEqualTo(provider);
        assertThat(binding.definition()).isEqualTo(original.definition()).isEqualTo(saved);
        assertThat(binding.inputs()).isEqualTo(original.inputs());
        assertThat(binding.engine()).contains(selected);
        assertThat(binding.stages().get("prepare").plugin()).isEqualTo(provider);

        var baselineRaster = artifacts.resolve(new ArtifactId(output(baseline, "prepare")), DataType.PREPARED_RASTER);
        assertThat(baselineRaster.metadata()).doesNotContainKey("testProvider");
        var prepared = artifacts.resolve(new ArtifactId(output(extended, "prepare")), DataType.PREPARED_RASTER);
        var source = artifacts.resolve(new ArtifactId(output(extended, "ingest")), DataType.SOURCE_RASTER);
        assertThat(prepared.artifactId()).isNotEqualTo(source.artifactId());
        assertThat(prepared.digest()).isEqualTo(source.digest());
        assertThat(prepared.metadata()).containsEntry("testProvider", provider.value());
        assertThat(source.metadata()).doesNotContainKey("testProvider");
        var view = poll(extended);
        assertThat(view.provider()).isEqualTo(new JobDetails.Provider(provider.value(), "2.1.0",
                RASTER_PREPARE.value(), ProcessingEngineResolver.Selection.EXPLICIT));
        assertThat(view.results()).containsEntry("analysis", new JobDetails.Output(output(extended, "collect"),
                "RESULT_BUNDLE"));
        assertThat(trace.calls).isEmpty();
    }

    @Test
    void bundlePreservesAllThreeCommittedBranchReferencesWithEitherEngine(@Autowired JsonMapper json)
            throws IOException {
        var saved = saveRequiredGraph(json);
        for (var engine : List.of("mock-engine", "lightweight-engine")) {
            var job = submissions.submit(id, saved.revision(), Map.of("image", upload), Optional.of(new PluginId(engine)));
            jobs.add(job);
            assertThat(terminal(job)).isEqualTo("SUCCEEDED");
            var view = poll(job);
            assertThat(view.provider().pluginId()).isEqualTo(engine);
            assertThat(view.results()).containsOnlyKeys("analysis")
                    .containsEntry("analysis", new JobDetails.Output(output(job, "collect"), "RESULT_BUNDLE"));
            var bundle = artifacts.resolve(new ArtifactId(view.results().get("analysis").artifactId()),
                    DataType.RESULT_BUNDLE);
            try (var input = artifacts.open(bundle, DataType.RESULT_BUNDLE)) {
                var manifest = json.readValue(input, ResultBundleManifest.class);
                assertThat(manifest.ndvi()).isEqualTo(artifacts.resolve(
                        new ArtifactId(output(job, "vegetation")), DataType.DERIVED_RASTER));
                assertThat(manifest.ndwi()).isEqualTo(artifacts.resolve(
                        new ArtifactId(output(job, "water")), DataType.DERIVED_RASTER));
                assertThat(manifest.profile()).isEqualTo(artifacts.resolve(
                        new ArtifactId(output(job, "pixel")), DataType.SPECTRAL_PROFILE));
            }
        }
        assertThat(trace.calls).isEmpty();
    }

    @Test
    void sharesOnePreparedReferenceAndJoinsOnlyAfterAllNamedOutputsCommit() throws Exception {
        trace.pauseAt = "ndwi";
        var job = submit();
        var profile = next();
        var vegetation = next();
        var water = next();
        assertThat(List.of(profile.plugin(), vegetation.plugin(), water.plugin())).containsExactly("profile", "ndvi", "ndwi");
        assertThat(profile.settings()).isEqualTo(Map.of("x", 2, "y", 1));
        var raster = profile.inputs().get("raster");
        assertThat(raster.artifactId().value()).isEqualTo(output(job, "prepare"));
        assertThat(vegetation.inputs().get("raster")).isSameAs(raster);
        assertThat(water.inputs().get("raster")).isSameAs(raster);
        assertThat(states(job)).containsExactly("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "RUNNING", "PENDING");
        assertThat(trace.calls).isEmpty();
        trace.release.countDown();
        var join = next();
        assertThat(join.plugin()).isEqualTo("join");
        assertThat(join.inputs().get("profile").artifactId().value()).isEqualTo(output(job, "pixel"));
        assertThat(join.inputs().get("ndvi").artifactId().value()).isEqualTo(output(job, "vegetation"));
        assertThat(join.inputs().get("ndwi").artifactId().value()).isEqualTo(output(job, "water"));
        assertThat(terminal(job)).isEqualTo("SUCCEEDED");
        assertThat(states(job)).hasSize(6).containsOnly("SUCCEEDED");
        assertThat(jdbc.queryForObject("""
                SELECT artifact_id FROM job_result JOIN stage_output USING (job_id, stage_id, port_name)
                WHERE job_id = ? AND result_name = 'analysis'
                """, UUID.class, job)).isEqualTo(output(job, "collect"));
    }

    @Test
    void jobsCanOverlapButEachJobRunsOnlyOneStage() throws Exception {
        trace.pauseAt = "profile";
        var a = submit();
        var b = submit();
        assertThat(next().plugin()).isEqualTo("profile");
        assertThat(next().plugin()).isEqualTo("profile");
        for (var job : jobs) {
            assertThat(states(job)).containsExactly("SUCCEEDED", "SUCCEEDED", "RUNNING", "PENDING", "PENDING", "PENDING");
        }
        assertThat(output(a, "prepare")).isNotEqualTo(output(b, "prepare"));
        trace.release.countDown();
        assertThat(terminal(a)).isEqualTo("SUCCEEDED");
        assertThat(terminal(b)).isEqualTo("SUCCEEDED");
    }

    @Test
    void failsInsteadOfWaitingOrJoiningWithAWrongOutputName() throws Exception {
        trace.pauseAt = "ndwi";
        var job = submit();
        next();
        next();
        assertThat(next().plugin()).isEqualTo("ndwi");
        jdbc.update("UPDATE stage_output SET port_name = 'wrong' WHERE job_id = ? AND stage_id = 'pixel'", job);
        trace.release.countDown();
        assertThat(terminal(job)).isEqualTo("FAILED");
        assertThat(failure(job)).isEqualTo("EXECUTION_INVARIANT_FAILED");
        assertThat(states(job).getLast()).isEqualTo("SKIPPED");
        assertThat(trace.calls).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Fault.class)
    void failureStopsIndependentSiblingAndJoinAndPreservesEarlierSuccesses(Fault fault) throws Exception {
        trace.pauseAt = "profile";
        var job = submit();
        var profile = next();
        assertThat(profile.plugin()).isEqualTo("profile");
        assertThat(state.failure(job)).isEmpty();
        var raster = profile.inputs().get("raster");
        var file = root.resolve("objects").resolve(raster.artifactId().value().toString());
        trace.fault = fault;
        if (fault == Fault.MISSING) {
            Files.delete(file);
        } else if (fault == Fault.CORRUPT) {
            var bytes = Files.readAllBytes(file);
            bytes[0] ^= 1;
            Files.write(file, bytes);
        }
        trace.release.countDown();
        assertThat(terminal(job)).isEqualTo("FAILED");
        if (fault.invoked) {
            assertThat(next().plugin()).isEqualTo("ndvi");
        }
        assertThat(trace.calls).isEmpty();
        assertThat(states(job)).containsExactly("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "FAILED", "SKIPPED", "SKIPPED");

        var failure = state.failure(job).orElseThrow();
        assertThat(failure.code()).isEqualTo(fault.code);
        assertThat(failure.message()).isNotBlank().doesNotContain("Private", "/tmp", "Exception", "database detail");
        assertThat(failure.stageId()).isEqualTo("vegetation");
        assertThat(failure.pluginId()).isEqualTo(NDVI.id().value());
        assertThat(failure.pluginVersion()).isEqualTo(NDVI.version().value());
        assertThat(jdbc.queryForObject("""
                SELECT j.finished_at FROM execution_job j JOIN stage_execution e USING (job_id)
                WHERE job_id = ? AND e.stage_id = 'vegetation' AND e.started_at IS NOT NULL
                AND j.finished_at = j.updated_at AND e.finished_at = j.finished_at AND e.updated_at = e.finished_at
                """, Timestamp.class, job).toInstant()).isEqualTo(failure.occurredAt());
        assertThat(jdbc.queryForList("""
                SELECT e.stage_id FROM stage_execution e JOIN execution_failure f USING (job_id)
                WHERE e.job_id = ? AND e.state = 'SKIPPED' AND e.causal_stage_id = f.stage_id
                AND e.skip_reason = 'FAIL_FAST_AFTER_STAGE_FAILURE' AND e.progress = 0 AND e.started_at IS NULL
                AND e.finished_at = f.occurred_at AND e.updated_at = e.finished_at ORDER BY e.plan_position
                """, String.class, job)).containsExactly("water", "collect");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM job_result WHERE job_id = ?", Integer.class, job)).isZero();
        assertThat(jdbc.queryForList("SELECT stage_id FROM stage_output WHERE job_id = ?", String.class, job))
                .containsExactlyInAnyOrder("ingest", "prepare", "pixel");
        assertThat(output(job, "prepare")).isEqualTo(raster.artifactId().value());
        var source = artifacts.resolve(new ArtifactId(output(job, "ingest")), DataType.SOURCE_RASTER);
        assertThat(source.digest()).isEqualTo(artifacts.resolve(upload, DataType.UPLOADED_GEOTIFF).digest());
        var pixel = artifacts.resolve(new ArtifactId(output(job, "pixel")), DataType.SPECTRAL_PROFILE);
        assertThat(pixel.metadata()).containsEntry("tool", "profile");
        if (fault == Fault.PUBLICATION) {
            try (var files = Files.list(root.resolve(".staging"))) {
                assertThat(files).isEmpty();
            }
        }
    }

    private JobDetails poll(UUID job) {
        return RestClient.create().get().uri("http://127.0.0.1:" + port + "/api/jobs/{id}", job)
                .retrieve().body(JobDetails.class);
    }

    @Test
    void firstPollAfterCompletionUsesHistoricalBindingAndCommittedResults() throws Exception {
        var job = submit();
        assertThat(terminal(job)).isEqualTo("SUCCEEDED");
        var graph = linear();
        revisions.append(id, new PipelineDefinition(id, 1, graph.name(), graph.parameters(), graph.stages(),
                graph.edges(), graph.inputs(), graph.results()));
        var bundle = output(job, "collect");
        Files.delete(root.resolve("objects").resolve(bundle.toString()));
        var view = poll(job);
        assertThat(view.jobId()).isEqualTo(job);
        assertThat(view.snapshotId()).isEqualTo(state.snapshot(job).orElseThrow().id());
        assertThat(view.pipelineId()).isEqualTo(id);
        assertThat(view.revision()).isOne();
        assertThat(view.provider().pluginId()).isEqualTo(view.stages().get(1).pluginId());
        assertThat(view.provider().pluginVersion()).isEqualTo(view.stages().get(1).pluginVersion());
        assertThat(view.state()).isEqualTo("SUCCEEDED");
        assertThat(view.progress()).isEqualTo(100);
        assertThat(view.failure()).isNull();
        assertThat(view.submittedAt()).isBeforeOrEqualTo(view.startedAt());
        assertThat(view.finishedAt()).isEqualTo(view.updatedAt());
        assertThat(view.stages()).extracting(JobDetails.Stage::stageId)
                .containsExactly("ingest", "prepare", "pixel", "vegetation", "water", "collect");
        assertThat(view.stages()).allSatisfy(stage -> {
            assertThat(stage.progress()).isEqualTo(100);
            assertThat(stage.startedAt()).isBeforeOrEqualTo(stage.finishedAt());
            assertThat(stage.updatedAt()).isEqualTo(stage.finishedAt());
        });
        var result = new JobDetails.Output(bundle, "RESULT_BUNDLE");
        assertThat(view.results()).containsEntry("analysis", result);
        assertThat(view.stages().getLast().outputs()).containsEntry("bundle", result);
        assertThat(poll(job)).isEqualTo(view);
    }

    @Test
    void pollingRetainsPartialProgressAndEarlierOutputsAcrossFailure() throws Exception {
        trace.pauseAt = "ndvi";
        trace.fault = Fault.EXCEPTION;
        var job = submit();
        next();
        assertThat(next().plugin()).isEqualTo("ndvi");
        var running = poll(job);
        assertThat(running.state()).isEqualTo("RUNNING");
        assertThat(running.progress()).isEqualTo(57); // floor((300 + 47) / 6)
        var stage = running.stages().get(3);
        assertThat(stage.progress()).isEqualTo(47);
        assertThat(stage.updatedAt()).isEqualTo(running.updatedAt());
        assertThat(stage.finishedAt()).isNull();
        assertThat(poll(job)).isEqualTo(running);
        trace.release.countDown();
        assertThat(terminal(job)).isEqualTo("FAILED");
        var failed = poll(job);
        assertThat(failed.progress()).isEqualTo(running.progress());
        assertThat(failed.stages().get(3).progress()).isEqualTo(47);
        assertThat(failed.stages().get(3).failure()).isEqualTo(failed.failure());
        assertThat(failed.failure().code()).isEqualTo("PLUGIN_EXECUTION_FAILED");
        assertThat(failed.results()).isEmpty();
        assertThat(failed.stages().get(2).outputs()).isNotEmpty().isEqualTo(running.stages().get(2).outputs());
        assertThat(failed.stages().subList(4, 6)).allSatisfy(skipped -> {
            assertThat(skipped.progress()).isZero();
            assertThat(skipped.skipReason()).isEqualTo("FAIL_FAST_AFTER_STAGE_FAILURE");
            assertThat(skipped.causalStageId()).isEqualTo("vegetation");
            assertThat(skipped.failure()).isNull();
        });
        assertThat(poll(job)).isEqualTo(failed);
    }

    private UUID submit() throws IOException {
        var job = submissions.submit(id, 1, Map.of("image", upload), Optional.empty());
        jobs.add(job);
        return job;
    }

    private Call next() throws InterruptedException {
        var call = trace.calls.poll(5, SECONDS);
        assertThat(call).isNotNull();
        assertThat(call.inTransaction()).isFalse();
        return call;
    }

    private List<String> states(UUID job) {
        return jdbc.queryForList("SELECT state FROM stage_execution WHERE job_id = ? ORDER BY plan_position",
                String.class, job);
    }

    private UUID output(UUID job, String stage) {
        return jdbc.queryForObject("SELECT artifact_id FROM stage_output WHERE job_id = ? AND stage_id = ?",
                UUID.class, job, stage);
    }

    private String failure(UUID job) {
        return jdbc.queryForObject("SELECT code FROM execution_failure WHERE job_id = ?", String.class, job);
    }

    private String terminal(UUID job) {
        return await().atMost(Duration.ofSeconds(8)).until(
                () -> jdbc.queryForObject("SELECT state FROM execution_job WHERE job_id = ?", String.class, job),
                status -> status.equals("SUCCEEDED") || status.equals("FAILED"));
    }
}
