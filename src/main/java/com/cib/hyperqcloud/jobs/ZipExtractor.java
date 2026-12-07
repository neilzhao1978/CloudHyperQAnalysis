package com.cib.hyperqcloud.jobs;

import com.cib.hyperqcloud.AppProperties;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Locale;
import java.util.zip.ZipFile;
import java.util.zip.ZipException;
import org.springframework.stereotype.Component;

@Component
public class ZipExtractor {
    private final AppProperties properties;
    public ZipExtractor(AppProperties properties) { this.properties = properties; }

    public Path extract(Path archive, Path directory) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Files.createDirectories(root);
        long total = 0;
        int count = 0;
        var names = new HashSet<String>();
        try (ZipFile zip = openZip(archive)) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                if (++count > properties.maxZipEntries()) throw invalid("The ZIP contains too many entries.");
                String name = entry.getName().replace('\\', '/');
                if (name.startsWith("/") || name.contains(":") || name.indexOf('\0') >= 0) throw invalid("Unsafe ZIP entry path.");
                for (String part : name.split("/")) {
                    if (part.equals("..") || part.endsWith(".") || part.endsWith(" ")
                            || part.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?")) throw invalid("Unsafe ZIP entry path.");
                }
                Path target = root.resolve(name).normalize();
                if (!target.startsWith(root) || target.equals(root)) throw invalid("Unsafe ZIP entry path.");
                if (!names.add(target.toString().toLowerCase(Locale.ROOT))) throw invalid("Duplicate ZIP entry.");
                if (entry.isDirectory()) { Files.createDirectories(target); continue; }
                String lower = name.toLowerCase(Locale.ROOT);
                if (!lower.endsWith(".xml") && !lower.endsWith(".ful")) throw invalid("Packages may contain only recording XML and FUL files.");
                if (lower.endsWith("_vis.xml")) throw invalid("Upload raw recordings, without generated result files.");
                if (entry.getSize() > properties.maxExpandedBytes()) throw invalid("Expanded ZIP exceeds the size limit.");
                Files.createDirectories(target.getParent());
                try (var input = zip.getInputStream(entry); var output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        total += read;
                        if (total > properties.maxExpandedBytes()) throw invalid("Expanded ZIP exceeds the size limit.");
                        output.write(buffer, 0, read);
                    }
                }
            }
        } catch (ZipException | IllegalArgumentException e) {
            throw invalid("Invalid or unsupported ZIP archive.");
        }
        try (var files = Files.walk(root)) {
            var xml = files.filter(Files::isRegularFile).filter(p -> p.toString().toLowerCase(Locale.ROOT).endsWith(".xml")).toList();
            if (xml.size() != 1) throw invalid("Each ZIP must contain exactly one recording XML and its associated FUL file, if required.");
            return xml.getFirst();
        }
    }

    private ZipFile openZip(Path archive) throws IOException {
        try { return new ZipFile(archive.toFile(), StandardCharsets.UTF_8); }
        catch (ZipException | IllegalArgumentException e) {
            // Existing uploads also use Chinese Windows ZIP entry names.
            return new ZipFile(archive.toFile(), Charset.forName("GB18030"));
        }
    }
    private InvalidPackageException invalid(String message) { return new InvalidPackageException(message); }
}
