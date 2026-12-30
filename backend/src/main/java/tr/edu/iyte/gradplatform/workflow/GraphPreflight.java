package tr.edu.iyte.gradplatform.workflow;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import tr.edu.iyte.gradplatform.model.DataReference;

/** Resolve coupled stages together when per-stage input checks cannot determine a shared window. */
public interface GraphPreflight {
    Map<String, Map<String, String>> resolve(WorkflowTopology graph, Map<String, DataReference> inputs,
                                              Function<String, Set<String>> downstreamBands);

    /** Called after every reader has resolved its real grid, including readers later in the stage list. */
    default Map<String, String> previousSampleTypes(WorkflowTopology graph, Map<String, DataReference> inputs,
                                                   Function<String, Map<String, String>> facts) {
        return Map.of();
    }
}
