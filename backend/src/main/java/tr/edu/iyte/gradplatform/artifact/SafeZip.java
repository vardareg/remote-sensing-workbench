package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.zip.ZipFile;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;
import static tr.edu.iyte.gradplatform.artifact.UnsupportedProduct.require;

/**
 * Narrow delivery profile: single volume, stored members, optional signed size descriptors.
 * Check both directories before ZipFile allocates its index. Nothing is extracted by entry name.
 */
final class SafeZip {
    private static final String INVALID = "INVALID_ZIP";

    static ZipFile open(Path file, ProductLimits limits) throws IOException {
        try (var channel = FileChannel.open(file, READ, NOFOLLOW_LINKS)) {
            check(channel, limits);
        }
        return new ZipFile(file.toFile());
    }

    private static void check(FileChannel channel, ProductLimits limits) throws IOException {
        long end = channel.size() - 22;
        require(end >= 0 && end + 22 <= limits.maxBytes(), INVALID);
        var footer = read(channel, end, 22);
        int count = u16(footer, 10);
        long start = u32(footer, 16);
        require(footer.getInt(0) == 0x06054b50 && footer.getInt(4) == 0 && u16(footer, 20) == 0
                && count == u16(footer, 8) && count > 0 && start + u32(footer, 12) == end, INVALID);
        require(count <= limits.members() && end - start <= count * (46L + 384), "ZIP_LIMIT");
        long central = start;
        long local = 0;
        long total = 0;
        var names = new HashSet<String>();
        for (int i = 0; i < count; i++) {
            var entry = read(channel, central, 46);
            int len = u16(entry, 28);
            int flags = u16(entry, 8);
            long size = u32(entry, 24);
            require(entry.getInt(0) == 0x02014b50 && len > 0 && len <= 384 && entry.getInt(30) == 0
                    && u16(entry, 34) == 0 && u32(entry, 42) == local, INVALID);
            total += size;
            require(total <= limits.expandedBytes(), "ZIP_LIMIT");
            int mode = u16(entry, 40) & 0xf000;
            require((mode == 0 || mode == 0x8000) && (u16(entry, 38) & 0x418) == 0
                    && (flags & ~0x808) == 0 && u16(entry, 10) == 0 && size == u32(entry, 20), "UNSAFE_MEMBER");
            var bytes = read(channel, central + 46, len);
            var name = new String(bytes.array(), StandardCharsets.US_ASCII);
            require(name.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)+")
                    && !name.contains("..") && names.add(name.toLowerCase(Locale.ROOT)), "UNSAFE_MEMBER");
            var header = read(channel, local, 30);
            require(header.getInt(0) == 0x04034b50 && u16(header, 6) == flags && u16(header, 8) == 0
                    && u16(header, 26) == len && u16(header, 28) == 0
                    && bytes.equals(read(channel, local + 30, len)), INVALID);
            local += 30 + len + size;
            if ((flags & 8) != 0) {
                var descriptor = read(channel, local, 16);
                require(descriptor.getInt(0) == 0x08074b50 && descriptor.getInt(4) == entry.getInt(16)
                        && u32(descriptor, 8) == size && u32(descriptor, 12) == size
                        && header.getLong(14) == 0 && header.getInt(22) == 0, INVALID);
                local += 16;
            } else {
                require(header.getInt(14) == entry.getInt(16) && u32(header, 18) == size
                        && u32(header, 22) == size, INVALID);
            }
            central += 46 + len;
        }
        require(local == start && central == end, INVALID);
    }

    private static int u16(ByteBuffer buffer, int offset) {
        return Short.toUnsignedInt(buffer.getShort(offset));
    }

    private static long u32(ByteBuffer buffer, int offset) {
        return Integer.toUnsignedLong(buffer.getInt(offset));
    }

    private static ByteBuffer read(FileChannel file, long offset, int length) throws IOException {
        var data = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        while (data.hasRemaining()) {
            require(file.read(data, offset + data.position()) > 0, INVALID);
        }
        return data.flip();
    }
}
