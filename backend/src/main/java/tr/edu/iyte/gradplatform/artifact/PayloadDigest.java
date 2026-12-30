package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import static tr.edu.iyte.gradplatform.artifact.ArtifactAccessException.Reason.*;

record PayloadDigest(long sizeBytes, String sha256) {
    static final String ALGORITHM = "SHA-256";

    static InputStream verifyBytes(SeekableByteChannel channel, long size, String sha256) throws IOException {
        if (channel.size() != size) {
            throw new ArtifactAccessException(SIZE_MISMATCH);
        }
        var input = Channels.newInputStream(channel);
        long start = System.nanoTime();
        var digest = compute(input);
        if (digest.sizeBytes() != size) {
            throw new ArtifactAccessException(SIZE_MISMATCH);
        }
        if (!digest.sha256().equals(sha256)) {
            throw new ArtifactAccessException(DIGEST_MISMATCH);
        }
        if (size >= 1_048_576) {
            org.slf4j.LoggerFactory.getLogger(PayloadDigest.class).debug("Verified bytes={} micros={}",
                    size, (System.nanoTime() - start) / 1000);
        }
        channel.position(0);
        return input;
    }

    static PayloadDigest compute(InputStream input) throws IOException {
        try {
            var digest = MessageDigest.getInstance(ALGORITHM);
            long size = input.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), digest));
            return new PayloadDigest(size, HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
