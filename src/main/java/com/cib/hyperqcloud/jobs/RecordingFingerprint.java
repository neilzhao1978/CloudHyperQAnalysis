package com.cib.hyperqcloud.jobs;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;

final class RecordingFingerprint {
    private RecordingFingerprint() { }

    static String of(Path xml, Path input) throws IOException {
        Path normalizedXml = xml.toAbsolutePath().normalize();
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var files = Files.walk(input.toAbsolutePath().normalize())) {
                for (var file : files.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> name(normalizedXml, p))).toList()) {
                    String name = name(normalizedXml, file);
                    byte[] encodedName = name.getBytes(StandardCharsets.UTF_8);
                    digest.update(ByteBuffer.allocate(4).putInt(encodedName.length).array());
                    digest.update(encodedName);
                    digest.update(ByteBuffer.allocate(8).putLong(Files.size(file)).array());
                    try (var stream = new DigestInputStream(Files.newInputStream(file), digest)) {
                        stream.transferTo(java.io.OutputStream.nullOutputStream());
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private static String name(Path xml, Path file) {
        String relative = xml.getParent().relativize(file).toString().replace('\\', '/');
        return file.equals(xml) ? relative.replaceFirst("(?i)\\.xml$", ".xml") : relative;
    }
}
