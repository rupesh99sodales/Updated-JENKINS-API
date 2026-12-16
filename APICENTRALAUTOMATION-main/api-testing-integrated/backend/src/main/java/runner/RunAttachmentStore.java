package runner;

import model.ApiTestCase;
import model.TestRunContext;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Browser-authorized, run-private attachments. Excel paths are references, never
 * permission to read a user's PC or an arbitrary server file.
 */
public final class RunAttachmentStore {
    private static final Pattern FIELD_FILE = Pattern.compile("^([A-Za-z_][A-Za-z0-9_.-]*)\\s*[:=]\\s*@(.+)$", Pattern.DOTALL);
    private static final Pattern FORM_FIELD = Pattern.compile("^([A-Za-z_][A-Za-z0-9_.-]*)\\s*[:=]\\s*(.*)$", Pattern.DOTALL);
    public static final int MAX_FILES = 100;
    private RunAttachmentStore() { }

    public static List<String> requiredFiles(List<ApiTestCase> cases) {
        LinkedHashSet<String> found = new LinkedHashSet<>();
        for (ApiTestCase tc : cases) {
            if ("yes".equalsIgnoreCase(tc.skip)) continue;
            String type = tc.bodyType == null ? "" : tc.bodyType.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            boolean multipart = Set.of("FORM_DATA", "FORMDATA", "MULTIPART", "MULTIPART_FORM_DATA").contains(type);
            if ("GET".equalsIgnoreCase(tc.method) || (!multipart
                    && !type.equals("BINARY") && !type.equals("FILE"))) continue;
            for (String record : split(tc.filePath)) {
                String value = record.trim();
                if (value.isBlank() || value.equalsIgnoreCase("NA")) continue;
                Matcher spec = FIELD_FILE.matcher(value);
                found.add(key(spec.matches() ? spec.group(2) : value));
            }
            if (multipart) {
                for (String record : split(tc.formData)) {
                    Matcher field = FORM_FIELD.matcher(record.trim());
                    if (field.matches() && field.group(2).trim().startsWith("@")) {
                        found.add(key(field.group(2).trim().substring(1)));
                    }
                }
            }
        }
        if (found.size() > MAX_FILES) throw new IllegalArgumentException("Workbook references more than " + MAX_FILES + " attachment files");
        return List.copyOf(found);
    }

    private static List<String> split(String value) {
        if (value == null || value.isBlank() || "NA".equalsIgnoreCase(value.trim())) return List.of();
        return Arrays.asList(value.split("\\r?\\n|;(?=\\s*[A-Za-z_][A-Za-z0-9_.-]*\\s*[:=])"));
    }

    /** Convert old desktop absolute paths to basenames; keep safe relative subfolders. */
    public static String key(String input) {
        String value = input == null ? "" : input.trim();
        if (value.startsWith("@")) value = value.substring(1).trim();
        if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) value = value.substring(1, value.length() - 1).trim();
        value = value.replace('\\', '/');
        if (value.isBlank() || value.equalsIgnoreCase("NA") || value.indexOf('\0') != -1)
            throw new IllegalArgumentException("Missing/invalid attachment reference in Excel");
        // Absolute paths on somebody's desktop are NEVER read by the backend.
        // They are interpreted as an unambiguous filename in the selected local folder.
        if (value.matches("(?i)^[a-z]:/.*") || value.startsWith("//") || value.startsWith("/")) {
            value = value.substring(value.lastIndexOf('/') + 1);
        }
        String[] segments = value.split("/", -1);
        for (String seg : segments) {
            if (seg.isBlank() || seg.equals(".") || seg.equals("..") || seg.contains(":"))
                throw new IllegalArgumentException("Unsafe attachment path in Excel: " + input);
        }
        if (value.length() > 512) throw new IllegalArgumentException("Attachment reference too long");
        return String.join("/", segments);
    }

    public static Path resolve(TestRunContext context, String originalReference) throws IOException {
        String relative = key(originalReference);
        Path root = Path.of(context.runDir, "attachments").toAbsolutePath().normalize();
        Path target = root.resolve(relative).normalize();
        if (!target.startsWith(root) || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                || !Files.isReadable(target)) {
            throw new IOException("Local attachment '" + relative + "' was not uploaded with this Excel run. Select its containing folder.");
        }
        if (!target.toRealPath().startsWith(root.toRealPath())) throw new IOException("Unsafe uploaded attachment reference: " + relative);
        return target;
    }

    public static void stage(TestRunContext context, List<String> expected,
                             List<MultipartFile> uploads, List<String> keys) throws IOException {
        List<MultipartFile> files = uploads == null ? List.of() : uploads;
        List<String> names = keys == null ? List.of() : keys;
        if (files.size() != names.size()) throw new IllegalArgumentException("Each uploaded attachment must have an attachmentKeys entry");
        if (files.size() > MAX_FILES) throw new IllegalArgumentException("Too many attachment files");
        Set<String> allowed = new HashSet<>(expected);
        Set<String> provided = new HashSet<>();
        Path root = Path.of(context.runDir, "attachments").toAbsolutePath().normalize();
        Files.createDirectories(root);
        for (int i = 0; i < files.size(); i++) {
            MultipartFile upload = files.get(i);
            String rawName = names.get(i);
            String normalized = key(rawName);
            if (!rawName.replace('\\', '/').equals(normalized) || !allowed.contains(normalized))
                throw new IllegalArgumentException("Unexpected attachment key: " + rawName);
            if (!provided.add(normalized)) throw new IllegalArgumentException("Duplicate attachment: " + normalized);
            if (upload == null || upload.isEmpty()) throw new IllegalArgumentException("Selected attachment is empty: " + normalized);
            String providedFilename = upload.getOriginalFilename();
            String expectedFilename = normalized.substring(normalized.lastIndexOf('/') + 1);
            if (providedFilename == null || !providedFilename.replace('\\', '/').substring(providedFilename.replace('\\', '/').lastIndexOf('/') + 1)
                    .equalsIgnoreCase(expectedFilename)) throw new IllegalArgumentException("Attachment filename/key mismatch: " + normalized);
            Path dest = root.resolve(normalized).normalize();
            if (!dest.startsWith(root)) throw new IllegalArgumentException("Attachment path escapes private run folder");
            Files.createDirectories(dest.getParent());
            try (var input = upload.getInputStream()) { Files.copy(input, dest, StandardCopyOption.REPLACE_EXISTING); }
        }
        if (!provided.equals(allowed)) {
            Set<String> missing = new LinkedHashSet<>(allowed);
            missing.removeAll(provided);
            throw new IllegalArgumentException("Files referenced by Excel were not provided: " + String.join(", ", missing));
        }
    }

    public static void deleteStaged(TestRunContext context) {
        Path root = Path.of(context.runDir, "attachments");
        if (!Files.exists(root)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }
}
