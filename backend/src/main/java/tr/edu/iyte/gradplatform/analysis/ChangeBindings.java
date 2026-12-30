package tr.edu.iyte.gradplatform.analysis;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import tr.edu.iyte.gradplatform.artifact.*;
import tr.edu.iyte.gradplatform.model.AcquisitionPair;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.ProductMetadata;
import tr.edu.iyte.gradplatform.plugin.analysis.ChangeTool;
import tr.edu.iyte.gradplatform.plugin.ingestion.LandsatIngestor;
import tr.edu.iyte.gradplatform.plugin.ingestion.Sentinel2Ingestor;
import tr.edu.iyte.gradplatform.workflow.*;

/** Trace the two named edges. Neither stage order nor the order of a map establishes time. */
final class ChangeBindings {
    private final WorkflowTopology topology;
    private final Map<String, DataReference> uploads = new HashMap<>();
    private final Map<String, String> inputNames = new HashMap<>();
    private final Map<String, Map<String, String>> facts = new HashMap<>();
    private final SatelliteWindows windows;
    private final Map<String, SatelliteWindows.PairedPlan> plans = new HashMap<>();
    private final ChangeBudget budget = new ChangeBudget();
    private final Function<String, Set<String>> bands;
    private record Selection(ArtifactId before, ArtifactId after, ProductRegion area) {}
    private Selection selection;

    private ChangeBindings(WorkflowTopology graph, Map<String, DataReference> inputs, SatelliteWindows windows,
                           Function<String, Set<String>> bands) {
        this.windows = windows;
        this.bands = bands;
        topology = graph;
        for (var input : graph.inputs()) {
            uploads.put(input.target().stageId(), inputs.get(input.name()));
            inputNames.put(input.target().stageId(), input.name());
        }
    }

    static Map<String, Map<String, String>> resolve(WorkflowTopology graph, Map<String, DataReference> inputs,
                                                   SatelliteWindows windows, Function<String, Set<String>> bands) {
        var changes = graph.stages().stream().filter(s -> plugin(s, ChangeTool.ID)).toList();
        if (changes.isEmpty()) return Map.of();
        var binding = new ChangeBindings(graph, inputs, windows, bands);
        for (var stage : changes) binding.bind(stage);
        binding.budget.verify(windows);
        return binding.facts;
    }

    private static boolean plugin(PipelineStage stage, String id) {
        return stage.reference() instanceof StageReference.Plugin ref && ref.id().value().equals(id);
    }

    private PipelineStage parent(PipelineStage target, String port) {
        var source = topology.producer(new PortReference(target.id(), port));
        if (source == null) throw new IllegalArgumentException("Connect " + port + " to a stage in this run.");
        return source;
    }

    private record Branch(PipelineStage index, PipelineStage preparation, PipelineStage reader,
                          DataReference upload, ProductMetadata product) {}

    private Branch trace(PipelineStage change, String port) {
        var index = parent(change, port);
        if (!plugin(index, "band-math")) throw new IllegalArgumentException("Connect two Band math indices to Index change.");
        var preparation = parent(index, "raster");
        var reader = parent(preparation, "sourceRaster");
        var upload = uploads.get(reader.id());
        var product = windows.inspect(upload);
        if (!plugin(reader, product.version() == 1 ? Sentinel2Ingestor.ID : LandsatIngestor.ID)) {
            throw new IllegalArgumentException("Choose the reader for this product family.");
        }
        var name = inputNames.get(reader.id());
        if (name.matches("(before|after)(-20)?") && !name.startsWith(port)) {
            throw new IllegalArgumentException("Connect earlier indices to before and later indices to after.");
        }
        return new Branch(index, preparation, reader, upload, product);
    }

    private void bind(PipelineStage stage) {
        var a = trace(stage, "before");
        var b = trace(stage, "after");
        AcquisitionPair.validate(a.product, b.product);
        if (!a.product.acquiredAt().isBefore(b.product.acquiredAt())) {
            throw new IllegalArgumentException("The before port requires the earlier acquisition date.");
        }
        String index = (String) a.index.parameters().get("operation");
        if (!index.equals(b.index.parameters().get("operation"))) {
            throw new IllegalArgumentException("Use the same index on both dates.");
        }
        var region = ProductRegion.from(a.reader.parameters());
        if (!region.equals(ProductRegion.from(b.reader.parameters()))) {
            throw new IllegalArgumentException("Use one area in the earlier product's coordinates for both dates.");
        }
        var requested = new Selection(a.upload.artifactId(), b.upload.artifactId(), region);
        if (selection != null && !selection.equals(requested)) {
            throw new IllegalArgumentException("Use the same two source products and area on every change grid.");
        }
        selection = requested;
        var pair = ChangeTool.dates(a.product, b.product, index);
        var change = new HashMap<>(pair.facts());
        change.put("operation", index);
        change.put("validity", "both-valid-v1");
        record(stage.id(), Map.copyOf(change));
        bindBranch(a, a, b, region, pair.as("before"));
        bindBranch(b, a, b, region, pair.as("after"));
        budget.output(stage.id(), plans.get(a.reader.id()).indexBytes());
    }

    private void bindBranch(Branch branch, Branch a, Branch b, ProductRegion region, AcquisitionPair dates) {
        record(branch.index.id(), dates.facts());
        var plan = plans.computeIfAbsent(branch.reader.id(), id -> windows.paired(branch.upload, a.product,
                b.product, region, bands.apply(id), branch.product.version(), dates.role()));
        record(branch.reader.id(), plan.provenance());
        budget.branch(branch.reader.id(), branch.preparation.id(), branch.index.id(), plan);
    }

    private void record(String id, Map<String, String> properties) {
        var previous = facts.putIfAbsent(id, properties);
        if (previous != null && !previous.equals(properties)) {
            throw new IllegalArgumentException("The shared stage " + id + " has conflicting dates or grids.");
        }
    }
}
