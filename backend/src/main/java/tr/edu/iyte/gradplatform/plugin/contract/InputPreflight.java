package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.List;
import java.util.Map;

import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;

/** Check authoritative upstream inputs without invoking a stage or publishing data.
 * Return stable facts for replay, or reject an incompatible input before admission. */
public interface InputPreflight {
    /** A consumer can require a different numerical contract. Pin that decision in the binding. */
    default Map<String, String> preflight(List<DataReference> sources, Map<String, Object> parameters,
                                         java.util.Set<String> requiredBands, java.util.Set<DataType> consumerOutputs) {
        return preflight(sources, parameters, requiredBands);
    }

    /** Union of the band requirements of reachable operations, independent of stage order. */
    default Map<String, String> preflight(List<DataReference> sources, Map<String, Object> parameters,
                                         java.util.Set<String> requiredBands) {
        return preflight(sources, parameters);
    }

    Map<String, String> preflight(List<DataReference> sources, Map<String, Object> parameters);
}
