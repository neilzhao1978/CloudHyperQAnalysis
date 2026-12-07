package com.cib.hyperqcloud.jobs;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class ExamMetadataParser {
    private static final Pattern FILE_NAME = Pattern.compile(
            "^([\\p{L}][\\p{L}\\p{M} '·]{0,200})-([0-9]{8})-([0-9]{6})-(?:(0|[1-9][0-9]{0,2})岁-(男|女)|(男|女)-(0|[1-9][0-9]{0,2})岁)\\.(xml|pdf)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final DateTimeFormatter EXAM_TIME = DateTimeFormatter.ofPattern("uuuuMMddHHmmss")
            .withResolverStyle(ResolverStyle.STRICT);

    public ExamMetadata parse(Path xml) {
        return parse(xml.getFileName().toString(), "xml");
    }

    public ExamMetadata parsePdf(Path pdf) {
        return parsePdf(pdf.getFileName().toString());
    }

    public ExamMetadata parsePdf(String fileName) {
        return parse(fileName, "pdf");
    }

    private ExamMetadata parse(String fileName, String extension) {
        var match = FILE_NAME.matcher(fileName);
        if (!match.matches() || !match.group(8).equalsIgnoreCase(extension)
                || !match.group(1).equals(match.group(1).trim())) throw invalid(extension);
        int age = Integer.parseInt(match.group(4) != null ? match.group(4) : match.group(7));
        String gender = match.group(5) != null ? match.group(5) : match.group(6);
        if (age > 130) throw invalid(extension);
        try {
            LocalDateTime examTime = LocalDateTime.parse(match.group(2) + match.group(3), EXAM_TIME);
            return new ExamMetadata(null, match.group(1), null,
                    gender.equals("男") ? "M" : "F", examTime, age,
                    fileName.substring(0, fileName.length() - 4));
        } catch (DateTimeParseException e) {
            throw invalid(extension);
        }
    }

    private InvalidPackageException invalid(String extension) {
        return new InvalidPackageException(
                "Name the " + extension.toUpperCase(java.util.Locale.ROOT)
                        + " patientName-yyyyMMdd-HHmmss-age岁-gender." + extension
                        + " or patientName-yyyyMMdd-HHmmss-gender-age岁." + extension + ", using 男 or 女.");
    }

    public record ExamMetadata(String patientId, String patientName, LocalDate birthDate, String sex,
                               LocalDateTime examTime, Integer ageYears, String recordingStem) { }
}
