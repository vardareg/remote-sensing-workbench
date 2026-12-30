package tr.edu.iyte.gradplatform.workspace;

import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.Locale;
import java.util.Map;

import tr.edu.iyte.gradplatform.catalogue.EditorCatalogue;
import tr.edu.iyte.gradplatform.artifact.ProductRegion;
import tr.edu.iyte.gradplatform.artifact.SatelliteBands;
import tr.edu.iyte.gradplatform.plugin.ingestion.LandsatIngestor;
import tr.edu.iyte.gradplatform.plugin.ingestion.Sentinel2Ingestor;
import tr.edu.iyte.gradplatform.plugin.contract.OperationDefinition;
import tr.edu.iyte.gradplatform.plugin.contract.PortDirection;
import tr.edu.iyte.gradplatform.plugin.contract.CapabilityId;
import tr.edu.iyte.gradplatform.plugin.contract.PluginId;
import tr.edu.iyte.gradplatform.workflow.*;

import static tr.edu.iyte.gradplatform.model.DataType.*;
import static tr.edu.iyte.gradplatform.plugin.contract.PluginCategory.*;

final class InitialDraft {
    static final String EXPLORE = "EXPLORE";

    private InitialDraft() {}

    static PipelineDefinition paired(String id, ProjectService.Create command, LibraryService.Detail before,
                                     LibraryService.Detail after, EditorCatalogue.Snapshot catalogue) {
        for (var choice : command.selections()) {
            if (!"band-math".equals(choice.pluginId()) && !"threshold-area/area".equals(choice.key())) throw invalid();
            for (var source : List.of(before, after)) {
                if (!source.supportedOperations().contains(choice.key())) {
                    throw new WorkspaceException("INVALID_SELECTION", source.product().productId() + " · "
                            + source.operationReasons().getOrDefault(choice.key(), "Unsupported index."));
                }
            }
        }
        // Resolve catalogue presets and native grid groups once, then duplicate only the date-dependent path.
        var single = selected(id, command, before, catalogue);
        var stages = new ArrayList<PipelineStage>();
        var inputs = new ArrayList<PipelineInput>();
        var edges = new ArrayList<PipelineEdge>();
        var results = new ArrayList<PipelineResult>();
        var reports = new HashSet<String>();
        for (var result : single.results()) {
            if (result.type() == THRESHOLD_REPORT) reports.add(result.source().stageId());
        }
        for (String role : List.of("before", "after")) {
            for (var input : single.inputs()) {
                inputs.add(new PipelineInput(input.name().replace("image", role), input.type(), dated(input.target(), role)));
            }
            for (var stage : single.stages()) {
                if (reports.contains(stage.id())) continue;
                stages.add(new PipelineStage(stage.id() + "-" + role, stage.category(), stage.reference(), stage.parameters()));
            }
            for (var edge : single.edges()) {
                if (reports.contains(edge.target().stageId())) continue;
                edges.add(new PipelineEdge(edge.id() + "-" + role, dated(edge.source(), role), dated(edge.target(), role)));
            }
        }
        for (var result : single.results()) {
            String name = result.name();
            if (result.type() == THRESHOLD_REPORT) {
                stages.add(single.stages().stream().filter(s -> s.id().equals(result.source().stageId())).findFirst().orElseThrow());
                var edge = single.edges().stream().filter(e -> e.target().stageId().equals(result.source().stageId()))
                        .findFirst().orElseThrow(InitialDraft::invalid);
                if (reports.contains(edge.source().stageId())) throw invalid();
                edges.add(new PipelineEdge(edge.id(), new PortReference(edge.source().stageId() + "-change", "difference"),
                        edge.target()));
                results.add(result);
                continue;
            }
            String change = name + "-change";
            stages.add(new PipelineStage(change, ANALYSIS_TOOL,
                    new StageReference.Plugin(new PluginId("index-change")), Map.of()));
            for (String role : List.of("before", "after")) {
                var source = dated(result.source(), role);
                edges.add(new PipelineEdge(change + "-" + role, source, new PortReference(change, role)));
                results.add(new PipelineResult(name + "-" + role, DERIVED_RASTER, source));
            }
            results.add(new PipelineResult(change, DERIVED_RASTER, new PortReference(change, "difference")));
        }
        return new PipelineDefinition(id, 1, command.displayName(), Map.of(), stages, edges, inputs, results);
    }

    private static PortReference dated(PortReference port, String role) {
        return new PortReference(port.stageId() + "-" + role, port.portName());
    }


    static PipelineDefinition selected(String id, ProjectService.Create command, LibraryService.Detail image,
                                       EditorCatalogue.Snapshot catalogue) {
        String reader = image.product() == null ? "generic-geotiff-ingestor" : switch (image.product().version()) {
            case 1 -> Sentinel2Ingestor.ID;
            case 2 -> LandsatIngestor.ID;
            default -> throw invalid();
        };
        var base = build(id, command.displayName(), List.of(), command.region(), reader);
        var stages = new ArrayList<>(base.stages());
        var edges = new ArrayList<>(base.edges());
        var results = new ArrayList<PipelineResult>();
        var sources = new HashMap<String, PortReference>();
        var selected = new HashMap<String, OperationDefinition>();
        var used = new HashSet<>(Set.of("ingest", "prepare", "image", "ingest-20", "prepare-20", "image-20"));
        var inputs = new ArrayList<>(base.inputs());
        var grids = new HashSet<Integer>();
        for (var choice : command.selections()) {
            var plugin = catalogue.plugins().stream().filter(p -> p.id().equals(choice.pluginId()))
                    .findFirst().orElseThrow(InitialDraft::invalid);
            var op = plugin.operations().stream().filter(o -> o.basic() && o.operationId().equals(choice.operationId()))
                    .findFirst().orElseThrow(InitialDraft::invalid);
            if (!image.supportedOperations().contains(choice.key())) throw invalid();
            selected.put(choice.key(), op);
            if (image.product() != null && choice.inputOperation() == null) {
                grids.add(SatelliteBands.resolution(image.product().version(), op.requiredBands()));
            }
            String stem = op.operationId().toLowerCase(Locale.ROOT);
            String stage = stem;
            for (int i = 2; !used.add(stage); i++) stage = stem + "-" + i;
            var settings = new HashMap<>(op.preset());
            if (choice.settings() != null) settings.putAll(choice.settings());
            if (!settings.entrySet().containsAll(op.preset().entrySet()) || settings.containsValue(null)) throw invalid();
            try {
                stages.add(new PipelineStage(stage, plugin.category(),
                        new StageReference.Plugin(new PluginId(plugin.id())), settings));
            } catch (IllegalArgumentException malformed) {
                throw invalid();
            }
            var output = plugin.ports().stream().filter(p -> p.name().equals(op.outputPort())
                    && p.direction() == PortDirection.OUTPUT).findFirst().orElseThrow();
            var port = new PortReference(stage, output.name());
            sources.put(choice.key(), port);
            results.add(new PipelineResult(stage, output.type(), port));
        }
        if (image.product() != null) {
            try {
                if (grids.isEmpty()) command.region().validate(image.product());
                for (int step : grids) command.region().validate(image.product(), step);
            } catch (IllegalArgumentException invalid) {
                throw new WorkspaceException("INVALID_REGION", invalid.getMessage());
            }
        }
        if (grids.size() > 1) {
            stages.add(new PipelineStage("ingest-20", DATA_INGESTOR,
                    new StageReference.Plugin(new PluginId(reader)), command.region().parameters()));
            stages.add(new PipelineStage("prepare-20", PROCESSING_ENGINE,
                    new StageReference.Capability(new CapabilityId("raster.prepare")), Map.of()));
            edges.add(new PipelineEdge("source-20", new PortReference("ingest-20", "sourceRaster"),
                    new PortReference("prepare-20", "sourceRaster")));
            inputs.add(new PipelineInput("image-20", UPLOADED_PRODUCT, new PortReference("ingest-20", "upload")));
        }
        for (var choice : command.selections()) {
            var op = selected.get(choice.key());
            String stage = sources.get(choice.key()).stageId();
            String preparation = grids.size() > 1 && SatelliteBands.resolution(image.product().version(),
                    op.requiredBands()) == 20 ? "prepare-20" : "prepare";
            var source = choice.inputOperation() == null ? new PortReference(preparation, "preparedRaster")
                    : sources.get(choice.inputOperation());
            if (source == null || (choice.inputOperation() == null ? choice.inputPort() != null
                    : !source.portName().equals(choice.inputPort()))) throw invalid();
            edges.add(new PipelineEdge("to-" + stage, source, new PortReference(stage, op.inputPort())));
        }
        return new PipelineDefinition(id, 1, command.displayName(), Map.of(), stages, edges, inputs, results);
    }

    private static WorkspaceException invalid() {
        return new WorkspaceException("INVALID_SELECTION", "Check the selected operations, settings and input layers.");
    }

    static PipelineDefinition build(String pipelineId, String name, List<String> operations) {
        return build(pipelineId, name, operations, null, "generic-geotiff-ingestor");
    }

    private static PipelineDefinition build(String pipelineId, String name, List<String> operations,
                                            ProductRegion region, String reader) {
        var stages = new ArrayList<PipelineStage>();
        var edges = new ArrayList<PipelineEdge>();
        var results = new ArrayList<PipelineResult>();
        stages.add(new PipelineStage("ingest", DATA_INGESTOR,
                new StageReference.Plugin(new PluginId(reader)),
                region == null ? Map.of() : region.parameters()));
        stages.add(new PipelineStage("prepare", PROCESSING_ENGINE,
                new StageReference.Capability(new CapabilityId("raster.prepare")), Map.of()));
        edges.add(new PipelineEdge("source", new PortReference("ingest", "sourceRaster"),
                new PortReference("prepare", "sourceRaster")));
        for (String op : operations) {
            if (EXPLORE.equals(op)) {
                results.add(new PipelineResult("image-preview", PREPARED_RASTER,
                        new PortReference("prepare", "preparedRaster")));
                continue;
            }
            String id = op.toLowerCase(Locale.ROOT);
            stages.add(new PipelineStage(id, ANALYSIS_TOOL, new StageReference.Plugin(new PluginId("band-math")),
                    Map.of("operation", op)));
            edges.add(new PipelineEdge("to-" + id, new PortReference("prepare", "preparedRaster"),
                    new PortReference(id, "raster")));
            results.add(new PipelineResult(id, DERIVED_RASTER, new PortReference(id, "result")));
        }
        var input = new PipelineInput("image", region == null ? UPLOADED_GEOTIFF : UPLOADED_PRODUCT, new PortReference("ingest", "upload"));
        return new PipelineDefinition(pipelineId, 1, name, Map.of(), stages, edges, List.of(input), results);
    }
}
