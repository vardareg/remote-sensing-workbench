package tr.edu.iyte.gradplatform.model;

import java.io.IOException;
import java.io.OutputStream;

/** Write one complete payload. The caller owns the destination stream. */
@FunctionalInterface
public interface ContentWriter {
    void writeTo(OutputStream output) throws IOException;
}
