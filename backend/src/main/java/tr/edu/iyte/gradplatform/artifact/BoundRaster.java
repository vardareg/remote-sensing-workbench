package tr.edu.iyte.gradplatform.artifact;

import tr.edu.iyte.gradplatform.model.RasterInput;

/** Opaque binding. Only the artifact boundary can construct or redeem it. */
final class BoundRaster implements RasterInput {
    @FunctionalInterface
    interface Binding {
        ArtifactRepository.Payload resolve() throws ArtifactAccessException;
    }

    private final Binding binding;

    BoundRaster(Binding binding) {
        this.binding = binding;
    }

    static ArtifactRepository.Payload resolve(RasterInput input) throws ArtifactAccessException {
        if (!(input instanceof BoundRaster bound)) {
            throw new IllegalArgumentException("Expected a raster bound by this store");
        }
        return bound.binding.resolve();
    }
}
