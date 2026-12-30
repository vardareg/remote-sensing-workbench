package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.Map;
import java.util.Set;

import tr.edu.iyte.gradplatform.model.DataType;

public interface ProcessingEngine extends Plugin {
    /** Adapters opt in to additional input families explicitly. */
    default Set<DataType> supportedUploads() {
        return Set.of(DataType.UPLOADED_GEOTIFF);
    }

    default Set<DataType> recommendations() {
        return Set.of();
    }

    /** Trusted, snapshot-safe settings, separate from workflow parameters. */
    record Configuration(ParameterSchema schema, Map<String, Object> values) {
        public Configuration {
            values = Map.copyOf(values);
        }

        public Map<String, Object> resolve() {
            return schema.resolve(values);
        }
    }

    default Configuration configuration() {
        return new Configuration(new ParameterSchema(Map.of()), Map.of());
    }
}
