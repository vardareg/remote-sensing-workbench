package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;
import static tr.edu.iyte.gradplatform.artifact.UnsupportedProduct.require;

/** Flat uncompressed EarthExplorer deliveries. Never resolve a member name against the filesystem. */
final class SafeTar implements AutoCloseable {
    private static final String INVALID = "INVALID_TAR";
    private static final int BLOCK = 512;
    private final FileChannel channel;
    private final Map<String, Member> members = new LinkedHashMap<>();

    record Member(long offset, long bytes) {}

    private SafeTar(FileChannel channel) {
        this.channel = channel;
    }

    static SafeTar open(Path file, ProductLimits limits) throws IOException {
        var tar = new SafeTar(FileChannel.open(file, READ, NOFOLLOW_LINKS));
        try {
            tar.index(limits);
            return tar;
        } catch (IOException | RuntimeException invalid) {
            tar.close();
            throw invalid;
        }
    }

    Map<String, Member> members() {
        return Map.copyOf(members);
    }

    private void index(ProductLimits limits) throws IOException {
        long length = channel.size(), total = 0;
        require(length <= limits.maxBytes() && length % BLOCK == 0, INVALID);
        boolean extended = false;
        while (channel.position() + 2 * BLOCK <= length) {
            var header = read(BLOCK);
            if (zero(header, 0, BLOCK)) {
                require(!members.isEmpty() && !extended, INVALID);
                while (channel.position() < length) {
                    int size = (int) Math.min(65536, length - channel.position());
                    require(zero(read(size), 0, size), INVALID);
                }
                return;
            }
            long checksum = 0;
            for (int i = 0; i < BLOCK; i++) {
                checksum += i >= 148 && i < 156 ? 32 : Byte.toUnsignedInt(header[i]);
            }
            require(checksum == octal(header, 148, 8) && ascii(header, 257, 8).equals("ustar\00000"), INVALID);
            require(zero(header, 157, 257) && zero(header, 345, BLOCK), "UNSAFE_MEMBER");
            int end = 0;
            while (end < 100 && header[end] != 0) end++;
            require(zero(header, end, 100), "UNSAFE_MEMBER");
            String name = ascii(header, 0, end);
            long size = octal(header, 124, 12);
            long offset = channel.position();
            int padding = (int) ((BLOCK - size % BLOCK) % BLOCK);
            require(size > 0 && size + padding <= length - offset - 2 * BLOCK, INVALID);
            if (header[156] == 'x') {
                // Original bundles have a per-file fractional mtime. No path, size or link override.
                require(!extended && name.equals("././@PaxHeader") && size <= 128, "UNSAFE_MEMBER");
                String pax = ascii(read((int) size), 0, (int) size);
                require(pax.matches(size + " mtime=[0-9]+(\\.[0-9]+)?\n"), "UNSAFE_MEMBER");
                extended = true;
            } else {
                require((header[156] == '0' || header[156] == 0)
                        && name.matches("[A-Za-z0-9_]+\\.[A-Za-z0-9]+")
                        && !members.containsKey(name), "UNSAFE_MEMBER");
                total += size;
                require(size <= (256L << 20) && total <= limits.expandedBytes()
                        && members.size() < limits.members(), "TAR_LIMIT");
                members.put(name, new Member(offset, size));
                extended = false;
                channel.position(offset + size);
            }
            require(zero(read(padding), 0, padding), INVALID);
        }
        throw new UnsupportedProduct(INVALID);
    }

    private static boolean zero(byte[] b, int start, int end) {
        for (int i = start; i < end; i++) if (b[i] != 0) return false;
        return true;
    }

    private static long octal(byte[] header, int offset, int length) {
        String field = ascii(header, offset, length);
        require(field.matches("[0-7]+[\\x00 ]{1,2}"), INVALID);
        return Long.parseLong(field.trim(), 8);
    }

    private static String ascii(byte[] b, int start, int length) {
        return new String(b, start, length, StandardCharsets.US_ASCII);
    }

    private byte[] read(int size) throws IOException {
        var buffer = ByteBuffer.allocate(size);
        fill(buffer);
        return buffer.array();
    }

    private void fill(ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Interrupted archive read");
            require(channel.read(buffer) > 0, INVALID);
        }
    }

    byte[] metadata(String name) throws IOException {
        var member = members.get(name);
        require(member != null && member.bytes <= 512 * 1024, "INVALID_METADATA");
        channel.position(member.offset);
        return read((int) member.bytes);
    }

    void copy(String name, String sha512, OutputStream output) throws IOException {
        var member = members.get(name);
        require(member != null, "MISSING_BAND");
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-512");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        channel.position(member.offset);
        var buffer = ByteBuffer.allocate(65536);
        for (long left = member.bytes; left > 0; left -= buffer.limit()) {
            buffer.clear().limit((int) Math.min(left, buffer.capacity()));
            fill(buffer);
            digest.update(buffer.array(), 0, buffer.limit());
            output.write(buffer.array(), 0, buffer.limit());
        }
        require(HexFormat.of().formatHex(digest.digest()).equals(sha512), "INVALID_CHECKSUM");
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
