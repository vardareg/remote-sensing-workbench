package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Preverified SAFE members for a window read. This does not discover products or accept arbitrary ZIPs. */
record Jp2Selection(List<Member> members) {
    static final List<String> ROLES = List.of("B04", "B08", "SCL");

    static final List<String> WITH_GREEN = List.of("B04", "B08", "SCL", "B03");

    private static final List<String> SHORTWAVE = List.of("B8A", "B11", "B12", "SCL");

    static int spacing(String role) {
        return SHORTWAVE.contains(role) ? 20 : 10;
    }

    record Member(String role, String entry, long bytes, String sha3, RasterGrid nativeGrid) {
        Member {
            int metres = spacing(role);
            if (!WITH_GREEN.contains(role) && !SHORTWAVE.contains(role) || nativeGrid.spacing() != metres || bytes < 1 || bytes > (256L << 20)
                    || !sha3.matches("[0-9a-f]{64}")
                    || !entry.matches("[A-Z0-9_]+\\.SAFE/GRANULE/[A-Z0-9_]+/IMG_DATA/R" + metres
                            + "m/[A-Z0-9_]+_" + role + "_" + metres + "m\\.jp2")) {
                throw new IllegalArgumentException("Invalid JP2 member binding");
            }
        }

        String file() {
            return role + ".jp2";
        }

        private String granule() {
            return entry.substring(0, entry.indexOf("/IMG_DATA/"));
        }
    }

    Jp2Selection {
        members = List.copyOf(members);
        var roles = members.stream().map(Member::role).toList();
        if (!(roles.equals(ROLES) || roles.equals(WITH_GREEN) || roles.equals(SHORTWAVE)
                || roles.equals(List.of("B8A", "B11", "SCL")) || roles.equals(List.of("B8A", "B12", "SCL")))
                || members.stream().map(Member::granule).distinct().count() != 1) {
            throw new IllegalArgumentException("Expected optical bands and SCL from one granule");
        }
    }

    long requiredBytes(RasterGrid target) {
        if (target.spacing() != 10) {
            throw new IllegalArgumentException("Expected a 10 m target");
        }
        for (var member : members) {
            member.nativeGrid().windowFor(target);
        }
        // Three inputs, stacked planes, tiled TIFF, lossless readback, headers and headroom.
        long sources = members.stream().mapToLong(Member::bytes).sum();
        return Math.addExact(sources + (16L << 20), target.cells() * 32);
    }

    void materialize(ZipFile zip, Path directory) throws IOException {
        materialize(zip, directory, 128);
    }

    void materialize(ZipFile zip, Path directory, int maxMembers) throws IOException {
        if (zip.size() > maxMembers) {
            throw new IOException("Outside the verified ZIP layout");
        }
        var names = new HashSet<String>();
        var entries = zip.entries();
        while (entries.hasMoreElements()) {
            if (!names.add(entries.nextElement().getName())) {
                throw new IOException("Duplicate ZIP member");
            }
        }
        var buffer = new byte[64 * 1024];
        for (Member member : members) {
            ZipEntry entry = zip.getEntry(member.entry());
            if (entry == null || entry.getMethod() != ZipEntry.STORED || entry.getSize() != member.bytes()
                    || entry.getCompressedSize() != member.bytes()) {
                throw new IOException("Missing or invalid JP2 member");
            }
            // The verified member name is a lookup key only. Only a fixed role determines a scratch filename.
            var digest = sha3();
            long size = 0;
            try (var input = zip.getInputStream(entry);
                 var output = Files.newOutputStream(directory.resolve(member.file()), CREATE_NEW)) {
                for (int n; (n = input.read(buffer)) != -1;) {
                    size += n;
                    if (size > member.bytes() || Thread.currentThread().isInterrupted()) {
                        throw new IOException("JP2 staging interrupted or oversized");
                    }
                    digest.update(buffer, 0, n);
                    output.write(buffer, 0, n);
                }
            }
            if (size != member.bytes() || !HexFormat.of().formatHex(digest.digest()).equals(member.sha3())) {
                throw new IOException("JP2 digest mismatch");
            }
        }
    }

    private static MessageDigest sha3() {
        try {
            return MessageDigest.getInstance("SHA3-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
