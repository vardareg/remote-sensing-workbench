package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.channels.SeekableByteChannel;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.ContentWriter;

interface ArtifactStore {

    SeekableByteChannel open(ArtifactId id, String storageKey) throws IOException;

    void unlink(ArtifactId id, String storageKey) throws IOException;

    RasterWorkspace rasterWorkspace(long requiredBytes) throws IOException;

    /** Large files live in recoverable step storage until their immutable links exist. */
    Staged stage(RasterWorkspace workspace, boolean preview, ContentWriter writer) throws IOException;

    Staged stage(ContentWriter writer) throws IOException;

    interface Staged extends AutoCloseable {
        SeekableByteChannel open() throws IOException;

        long sizeBytes();

        String sha256();

        /** Returns the private storage key only after linking the complete payload without replacement. */
        String finish(ArtifactId id) throws IOException;

        @Override
        void close() throws IOException;
    }
}
