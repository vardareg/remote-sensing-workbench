package tr.edu.iyte.gradplatform.plugin.contract;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.RasterInput;
import tr.edu.iyte.gradplatform.model.RasterMetadata;

/** One invocation owns the bound inputs and declared outputs. PluginInvoker closes the scope. */
public interface ArtifactAccess extends AutoCloseable {
    @Override
    default void close() throws IOException {}

    /** Immutable facts resolved for this invocation, never supplied by the client. */
    default Map<String, String> provenance() { return Map.of(); }

    InputStream openInput(String inputPort) throws IOException;

    /** Defer verification and opening until the adapter has reserved its working space. */
    default RasterInput bindRaster(String inputPort) throws IOException {
        throw new IOException("Local raster access unavailable");
    }

    default RasterMetadata inputRasterMetadata(String inputPort) throws IOException {
        throw new IOException("Raster metadata requires catalogue support");
    }

    /** The platform owns the stream and publishes only after the writer succeeds. */
    DataReference publish(String outputPort, String mediaType, Map<String, String> metadata,
                          ContentWriter writer) throws IOException;

    /** Older access providers must not silently discard catalogue fields. */
    default DataReference publish(String outputPort, String mediaType, Map<String, String> metadata,
                                  RasterMetadata raster, ContentWriter writer) throws IOException {
        if (raster != null) {
            throw new IOException("Raster publication requires catalogue support");
        }
        return publish(outputPort, mediaType, metadata, writer);
    }
}
