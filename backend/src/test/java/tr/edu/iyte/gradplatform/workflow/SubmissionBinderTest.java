package tr.edu.iyte.gradplatform.workflow;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.execution.*;
import tr.edu.iyte.gradplatform.plugin.contract.*;
import tr.edu.iyte.gradplatform.plugin.processing.MockEngine;
import tr.edu.iyte.gradplatform.plugin.registry.PluginRegistry;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static tr.edu.iyte.gradplatform.model.DataType.*;
import static tr.edu.iyte.gradplatform.workflow.PipelineFixtures.*;

@SpringBootTest
class SubmissionBinderTest {
    @TempDir static Path root;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("iyte.artifacts.root", root::toString);
    }

    @Autowired SubmissionBinder binder;
    @Autowired PipelineRevisionService revisions;
    @Autowired ArtifactService artifacts;
    @Autowired JdbcTemplate jdbc;

    private final String id = "binding-" + UUID.randomUUID();
    private DataReference upload;
    private PipelineDefinition first;

    @BeforeEach
    void save() throws IOException {
        var graph = linear();
        first = revisions.create(new PipelineDefinition(id, 1, graph.name(), Map.of(), graph.stages(),
                graph.edges(), graph.inputs(), graph.results()));
        try (var stream = getClass().getResourceAsStream("/fixtures/green-red-nir.tif")) {
            upload = artifacts.publish(UPLOADED_GEOTIFF, "image/tiff", Map.of(), null, stream::transferTo);
        }
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM pipeline_revision WHERE pipeline_id = ?", id);
        if (upload != null) {
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", upload.artifactId().value());
        }
    }

    @Test
    void bindsExactRevisionAndAuthoritativeReferencesWithoutEditingTheGraph() throws IOException {
        revisions.append(id, new PipelineDefinition(id, 1, "Later", Map.of(), first.stages(),
                first.edges(), first.inputs(), first.results()));
        var supplied = new HashMap<>(Map.of("image", upload.artifactId()));
        var bound = binder.bind(id, 1, supplied, Optional.empty());
        supplied.clear();
        assertThat(bound.definition()).isEqualTo(first);
        assertThat(bound.inputs()).containsExactly(entry("image", upload));
        assertThat(bound.stages().get("ingest").plugin()).isEqualTo(INGEST.id());
        var engine = bound.engine().orElseThrow();
        assertThat(engine.selection()).isEqualTo(ProcessingEngineResolver.Selection.DEFAULT);
        assertThat(engine.configuration()).containsExactly(entry("delayMs", 0));
        assertThat(bound.stages().get("prepare")).isEqualTo(
                new SubmissionBinder.BoundStage(engine.provider(), engine.version(), Map.of()));
        assertThatThrownBy(bound.inputs()::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(bound.stages()::clear).isInstanceOf(UnsupportedOperationException.class);
        assertThat(revisions.load(id, 1)).isEqualTo(first);
        reject(() -> binder.bind(id, 3, Map.of(), Optional.empty()), "REVISION_NOT_FOUND");
    }

    @Test
    void verifiesEachSharedUploadOncePerBindingAndRechecksItOnTheNextRequest() throws IOException {
        var source = first.stages().getFirst();
        var other = new PipelineStage("other", source.category(), source.reference(), source.parameters());
        var graph = new PipelineDefinition(id, 1, "Two readers", Map.of(), List.of(source, other), List.of(),
                List.of(first.inputs().getFirst(), new PipelineInput("otherImage", UPLOADED_GEOTIFF,
                        new PortReference("other", "upload"))),
                List.of(new PipelineResult("left", SOURCE_RASTER, new PortReference("ingest", "sourceRaster")),
                        new PipelineResult("right", SOURCE_RASTER, new PortReference("other", "sourceRaster"))));
        var supplied = Map.of("image", upload.artifactId(), "otherImage", upload.artifactId());
        var reader = mock(ArtifactService.class, org.mockito.AdditionalAnswers.delegatesTo(artifacts));
        var catalogue = new CapabilityCatalogue();
        var plugins = new PluginRegistry(List.of(new tr.edu.iyte.gradplatform.plugin.ingestion.GenericGeoTIFFIngestor()),
                catalogue);
        var validator = new WorkflowValidator(plugins, catalogue, new TypeCompatibilityService());
        var current = new SubmissionBinder(revisions, validator, plugins, mock(ProcessingEngineResolver.class),
                reader, List.of());
        assertThat(current.bindDefinition(graph, supplied, Optional.empty()).inputs())
                .containsOnly(entry("image", upload), entry("otherImage", upload));
        verify(reader).resolve(upload.artifactId(), UPLOADED_GEOTIFF);
        Files.delete(root.resolve("objects").resolve(upload.artifactId().value().toString()));
        var failure = reject(() -> current.bindDefinition(graph, supplied, Optional.empty()),
                "ARTIFACT_MISSING_PAYLOAD", "ARTIFACT_MISSING_PAYLOAD");
        assertThat(failure.issues()).extracting(WorkflowValidator.Issue::location)
                .containsExactly("inputs/image", "inputs/otherImage");
        verify(reader, times(2)).resolve(upload.artifactId(), UPLOADED_GEOTIFF);
    }

    @Test
    void ingestionOnlyRevisionDoesNotBindAnUnusedEngine() throws IOException {
        var source = new PipelineResult("source", SOURCE_RASTER, new PortReference("ingest", "sourceRaster"));
        revisions.append(id, new PipelineDefinition(id, 1, "Ingest", Map.of(), List.of(first.stages().getFirst()),
                List.of(), first.inputs(), List.of(source)));
        var inputs = Map.of("image", upload.artifactId());
        assertThat(binder.bind(id, 2, inputs, Optional.empty()).engine()).isEmpty();
        reject(() -> binder.bind(id, 2, inputs, Optional.of(new PluginId("mock-engine"))), "UNUSED_PROVIDER");
    }

    @Test
    void reportsIndependentProblemsInStableOrder() {
        var supplied = Map.of("z", upload.artifactId(), "a/b", ArtifactId.generate());
        var rejection = reject(() -> binder.bind(id, 1, supplied, Optional.of(new PluginId("absent"))),
                "MISSING_INPUT", "UNDECLARED_INPUT", "UNDECLARED_INPUT", "UNKNOWN_PROVIDER");
        assertThat(rejection.issues()).extracting(WorkflowValidator.Issue::location)
                .containsExactly("inputs/image", "inputs/a~1b", "inputs/z", "provider");
    }

    @Test
    void rejectsMissingRecordsWrongTypesAndCorruptOrMissingBytes() throws IOException {
        reject(() -> bind(ArtifactId.generate()), "ARTIFACT_NOT_FOUND");
        var result = artifacts.publish(RESULT_BUNDLE, "application/json", Map.of(), null, out -> out.write(1));
        try {
            reject(() -> bind(result.artifactId()), "ARTIFACT_TYPE_MISMATCH");
        } finally {
            jdbc.update("DELETE FROM artifact WHERE artifact_id = ?", result.artifactId().value());
        }
        var path = root.resolve("objects").resolve(upload.artifactId().value().toString());
        var bytes = Files.readAllBytes(path);
        bytes[0] ^= 1;
        Files.write(path, bytes);
        reject(() -> bind(upload.artifactId()), "ARTIFACT_DIGEST_MISMATCH");
        Files.write(path, new byte[1]);
        reject(() -> bind(upload.artifactId()), "ARTIFACT_SIZE_MISMATCH");
        Files.delete(path);
        reject(() -> bind(upload.artifactId()), "ARTIFACT_MISSING_PAYLOAD");
    }

    private void bind(ArtifactId input) throws IOException {
        binder.bind(id, 1, Map.of("image", input), Optional.empty());
    }

    @Test
    void rechecksRemovedPluginsChangedSchemasAndLiveReadiness() throws IOException {
        var inputs = Map.of("image", upload.artifactId());
        reject(() -> withPlugins().bind(id, 1, inputs, Optional.empty()), "MISSING_PLUGIN");
        var plugin = mock(DataIngestor.class);
        var required = new ParameterDefinition(ParameterType.INTEGER, true, null, Set.of(), null, null);
        when(plugin.descriptor()).thenReturn(ingestor(required, INGEST.ports()));
        reject(() -> withPlugins(plugin).bind(id, 1, inputs, Optional.empty()), "INVALID_PARAMETER");

        var band = new ParameterDefinition(ParameterType.INTEGER, false, 2, Set.of(), null, null);
        when(plugin.descriptor()).thenReturn(ingestor(band, INGEST.ports()));
        when(plugin.readiness()).thenReturn(PluginReadiness.unavailable("Maintenance"), PluginReadiness.available());
        var current = withPlugins(plugin);
        reject(() -> current.bind(id, 1, inputs, Optional.empty()), "PLUGIN_UNAVAILABLE");
        var bound = current.bind(id, 1, inputs, Optional.of(new PluginId("mock-engine")));
        assertThat(bound.engine().orElseThrow().selection()).isEqualTo(ProcessingEngineResolver.Selection.EXPLICIT);
        assertThat(bound.stages().get("ingest").parameters()).containsExactly(entry("band", 2));
        assertThat(bound.stages().get("ingest").version()).isEqualTo(new PluginVersion("2.0.0"));
    }

    @Test
    void omittedOptionalInputIsAllowedButMustBeVerifiedWhenPresent() throws IOException {
        var plugin = mock(DataIngestor.class);
        var optional = new PortDefinition("upload", PortDirection.INPUT, UPLOADED_GEOTIFF, false);
        when(plugin.descriptor()).thenReturn(ingestor(
                new ParameterDefinition(ParameterType.INTEGER, false, null, Set.of(), null, null),
                List.of(optional, INGEST.ports().getLast())));
        when(plugin.readiness()).thenReturn(PluginReadiness.available());
        var current = withPlugins(plugin);
        assertThat(current.bind(id, 1, Map.of(), Optional.empty()).inputs()).isEmpty();
        reject(() -> current.bind(id, 1, Map.of("image", ArtifactId.generate()), Optional.empty()),
                "ARTIFACT_NOT_FOUND");
    }

    private PluginDescriptor ingestor(ParameterDefinition band, List<PortDefinition> ports) {
        return new PluginDescriptor(INGEST.id(), new PluginVersion("2.0.0"), "Changed", "Test ingestor",
                INGEST.category(), ports, Set.of(), new ParameterSchema(Map.of("band", band)));
    }

    private SubmissionBinder withPlugins(Plugin... plugins) {
        var catalogue = new CapabilityCatalogue();
        var registered = new ArrayList<>(List.of(plugins));
        registered.add(new MockEngine(catalogue, 0));
        var registry = new PluginRegistry(registered, catalogue);
        var validator = new WorkflowValidator(registry, catalogue, new TypeCompatibilityService());
        var defaults = new DefaultPreparationProvider(registry, catalogue, "mock-engine");
        return new SubmissionBinder(revisions, validator, registry,
                new ProcessingEngineResolver(registry, defaults), artifacts, List.of());
    }

    private SubmissionRejected reject(ThrowableAssert.ThrowingCallable call, String... codes) {
        var failure = catchThrowableOfType(SubmissionRejected.class, call);
        assertThat(failure.issues()).extracting(WorkflowValidator.Issue::code).containsExactly(codes);
        return failure;
    }
}
