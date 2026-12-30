package tr.edu.iyte.gradplatform.plugin.raster;

import java.awt.image.DataBuffer;
import java.awt.image.PixelInterleavedSampleModel;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.stream.IntStream;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

import static javax.imageio.plugins.tiff.BaselineTIFFTagSet.*;
import static javax.imageio.plugins.tiff.GeoTIFFTagSet.*;
import static javax.imageio.plugins.tiff.TIFFTag.*;

/**
 * Uncompressed, interleaved native UTM strips. ImageIO's colour writer forces RGB or alpha
 * on multiband images. Here all extra samples are explicitly unspecified scientific bands.
 */
public final class WindowTiff {
    // Use classic TIFF only when all strip offsets and the final byte fit.
    public static final int MAX_EDGE = 12000;
    private static final int SMALL_EDGE = 512;
    private static final int STRIP_ROWS = 32;
    private final RasterMetadata grid;
    private final WritableRaster samples;
    private final int bands;
    private final boolean raw;

    public WindowTiff(RasterMetadata grid, int dataType) {
        this.grid = grid;
        bands = grid.bandNames().size();
        raw = dataType == DataBuffer.TYPE_USHORT;
        if (grid.srid() == 4326 || large(grid)
                || !(raw && bands == 3 || dataType == DataBuffer.TYPE_DOUBLE && bands == 2)
                || grid.bandNames().stream().anyMatch(s -> !s.matches("[A-Za-z0-9_]{1,12}"))) {
            throw new IllegalArgumentException("Expected a small native source or reflectance window");
        }
        var model = new PixelInterleavedSampleModel(dataType, grid.width(), grid.height(),
                bands, grid.width() * bands, IntStream.range(0, bands).toArray());
        samples = Raster.createWritableRaster(model, null);
    }

    public WritableRaster samples() {
        return samples;
    }

    public void write(OutputStream output) throws IOException {
        int rowBytes = grid.width() * bands * (raw ? Short.BYTES : Double.BYTES);
        output.write(header(grid));
        var line = buffer(rowBytes);
        for (int y = 0; y < grid.height(); y++) {
            line.clear();
            for (int x = 0; x < grid.width(); x++) {
                for (int band = 0; band < bands; band++) {
                    if (raw) line.putShort((short) samples.getSample(x, y, band));
                    else line.putDouble(samples.getSampleDouble(x, y, band));
                }
            }
            output.write(line.array());
        }
    }

    public static boolean large(RasterMetadata grid) {
        return grid.srid() != 4326 && large(grid.width(), grid.height());
    }

    public static boolean large(int width, int height) {
        return width > SMALL_EDGE || height > SMALL_EDGE;
    }

    public static int rowBytes(RasterMetadata grid) {
        return Math.multiplyExact(grid.width(), pixelBytes(grid));
    }

    public static int pixelBytes(RasterMetadata grid) {
        return grid.bandNames().size() * (raw(grid) ? Short.BYTES : Double.BYTES);
    }

    private static boolean raw(RasterMetadata grid) {
        return grid.bandNames().contains("SCL") || grid.bandNames().contains("QA_PIXEL");
    }

    public static long size(RasterMetadata grid) {
        return header(grid).length + (long) grid.height() * rowBytes(grid);
    }

    /** Only for server-written native rasters. Require the complete canonical IFD, including all offsets. */
    public static void checkHeader(InputStream input, RasterMetadata grid) throws IOException {
        var expected = header(grid);
        if (!Arrays.equals(expected, input.readNBytes(expected.length))) {
            throw new IOException("Native TIFF layout disagrees with catalogue");
        }
    }

    public static ByteBuffer row(RasterMetadata grid) {
        return buffer(rowBytes(grid));
    }

    public static void read(InputStream input, ByteBuffer row) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Raster processing interrupted");
        if (input.readNBytes(row.array(), 0, row.capacity()) != row.capacity()) {
            throw new EOFException("Incomplete raster row");
        }
        row.clear();
    }

    public static double sample(ByteBuffer row, RasterMetadata grid, int column, int band) {
        int i = column * grid.bandNames().size() + band;
        return raw(grid) ? Short.toUnsignedInt(row.getShort(i * Short.BYTES)) : row.getDouble(i * Double.BYTES);
    }

    /** Check the final byte offset before an oversized preparation can start its reader. */
    public static int checkedHeaderBytes(RasterMetadata grid, int pixelBytes) {
        int bytes = large(grid) ? 8192 : 2048;
        if ((long) grid.width() * grid.height() > ((1L << 32) - bytes) / pixelBytes) {
            throw new IllegalArgumentException("The raster exceeds the classic TIFF limit. Choose a smaller area or fewer indices.");
        }
        return bytes;
    }

    public static byte[] header(RasterMetadata grid) {
        boolean raw = raw(grid);
        int bands = grid.bandNames().size();
        int fields = (bands == 1 ? 16 : 17) - (grid.noData() == null ? 1 : 0);
        int rows = large(grid) ? Math.min(grid.height(), STRIP_ROWS) : grid.height();
        int strips = Math.ceilDiv(grid.height(), rows);
        int rowBytes = rowBytes(grid);
        var header = buffer(checkedHeaderBytes(grid, pixelBytes(grid)));
        if (grid.srid() == 4326 || grid.width() > MAX_EDGE || grid.height() > MAX_EDGE
                || bands > 7 || !raw && (bands > 5 || grid.noData() == null)
                || grid.bandNames().stream().anyMatch(s -> !s.matches("[A-Za-z0-9_]{1,12}"))) {
            throw new IllegalArgumentException("Expected native scientific bands");
        }
        header.putShort((short) 0x4949).putShort((short) 42).putInt(8).putShort((short) fields);
        var extra = header.duplicate().order(header.order()).position(10 + 12 * fields + 4);
        field(header, TAG_IMAGE_WIDTH, TIFF_LONG, 1, grid.width());
        field(header, TAG_IMAGE_LENGTH, TIFF_LONG, 1, grid.height());
        repeated(header, extra, TAG_BITS_PER_SAMPLE, bands, raw ? 16 : 64);
        field(header, TAG_COMPRESSION, TIFF_SHORT, 1, COMPRESSION_NONE);
        field(header, TAG_PHOTOMETRIC_INTERPRETATION, TIFF_SHORT, 1, PHOTOMETRIC_INTERPRETATION_BLACK_IS_ZERO);
        // Classic TIFF uses unsigned 32-bit offsets. The largest prepared layer is below 4 GiB.
        field(header, TAG_STRIP_OFFSETS, TIFF_LONG, strips, strips == 1 ? header.capacity() : extra.position());
        if (strips > 1) {
            for (int i = 0; i < strips; i++) extra.putInt((int) (header.capacity() + (long) i * rows * rowBytes));
        }
        field(header, TAG_SAMPLES_PER_PIXEL, TIFF_SHORT, 1, bands);
        field(header, TAG_ROWS_PER_STRIP, TIFF_LONG, 1, rows);
        field(header, TAG_STRIP_BYTE_COUNTS, TIFF_LONG, strips, strips == 1 ? grid.height() * rowBytes : extra.position());
        if (strips > 1) {
            for (int i = 0; i < strips; i++) extra.putInt(Math.min(rows, grid.height() - i * rows) * rowBytes);
        }
        field(header, TAG_PLANAR_CONFIGURATION, TIFF_SHORT, 1, PLANAR_CONFIGURATION_CHUNKY);
        if (bands > 1) repeated(header, extra, TAG_EXTRA_SAMPLES, bands - 1, EXTRA_SAMPLES_UNSPECIFIED);
        repeated(header, extra, TAG_SAMPLE_FORMAT, bands,
                raw ? SAMPLE_FORMAT_UNSIGNED_INTEGER : SAMPLE_FORMAT_FLOATING_POINT);
        field(header, TAG_MODEL_PIXEL_SCALE, TIFF_DOUBLE, 3, extra.position());
        extra.putDouble(grid.metres()).putDouble(grid.metres()).putDouble(0);
        field(header, TAG_MODEL_TIE_POINT, TIFF_DOUBLE, 6, extra.position());
        extra.putDouble(0).putDouble(0).putDouble(0).putDouble(grid.west()).putDouble(grid.north()).putDouble(0);
        int[] keys = {1, 1, 0, 3, 1024, 0, 1, 1, 1025, 0, 1, 1, 3072, 0, 1, grid.srid()};
        field(header, TAG_GEO_KEY_DIRECTORY, TIFF_SHORT, keys.length, extra.position());
        for (int key : keys) extra.putShort((short) key);
        var xml = new StringBuilder("<GDALMetadata>");
        for (int i = 0; i < bands; i++) {
            xml.append("<Item name=\"DESCRIPTION\" sample=\"").append(i)
                    .append("\" role=\"description\">").append(grid.bandNames().get(i)).append("</Item>");
        }
        if (grid.dates() != null) {
            var dates = grid.dates();
            xml.append("<Item name=\"BEFORE_DATE\">").append(dates.before()).append("</Item>")
                    .append("<Item name=\"AFTER_DATE\">").append(dates.after()).append("</Item>")
                    .append("<Item name=\"TIME_ROLE\">").append(dates.role()).append("</Item>")
                    .append("<Item name=\"SUBTRACTION\">").append(dates.order()).append("</Item>");
        }
        ascii(header, extra, 42112, xml.append("</GDALMetadata>").toString());
        // A single NoData tag cannot describe mixed DN and QA planes. QA_RADSAT zero is valid.
        if (grid.noData() != null) ascii(header, extra, 42113, grid.noData().toString());
        header.putInt(0);
        return header.array();
    }

    private static ByteBuffer buffer(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void field(ByteBuffer header, int tag, int type, int count, int value) {
        header.putShort((short) tag).putShort((short) type).putInt(count).putInt(value);
    }

    private static void repeated(ByteBuffer header, ByteBuffer extra, int tag, int count, int value) {
        if (count <= 2) {
            field(header, tag, TIFF_SHORT, count, count == 1 ? value : value | value << 16);
        } else {
            field(header, tag, TIFF_SHORT, count, extra.position());
            for (int i = 0; i < count; i++) extra.putShort((short) value);
        }
    }

    private static void ascii(ByteBuffer header, ByteBuffer extra, int tag, String text) {
        byte[] bytes = (text + "\0").getBytes(StandardCharsets.US_ASCII);
        boolean inline = bytes.length <= 4;
        field(header, tag, TIFF_ASCII, bytes.length, inline ? 0 : extra.position());
        if (inline) header.put(header.position() - 4, bytes);
        else extra.put(bytes);
        if (extra.position() % 2 != 0) extra.put((byte) 0);
    }
}
