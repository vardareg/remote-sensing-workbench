package tr.edu.iyte.gradplatform.plugin.ingestion;

import java.awt.image.DataBuffer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import javax.imageio.ImageIO;
import javax.imageio.plugins.tiff.TIFFDirectory;
import javax.imageio.plugins.tiff.TIFFImageReadParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;

import tr.edu.iyte.gradplatform.model.RasterMetadata;

import static javax.imageio.plugins.tiff.BaselineTIFFTagSet.*;
import static javax.imageio.plugins.tiff.GeoTIFFTagSet.*;

final class GeoTiffReader {
    static final int MAX_BYTES = 1024 * 1024;
    private static final int GDAL_METADATA = 42112;
    private static final int GDAL_NODATA = 42113;

    private GeoTiffReader() {}

    static RasterMetadata inspect(byte[] bytes) throws InvalidGeoTiffException {
        var reader = ImageIO.getImageReadersByFormatName("TIFF").next();
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            require(bytes.length <= MAX_BYTES);
            var occupied = checkDirectory(bytes);
            reader.setInput(stream);
            var params = (TIFFImageReadParam) reader.getDefaultReadParam();
            params.setReadUnknownTags(true);
            // Inspect dimensions and strip lengths before allocating the decoded raster.
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            require(width > 0 && height > 0 && (long) width * height <= bytes.length / 2);
            var tags = TIFFDirectory.createFromMetadata(reader.getImageMetadata(0));
            int bands = tags.getTIFFField(TAG_SAMPLES_PER_PIXEL).getAsInt(0);
            require(bands >= 2 && bands <= 16 && (long) width * height * bands * 2 <= bytes.length);
            require(!tags.containsTIFFField(TAG_ORIENTATION)
                    || tags.getTIFFField(TAG_ORIENTATION).getAsInt(0) == ORIENTATION_ROW_0_TOP_COLUMN_0_LEFT);
            // ImageIO may expand narrower samples to 16 bits in the decoded buffer.
            var depths = tags.getTIFFField(TAG_BITS_PER_SAMPLE).getAsInts();
            require(depths.length == bands && Arrays.stream(depths).allMatch(bits -> bits == 16));
            if (tags.containsTIFFField(TAG_SAMPLE_FORMAT)) {
                var formats = tags.getTIFFField(TAG_SAMPLE_FORMAT).getAsInts();
                require(formats.length == bands && Arrays.stream(formats).allMatch(f -> f == SAMPLE_FORMAT_UNSIGNED_INTEGER));
            }
            require(tags.getTIFFField(TAG_COMPRESSION).getAsInt(0) == COMPRESSION_NONE);
            require(!tags.containsTIFFField(TAG_TILE_OFFSETS));
            require(!tags.containsTIFFField(TAG_PLANAR_CONFIGURATION)
                    || tags.getTIFFField(TAG_PLANAR_CONFIGURATION).getAsInt(0) == PLANAR_CONFIGURATION_CHUNKY);
            checkStrips(tags, width, height, bands, bytes.length, occupied);
            // The dimension probe caches only standard tags. Re-read with GDAL tags enabled.
            stream.seek(0);
            reader.setInput(stream);
            var image = reader.readAll(0, params);
            var samples = image.getRenderedImage().getSampleModel();
            require(samples.getNumBands() == bands && samples.getDataType() == DataBuffer.TYPE_USHORT);
            require(Arrays.stream(samples.getSampleSize()).allMatch(n -> n == 16));
            return metadata(TIFFDirectory.createFromMetadata(image.getMetadata()), width, height, bands);
        } catch (IOException | RuntimeException | XMLStreamException invalid) {
            throw new InvalidGeoTiffException();
        } finally {
            reader.dispose();
        }
    }

    // Only one classic TIFF image is accepted. Do not follow a chain of untrusted IFD offsets.
    private static BitSet checkDirectory(byte[] bytes) throws InvalidGeoTiffException {
        var buffer = ByteBuffer.wrap(bytes);
        int order = buffer.getShort();
        require(order == 0x4949 || order == 0x4d4d);
        buffer.order(order == 0x4949 ? ByteOrder.LITTLE_ENDIAN : ByteOrder.BIG_ENDIAN);
        require(buffer.getShort() == 42);
        int offset = buffer.getInt();
        require(offset >= 8 && offset <= bytes.length - 6);
        int count = Short.toUnsignedInt(buffer.getShort(offset));
        int end = offset + 2 + count * 12;
        require(end <= bytes.length - 4 && buffer.getInt(end) == 0);
        var occupied = new BitSet(bytes.length);
        occupied.set(0, 8);
        occupied.set(offset, end + 4);
        var seen = new BitSet();
        // Bound tag allocations before ImageIO parses the directory.
        long total = 0;
        for (int entry = offset + 2; entry < end; entry += 12) {
            int tag = Short.toUnsignedInt(buffer.getShort(entry));
            // This single-directory profile does not follow nested SubIFD, Exif or GPS pointers.
            require(tag != 330 && tag != 34665 && tag != 34853 && tag != 40965);
            require(!seen.get(tag));
            seen.set(tag);
            int type = Short.toUnsignedInt(buffer.getShort(entry + 2));
            int unit = switch (type) {
                case 1, 2, 6, 7 -> 1;
                case 3, 8 -> 2;
                case 4, 9, 11 -> 4;
                case 5, 10, 12 -> 8;
                default -> throw new InvalidGeoTiffException();
            };
            long size = Integer.toUnsignedLong(buffer.getInt(entry + 4)) * unit;
            total += size;
            require(total <= bytes.length);
            if (size > 4) {
                long start = Integer.toUnsignedLong(buffer.getInt(entry + 8));
                require(start + size <= bytes.length);
                occupied.set((int) start, (int) (start + size));
            }
        }
        return occupied;
    }

    private static void checkStrips(TIFFDirectory tags, int width, int height, int bands,
                                    int length, BitSet occupied) throws InvalidGeoTiffException {
        var offsets = tags.getTIFFField(TAG_STRIP_OFFSETS);
        var sizes = tags.getTIFFField(TAG_STRIP_BYTE_COUNTS);
        long rows = tags.getTIFFField(TAG_ROWS_PER_STRIP).getAsLong(0);
        require(rows > 0 && offsets.getCount() == Math.ceilDiv(height, rows)
                && sizes.getCount() == offsets.getCount());
        for (int i = 0; i < offsets.getCount(); i++) {
            long size = Math.min(rows, height - i * rows) * width * bands * 2;
            long start = offsets.getAsLong(i);
            require(sizes.getAsLong(i) == size && start >= 0 && start <= length - size);
            int end = (int) (start + size);
            require(occupied.previousSetBit(end - 1) < start);
            occupied.set((int) start, end);
        }
    }

    private static RasterMetadata metadata(TIFFDirectory tags, int width, int height, int bands)
            throws IOException, XMLStreamException {
        var keys = tags.getTIFFField(TAG_GEO_KEY_DIRECTORY).getAsInts();
        require(keys[0] == 1 && keys[3] * 4 + 4 <= keys.length);
        var seen = new BitSet();
        for (int i = 4; i < 4 + 4 * keys[3]; i += 4) {
            int id = keys[i];
            require(!seen.get(id));
            seen.set(id);
        }
        // Explicit angular units must agree with the degree-based PostGIS envelope.
        require(!seen.get(2054) || key(keys, 2054) == 9102);
        require(!seen.get(3072));
        require(key(keys, 1024) == 2 && key(keys, 1025) == 1 && key(keys, 2048) == 4326);
        require(!tags.containsTIFFField(TAG_MODEL_TRANSFORMATION));
        var origin = tags.getTIFFField(TAG_MODEL_TIE_POINT).getAsDoubles();
        var scale = tags.getTIFFField(TAG_MODEL_PIXEL_SCALE).getAsDoubles();
        require(origin.length == 6 && origin[0] == 0 && origin[1] == 0 && scale.length == 3);
        Double noData = tags.containsTIFFField(GDAL_NODATA)
                ? Double.valueOf(tags.getTIFFField(GDAL_NODATA).getAsString(0)) : null;
        require(noData == null || (noData >= 0 && noData <= 65535 && noData == Math.rint(noData)));
        require(tags.containsTIFFField(GDAL_METADATA));
        var names = bandNames(tags.getTIFFField(GDAL_METADATA).getAsString(0), bands);
        return RasterMetadata.northUp(4326, width, height, names, noData, origin[3], origin[4], scale[0], scale[1]);
    }

    private static int key(int[] keys, int id) throws InvalidGeoTiffException {
        for (int i = 4; i < 4 + 4 * keys[3]; i += 4) {
            if (keys[i] == id) {
                require(keys[i + 1] == 0 && keys[i + 2] == 1);
                return keys[i + 3];
            }
        }
        throw new InvalidGeoTiffException();
    }

    private static List<String> bandNames(String xml, int count) throws XMLStreamException, InvalidGeoTiffException {
        var factory = XMLInputFactory.newDefaultFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        var reader = factory.createXMLStreamReader(new StringReader(xml));
        String[] names = new String[count];
        try {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT && reader.getLocalName().equals("Item")
                        && "description".equals(reader.getAttributeValue(null, "role"))) {
                    int index = Integer.parseInt(reader.getAttributeValue(null, "sample"));
                    require(index >= 0 && index < count && names[index] == null);
                    names[index] = reader.getElementText().strip();
                    require(!names[index].isEmpty());
                }
            }
            require(Arrays.stream(names).noneMatch(Objects::isNull));
            return List.of(names);
        } finally {
            reader.close();
        }
    }

    private static void require(boolean valid) throws InvalidGeoTiffException {
        if (!valid) {
            throw new InvalidGeoTiffException();
        }
    }
}
