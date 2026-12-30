package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import tr.edu.iyte.gradplatform.model.ContentWriter;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterInput;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.contract.*;

public final class ScopedArtifactAccess implements ArtifactAccess {
    private final ArtifactService artifacts;
    private final PluginDescriptor descriptor;
    private final Map<String, DataReference> inputs;
    private final Thread owner = Thread.currentThread();
    private final List<InputStream> streams = new ArrayList<>();
    private boolean closed;
    private final ArtifactService.VerifiedRaster prepared;
    private boolean opened;
    private final Map<String, String> provenance;

    public ScopedArtifactAccess(ArtifactService artifacts, PluginDescriptor descriptor, Map<String, DataReference> inputs) {
        this(artifacts, descriptor, inputs, Map.of());
    }

    public ScopedArtifactAccess(ArtifactService artifacts, PluginDescriptor descriptor,
                                Map<String, DataReference> inputs, Map<String, String> provenance) {
        this(artifacts, descriptor, inputs, provenance, null);
    }

    /** The interactive caller owns this verified stream even if plugin validation fails. */
    public ScopedArtifactAccess(ArtifactService artifacts, PluginDescriptor descriptor,
                                ArtifactService.VerifiedRaster prepared) {
        this(artifacts, descriptor, Map.of("raster", prepared.reference()), Map.of(), prepared);
    }

    private ScopedArtifactAccess(ArtifactService artifacts, PluginDescriptor descriptor,
                                 Map<String, DataReference> inputs, Map<String, String> provenance,
                                 ArtifactService.VerifiedRaster prepared) {
        this.prepared = prepared;
        this.provenance = Map.copyOf(provenance);
        this.artifacts = artifacts;
        this.descriptor = descriptor;
        this.inputs = Map.copyOf(inputs);
    }

    @Override
    public Map<String, String> provenance() {
        requireActive();
        return provenance;
    }

    @Override
    public InputStream openInput(String inputPort) throws IOException {
        var ref = requireInput(inputPort);
        var type = requirePort(inputPort, PortDirection.INPUT).type();
        if (prepared != null) {
            if (opened || type != DataType.PREPARED_RASTER) throw new IllegalStateException("Invalid profile input");
            opened = true;
            return prepared.stream();
        }
        var input = artifacts.open(ref, type);
        streams.add(input);
        return input;
    }

    @Override
    public RasterInput bindRaster(String inputPort) {
        var claim = requireInput(inputPort);
        if (prepared != null) throw new IllegalStateException("Profile input is already bound");
        var type = requirePort(inputPort, PortDirection.INPUT).type();
        return new BoundRaster(() -> {
            requireActive();
            return artifacts.inputPayload(claim, type);
        });
    }

    @Override
    public RasterMetadata inputRasterMetadata(String inputPort) throws IOException {
        var ref = requireInput(inputPort);
        var type = requirePort(inputPort, PortDirection.INPUT).type();
        return prepared == null ? artifacts.rasterMetadata(ref, type) : prepared.raster();
    }

    private DataReference requireInput(String inputPort) {
        requireActive();
        var ref = inputs.get(inputPort);
        if (ref == null) {
            throw new IllegalArgumentException("Unbound input port");
        }
        return ref;
    }

    @Override
    public DataReference publish(String outputPort, String mediaType, Map<String, String> metadata,
                                 ContentWriter writer) throws IOException {
        return publish(outputPort, mediaType, metadata, null, writer);
    }

    @Override
    public DataReference publish(String outputPort, String mediaType, Map<String, String> metadata,
                                 RasterMetadata raster, ContentWriter writer) throws IOException {
        requireActive();
        var port = requirePort(outputPort, PortDirection.OUTPUT);
        try {
            if (prepared != null) {
                if (port.type() != DataType.SPECTRAL_PROFILE || raster != null) {
                    throw new PluginOutputException("Expected a spectral profile");
                }
                try (var staged = artifacts.stageProfile(writer)) {
                    return artifacts.commitProfile(prepared, mediaType, metadata, staged);
                }
            }
            return artifacts.publish(port.type(), mediaType, metadata, raster, writer);
        } catch (ArtifactAccessException inputFailure) {
            // A writer may stream a previously published input into this output.
            throw inputFailure;
        } catch (IOException | RuntimeException failure) {
            throw new ArtifactPublicationException(failure);
        }
    }

    private void requireActive() {
        if (Thread.currentThread() != owner || closed) {
            throw new IllegalStateException("Artifact access outside its invocation");
        }
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        requireActive();
        closed = true;
        IOException failure = null;
        for (var input : streams) {
            try {
                input.close();
            } catch (IOException error) {
                if (failure == null) {
                    failure = error;
                } else {
                    failure.addSuppressed(error);
                }
            }
        }
        streams.clear();
        if (failure != null) {
            throw failure;
        }
    }

    private PortDefinition requirePort(String name, PortDirection direction) {
        return descriptor.ports().stream()
                .filter(port -> port.direction() == direction && port.name().equals(name))
                .findFirst().orElseThrow(() -> direction == PortDirection.OUTPUT
                        ? new PluginOutputException("Undeclared output port")
                        : new IllegalArgumentException("Undeclared input port"));
    }
}
