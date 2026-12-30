package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.*;

/** Seekable UInt16 planes on disk. A view is valid only during its visit. */
final class RasterBlocks {
    static final int EDGE = 512;

    @FunctionalInterface
    interface Visitor {
        void visit(int column, int row, int width, int height, List<ShortBuffer> planes) throws IOException;
    }

    private RasterBlocks() {}

    @FunctionalInterface
    interface RowFilter {
        void apply(ByteBuffer line, int row) throws IOException;
    }

    /** Interleave one native scanline at a time, discarding only the optional SCL halo. */
    static void writeRows(Path directory, RasterGrid grid, RasterGrid.Window crop, List<String> bands,
                          RowFilter filter, java.io.OutputStream output) throws IOException {
        try (var files = new Planes()) {
            for (String name : bands) {
                var input = FileChannel.open(directory.resolve(name + ".bin"), READ, NOFOLLOW_LINKS);
                files.inputs.add(input);
                if (input.size() != grid.cells() * Short.BYTES) throw new IOException("Unexpected plane length");
                input.position((long) crop.row() * grid.width() * Short.BYTES);
            }
            var rows = bands.stream().map(name -> ByteBuffer.allocate(grid.width() * Short.BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN)).toList();
            var row = ByteBuffer.allocate(crop.width() * bands.size() * Short.BYTES).order(ByteOrder.LITTLE_ENDIAN);
            for (int y = 0; y < crop.height(); y++) {
                if (Thread.currentThread().isInterrupted()) throw new IOException("Raster assembly interrupted");
                for (int i = 0; i < rows.size(); i++) {
                    var buffer = rows.get(i).clear();
                    while (buffer.hasRemaining()) {
                        if (files.inputs.get(i).read(buffer) <= 0) throw new IOException("Incomplete plane");
                    }
                }
                row.clear();
                for (int x = crop.column(); x < crop.column() + crop.width(); x++) {
                    for (int i = 0; i < rows.size(); i++) row.putShort(rows.get(i).getShort(x * Short.BYTES));
                }
                filter.apply(row.flip(), y);
                output.write(row.array());
            }
        }
    }

    static void stack(Path directory, RasterGrid grid, List<String> bands, int edge, Visitor visitor)
            throws IOException {
        if (edge <= 0 || edge > EDGE || bands.isEmpty() || bands.size() > 16) {
            throw new IllegalArgumentException("Invalid block or band count");
        }
        try (var files = new Planes();
             var output = FileChannel.open(directory.resolve("stack.bin"), CREATE_NEW, WRITE)) {
            var buffers = bands.stream().map(name ->
                    ByteBuffer.allocate(edge * edge * Short.BYTES).order(ByteOrder.LITTLE_ENDIAN)).toList();
            for (String name : bands) {
                if (!name.matches("[A-Z][A-Z0-9]{0,15}")) {
                    throw new IllegalArgumentException("Invalid raster band");
                }
                var input = FileChannel.open(directory.resolve(name + ".bin"), READ, NOFOLLOW_LINKS);
                files.inputs.add(input);
                if (input.size() != grid.cells() * Short.BYTES) {
                    throw new IOException("Unexpected raster plane length");
                }
            }
            for (int y = 0; y < grid.height();) {
                int height = Math.min(edge, grid.height() - y);
                for (int x = 0; x < grid.width();) {
                    int width = Math.min(edge, grid.width() - x);
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("Raster assembly interrupted");
                    }
                    for (int band = 0; band < bands.size(); band++) {
                        var buffer = buffers.get(band).clear();
                        var input = files.inputs.get(band);
                        for (int row = 0; row < height; row++) {
                            long index = (long) (y + row) * grid.width() + x;
                            int start = buffer.position();
                            buffer.limit(start + width * Short.BYTES);
                            input.position(index * Short.BYTES);
                            while (buffer.hasRemaining()) {
                                if (input.read(buffer) <= 0) {
                                    throw new IOException("Incomplete raster row");
                                }
                            }
                            var line = buffer.slice(start, width * Short.BYTES);
                            output.position((band * grid.cells() + index) * Short.BYTES);
                            while (line.hasRemaining()) {
                                if (output.write(line) <= 0) {
                                    throw new IOException("Incomplete raster write");
                                }
                            }
                        }
                        buffer.flip();
                    }
                    visitor.visit(x, y, width, height, buffers.stream()
                            .map(buffer -> buffer.asShortBuffer().asReadOnlyBuffer()).toList());
                    x += width;
                }
                y += height;
            }
            output.force(true);
        }
    }

    private static final class Planes implements AutoCloseable {
        private final List<FileChannel> inputs = new java.util.ArrayList<>();

        @Override
        public void close() throws IOException {
            IOException failure = null;
            for (var input : inputs) {
                try {
                    input.close();
                } catch (IOException error) {
                    failure = error;
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }
}
