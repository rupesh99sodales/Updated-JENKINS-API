package runner;

import com.aventstack.extentreports.ExtentReports;
import com.aventstack.extentreports.ExtentTest;
import com.aventstack.extentreports.reporter.ExtentSparkReporter;
import com.opencsv.CSVWriter;
import model.ApiTestCase;
import model.AuthContext;
import model.TestRunContext;

import java.io.*;
import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.net.URLEncoder;
import java.util.concurrent.CancellationException;
import org.sodales.HttpUriUtil;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.UUID;
import org.sodales.ReportPortalManager;
import org.sodales.GlobalVariableHandler;
import org.sodales.OAuth2Client;

public class ApiTestRunner {

    private static final Map<String, ExtentReports> extentMap = new ConcurrentHashMap<>();
    // Java HttpClient is thread-safe. Reuse the pool across parallel executions.
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30)).build();

    public static boolean run(ApiTestCase test,
            TestRunContext context,
            GlobalVariableHandler variableHandler,
            AuthContext authContext,
            ReportPortalManager reportPortal) {
        boolean itemStarted = false;
        boolean itemFinished = false;
        CURRENT_UPLOADED_FILES.remove();
        try {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("Run cancelled");
            validateTestCase(test);
            // Resolve the POST-produced ID before URI validation. Use the exact resolved URL
            // for the report so an incorrect global variable is easy to diagnose.
            String resolvedUrl = variableHandler.globalvariableUrlReplacer(safeValue(test.url));
            URI uri = HttpUriUtil.fromSpreadsheet(resolvedUrl);
            if (resolvedUrl.contains("[[") || resolvedUrl.contains("${") || resolvedUrl.contains("{{"))
                throw new IllegalArgumentException("Unresolved placeholder in request URL: " + resolvedUrl);

            if (reportPortal != null) {
                reportPortal.startTestItem(test.testName);
                itemStarted = true;
            }
            String method = safeValue(test.method).trim().toUpperCase(Locale.ROOT);
            String bodyType = normalizeBodyType(test.bodyType);
            HttpRequest.BodyPublisher publisher = "GET".equals(method) ? HttpRequest.BodyPublishers.noBody()
                    : buildBodyPublisher(test, context, variableHandler);
            String multipartBoundary = "FORM_DATA".equals(bodyType) && !"GET".equals(method)
                    ? CURRENT_MULTIPART_BOUNDARY.get() : null;
            CURRENT_MULTIPART_BOUNDARY.remove();
            List<Path> uploadedFiles = CURRENT_UPLOADED_FILES.get() == null
                    ? List.of() : List.copyOf(CURRENT_UPLOADED_FILES.get());
            CURRENT_UPLOADED_FILES.remove();
            List<Path> matchingSource = "GET".equals(method) ? findLinkedSource(context, test.url) : null;

            String authType = safeValue(authContext.authenticationType);
            Map<String, String> excelHeaders = parseExcelHeaders(test.headers, variableHandler);
            boolean explicitAuthorization = excelHeaders.keySet().stream()
                    .anyMatch(key -> "authorization".equalsIgnoreCase(key));
            boolean oauth = !explicitAuthorization &&
                    ("OAUTH".equalsIgnoreCase(authType) || "OAUTH2".equalsIgnoreCase(authType));
            if (oauth && OAuth2Client.freshTokenPerApi()) {
                // Optional, for systems requiring a different token for EVERY API row.
                OAuth2Client.getAccessToken(authContext);
            }
            HttpResponse<InputStream> response = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException("Run cancelled");
                HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofSeconds(apiTimeoutSeconds()));
                if (oauth) {
                    if (OAuth2Client.isTokenMissingOrExpired(authContext)) OAuth2Client.getAccessToken(authContext);
                    builder.header("Authorization", "Bearer " + authContext.accessToken);
                } else if ("BASIC".equalsIgnoreCase(authType)) {
                    String creds = authContext.username + ":" + authContext.password;
                    builder.header("Authorization", "Basic " + java.util.Base64.getEncoder()
                            .encodeToString(creds.getBytes(StandardCharsets.UTF_8)));
                }
                // The Excel Headers column is authoritative, including manual Authorization.
                // Only multipart Content-Type is replaced to match the generated boundary.
                boolean hasContentType = false;
                for (Map.Entry<String, String> header : excelHeaders.entrySet()) {
                    String name = header.getKey();
                    if ("content-type".equalsIgnoreCase(name)) {
                        if (multipartBoundary != null) continue;
                        hasContentType = true;
                    }
                    if (isTransportManagedHeader(name)) {
                        org.sodales.LogCollector.log("Skipping transport-managed header: " + name);
                        continue;
                    }
                    builder.setHeader(name, header.getValue());
                }
                if (multipartBoundary != null) {
                    builder.setHeader("Content-Type", "multipart/form-data; boundary=" + multipartBoundary);
                } else if (!hasContentType && !"GET".equals(method)) {
                    String automaticType = defaultContentType(bodyType, test, context, variableHandler);
                    if (automaticType != null) builder.setHeader("Content-Type", automaticType);
                }
                switch (method) {
                    case "POST" -> builder.POST(publisher);
                    case "PUT" -> builder.PUT(publisher);
                    case "PATCH" -> builder.method("PATCH", publisher);
                    case "DELETE" -> builder.method("DELETE", publisher);
                    case "GET" -> builder.GET();
                    default -> throw new IllegalArgumentException("Unsupported HTTP method: " + method);
                }
                response = HTTP_CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
                if (response.statusCode() != 401 || attempt == 1 || !oauth) break;
                try (InputStream ignored = response.body()) { /* discard 401 stream before retry */ }
                org.sodales.LogCollector.log("OAuth 401: refreshing token and retrying API once only.");
                OAuth2Client.refreshAccessToken(authContext);
            }
            if (Thread.currentThread().isInterrupted()) {
                response.body().close();
                throw new CancellationException("Run cancelled");
            }
            int status = response.statusCode();
            boolean downloadable = "GET".equals(method)
                    && (matchingSource != null || isDownload(response));
            Path downloadPath = null;
            String responseBody;
            try (InputStream content = response.body()) {
                if (downloadable && status >= 200 && status < 300) {
                    downloadPath = saveAttachment(context, test, response, content);
                    responseBody = "[Attachment saved to downloads/" + downloadPath.getFileName()
                            + " (" + Files.size(downloadPath) + " bytes)]";
                    org.sodales.LogCollector.log("GET downloaded attachment: " + downloadPath.getFileName());
                } else {
                    // Read only text/non-success responses into memory; file bytes stream
                    // directly into per-run downloads/ regardless of file extension.
                    String type = response.headers().firstValue("Content-Type").orElse("");
                    java.nio.charset.Charset charset = StandardCharsets.UTF_8;
                    java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(
                            "charset=([\\w-]+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(type);
                    if (matcher.find()) try { charset = java.nio.charset.Charset.forName(matcher.group(1)); }
                        catch (Exception ignored) {}
                    responseBody = new String(content.readAllBytes(), charset);
                }
            }
            if (status >= 400 && responseBody.toLowerCase(Locale.ROOT).contains("mpl id")) {
                org.sodales.LogCollector.log("Upstream SAP/CPI API failed with HTTP " + status
                        + " and MPL ID. This is a server-side integration error; compare the request URL,"
                        + " method, authorization and headers against Postman. Response: "
                        + responseBody.substring(0, Math.min(responseBody.length(), 750)));
            }
            int expectedStatus = Integer.parseInt(safeValue(test.expectedStatus).trim());
            boolean passed = status == expectedStatus && ("NA".equalsIgnoreCase(safeValue(test.expectedResponse))
                    || responseBody.contains(safeValue(test.expectedResponse)));
            if (matchingSource != null) {
                // A GET linked by the same Excel global-variable token MUST return
                // exactly the original POST file bytes, not only HTTP 200 or a name.
                String verdict;
                if (matchingSource.size() != 1) {
                    verdict = "FAIL: POST included multiple files; unable to choose an unambiguous source for GET";
                } else if (downloadPath == null || status < 200 || status >= 300) {
                    verdict = "FAIL: GET did not return a successful downloadable attachment";
                } else {
                    Path source = matchingSource.get(0);
                    long originalSize = Files.size(source);
                    long downloadedSize = Files.size(downloadPath);
                    String originalHash = sha256(source);
                    String downloadedHash = sha256(downloadPath);
                    boolean identical = originalSize == downloadedSize && originalHash.equals(downloadedHash);
                    verdict = (identical ? "PASS" : "FAIL") + ": SHA-256 attachment verification"
                            + " | uploaded=" + source.getFileName()
                            + " (" + originalSize + " bytes, SHA-256=" + originalHash + ")"
                            + " | downloaded=" + downloadPath.getFileName()
                            + " (" + downloadedSize + " bytes, SHA-256=" + downloadedHash + ")";
                }
                passed &= verdict.startsWith("PASS:");
                responseBody += "\nAttachment equality: " + verdict;
                org.sodales.LogCollector.log("POST -> GET attachment equality: " + verdict);
            }
            // An existing column contains the response JSONPath for a POST ID.
            // No ResponseType or extra Excel column is needed.
            if (!downloadable && status >= 200 && status < 300 && passed) {
                try {
                    variableHandler.setGlobalVariable(test.globalvariablejsonxmlpath,
                            test.globalvariable, responseBody, test.xmlorjson);
                    if (("POST".equals(method) || "PUT".equals(method)) && !uploadedFiles.isEmpty()
                            && !safeValue(test.globalvariable).isBlank()
                            && !"NA".equalsIgnoreCase(test.globalvariable)) {
                        context.uploadedFilesByVariable.put(test.globalvariable.trim(), uploadedFiles);
                        org.sodales.LogCollector.log("POST attachment linked to Excel variable " + test.globalvariable);
                    }
                } catch (RuntimeException error) {
                    passed = false;
                    responseBody += "\nGlobal variable capture FAILED: " + error.getMessage();
                    org.sodales.LogCollector.log("Global variable capture FAILED: " + error.getMessage());
                }
            } else if (status >= 400 && !safeValue(test.globalvariable).isBlank()) {
                org.sodales.LogCollector.log("Global variable not set: request returned HTTP " + status);
            }

            writeToCSV(context.csvPath, resolvedUrl, safeValue(test.headers), safeValue(test.expectedStatus),
                    status, safeValue(test.expectedResponse), responseBody);
            writeToHTML(context.htmlPath, safeValue(test.testName), resolvedUrl, safeValue(test.headers),
                    safeValue(test.expectedStatus), status, safeValue(test.expectedResponse), responseBody, passed);
            extendReport(context, safeValue(test.testName), resolvedUrl, safeValue(test.headers),
                    safeValue(test.expectedStatus), status, safeValue(test.expectedResponse), responseBody, passed);
            org.sodales.LogCollector.log("Completed: " + test.testName + " | " + method + " " + uri
                    + " | HTTP " + status + " | " + (passed ? "PASS" : "FAIL"));
            if (reportPortal != null) {
                reportPortal.log("Method: " + method);
                reportPortal.log("URL: " + resolvedUrl);
                reportPortal.log("HTTP status: " + status);
                reportPortal.log("Attachment verification / result: " + responseBody.substring(Math.max(0, responseBody.length() - 700)));
                reportPortal.finishTestItem(passed ? "PASSED" : "FAILED");
                itemFinished = true;
            }
            return passed;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Run cancelled during HTTP call");
        } catch (CancellationException e) {
            throw e;
        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException("Run cancelled");
            org.sodales.LogCollector.log("Test '" + safeValue(test.testName) + "' failed: " + e.getMessage());
            if (reportPortal != null && itemStarted && !itemFinished) {
                reportPortal.log("Test exception: " + e.getMessage());
                reportPortal.finishTestItem("FAILED");
            }
            // Record failure and continue with other rows. A dependent GET with an
            // unresolved placeholder will itself be reported FAILED (never a false PASS).
            String message = "ERROR: " + e.getClass().getSimpleName() + ": " + safeValue(e.getMessage());
            try {
                writeToCSV(context.csvPath, safeValue(test.url), safeValue(test.headers),
                        safeValue(test.expectedStatus), 0, safeValue(test.expectedResponse), message);
                writeToHTML(context.htmlPath, safeValue(test.testName), safeValue(test.url),
                        safeValue(test.headers), safeValue(test.expectedStatus), 0,
                        safeValue(test.expectedResponse), message, false);
                extendReport(context, safeValue(test.testName), safeValue(test.url),
                        safeValue(test.headers), safeValue(test.expectedStatus), 0,
                        safeValue(test.expectedResponse), message, false);
            } catch (Exception reportingError) {
                org.sodales.LogCollector.log("Failed to write error report: " + reportingError.getMessage());
            }
            return false;
        } finally {
            CURRENT_MULTIPART_BOUNDARY.remove();
            CURRENT_UPLOADED_FILES.remove();
        }
    }

    private static final ThreadLocal<String> CURRENT_MULTIPART_BOUNDARY = new ThreadLocal<>();
    private static final ThreadLocal<List<Path>> CURRENT_UPLOADED_FILES = new ThreadLocal<>();

    /** Determine whether the GET URL explicitly references an ID from a POST file upload. */
    private static List<Path> findLinkedSource(TestRunContext context, String excelUrl) {
        List<Path> matched = null;
        for (Map.Entry<String,List<Path>> entry : context.uploadedFilesByVariable.entrySet()) {
            String placeholder = entry.getKey();
            boolean referenced = excelUrl != null && (placeholder.startsWith("[[") || placeholder.startsWith("${") || placeholder.startsWith("{{")
                    ? excelUrl.contains(placeholder)
                    : excelUrl.contains("[[" + placeholder + "]]")
                    || excelUrl.contains("${" + placeholder + "}")
                    || excelUrl.contains("{{" + placeholder + "}}"));
            if (referenced) {
                if (matched != null) throw new IllegalArgumentException("GET URL references multiple POST upload IDs");
                matched = entry.getValue();
            }
        }
        return matched;
    }

    private static String sha256(Path file) throws Exception {
        java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[16384];
            int len;
            while ((len = input.read(buffer)) >= 0) if (len > 0) digest.update(buffer, 0, len);
        }
        return java.util.HexFormat.of().formatHex(digest.digest());
    }

    private static boolean isDownload(HttpResponse<?> response) {
        String disposition = response.headers().firstValue("Content-Disposition").orElse("").toLowerCase(Locale.ROOT);
        String type = response.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
        if (disposition.contains("attachment") || disposition.contains("filename=")) return true;
        if (type.startsWith("image/") || type.startsWith("audio/") || type.startsWith("video/")
                || type.startsWith("text/csv")) return true;
        if (type.startsWith("application/") && !type.contains("json")
                && !type.contains("xml") && !type.contains("javascript")
                && !type.contains("graphql") && !type.contains("x-www-form-urlencoded")) return true;
        return false;
    }

    private static Path saveAttachment(TestRunContext context, ApiTestCase test,
                                       HttpResponse<?> response, InputStream body) throws IOException {
        Path dir = Path.of(context.runDir, "downloads");
        Files.createDirectories(dir);
        String disposition = response.headers().firstValue("Content-Disposition").orElse("");
        String name = "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("filename\\*?=(?:UTF-8''|\")?([^;\"]+)", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(disposition);
        if (m.find()) name = m.group(1).trim();
        if (name.isBlank()) name = safeValue(test.testName) + "_download.bin";
        name = name.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (name.isBlank() || name.equals(".") || name.equals("..")) name = "attachment.bin";
        Path target = dir.resolve(UUID.randomUUID().toString().substring(0,8) + "_" + name);
        try {
            Files.copy(body, target);
            return target;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(target); // never package an incomplete download
            throw e;
        }
    }

    private static void validateTestCase(ApiTestCase test) {
        String method = safeValue(test.method).trim().toUpperCase();
        String bodyType = normalizeBodyType(test.bodyType);

        if (safeValue(test.url).isEmpty()) {
            throw new IllegalArgumentException("URL is missing for test: " + safeValue(test.testName));
        }

        if (method.isEmpty()) {
            throw new IllegalArgumentException("HTTP method is missing for test: " + safeValue(test.testName));
        }

        if (bodyType.equals("RAW") || bodyType.equals("PAYLOAD") || bodyType.equals("JSON")
                || bodyType.equals("XML") || bodyType.equals("TEXT")) {
            if (safeValue(test.payload).isEmpty()) {
                org.sodales.LogCollector.log("Warning: Payload is empty for test: " + safeValue(test.testName));
            }
        }

        if (bodyType.equals("FORM_DATA")) {
            if (safeValue(test.formData).isEmpty()) {
                org.sodales.LogCollector.log("Warning: FormData is empty for test: " + safeValue(test.testName));
            }
        }

        if (bodyType.equals("BINARY")) {
            if (safeValue(test.filePath).isEmpty()) {
                throw new IllegalArgumentException("Binary file path is missing for test: " + safeValue(test.testName));
            }
        }
    }

    private static HttpRequest.BodyPublisher buildBodyPublisher(
            ApiTestCase test, TestRunContext context, GlobalVariableHandler variableHandler) throws Exception {
        String bodyType = normalizeBodyType(test.bodyType);
        switch (bodyType) {
            case "RAW": case "PAYLOAD": case "JSON": case "XML": case "TEXT":
                return HttpRequest.BodyPublishers.ofString(
                    variableHandler.globalvariablevaluereplacer(safeValue(test.payload)));
            case "URL_ENCODED":
                // Excel FormData = key:value;key2:value2, with URL encoding per field.
                Map<String, String> urlFields = parseFormData(
                        variableHandler.globalvariablevaluereplacer(safeValue(test.formData))).fields;
                if (urlFields.isEmpty() && !safeValue(test.payload).isBlank()) {
                    urlFields = parseFormData(
                            variableHandler.globalvariablevaluereplacer(safeValue(test.payload))).fields;
                }
                StringBuilder encoded = new StringBuilder();
                for (Map.Entry<String,String> field : urlFields.entrySet()) {
                    if (encoded.length() > 0) encoded.append('&');
                    encoded.append(URLEncoder.encode(field.getKey(), StandardCharsets.UTF_8));
                    encoded.append('=');
                    encoded.append(URLEncoder.encode(field.getValue(), StandardCharsets.UTF_8));
                }
                return HttpRequest.BodyPublishers.ofString(encoded.toString());
            case "BINARY": {
                Path file = resolveUploadPath(context, variableHandler.globalvariablevaluereplacer(safeValue(test.filePath)));
                CURRENT_UPLOADED_FILES.set(List.of(file));
                return HttpRequest.BodyPublishers.ofFile(file);
            }
            case "FORM_DATA":
                String boundary = "----Boundary" + UUID.randomUUID();
                CURRENT_MULTIPART_BOUNDARY.set(boundary);
                ParsedFormData parsed = parseFormData(variableHandler.globalvariablevaluereplacer(safeValue(test.formData)));
                // All multipart files come from Excel, never from a separate UI upload.
                // FilePath supports a bare filename or field=@file (multiple separated
                // by newlines or semicolons). FormData also accepts field:@filename.
                String pathValue = variableHandler.globalvariablevaluereplacer(safeValue(test.filePath)).trim();
                addExcelFileSpecs(parsed.files, pathValue);
                for (Map.Entry<String,Path> file : parsed.files.entrySet()) {
                    file.setValue(resolveUploadPath(context, file.getValue().toString()));
                }
                CURRENT_UPLOADED_FILES.set(new ArrayList<>(parsed.files.values()));
                return buildMultipartBody(parsed.fields, parsed.files, boundary);
            case "NONE": case "": return HttpRequest.BodyPublishers.noBody();
            default: throw new IllegalArgumentException("Unsupported body type: " + bodyType);
        }
    }

    /** Resolve only files explicitly uploaded from this user's authorized local folder. */
    private static Path resolveUploadPath(TestRunContext context, String spreadsheetPath) throws IOException {
        return RunAttachmentStore.resolve(context, spreadsheetPath);
    }

    private static void addExcelFileSpecs(Map<String, Path> files, String spec) {
        if (spec.isBlank() || "NA".equalsIgnoreCase(spec)) return;
        for (String entry : splitRecords(spec)) {
            String value = entry.trim();
            if (value.isBlank()) continue;
            String field = "file";
            // An explicit field=@path is an Excel notation, while C:\\path
            // must remain a normal Windows path and not become a form field.
            java.util.regex.Matcher match = java.util.regex.Pattern.compile(
                    "^([A-Za-z_][A-Za-z0-9_.-]*)\\s*[:=]\\s*@(.+)$").matcher(value);
            if (match.matches()) {
                field = match.group(1);
                value = match.group(2).trim();
            } else if (value.startsWith("@")) value = value.substring(1).trim();
            files.put(field, Path.of(value));
        }
    }

    private static ParsedFormData parseFormData(String text) {
        Map<String,String> fields = new LinkedHashMap<>();
        Map<String,Path> files = new LinkedHashMap<>();
        if (text == null || text.isBlank() || "NA".equalsIgnoreCase(text.trim()))
            return new ParsedFormData(fields, files);
        for (String segment : splitRecords(text)) {
            String item = segment.trim();
            if (item.isEmpty()) continue;
            java.util.regex.Matcher match = java.util.regex.Pattern.compile(
                    "^([A-Za-z_][A-Za-z0-9_.-]*)\\s*[:=]\\s*(.*)$", java.util.regex.Pattern.DOTALL)
                    .matcher(item);
            if (!match.matches())
                throw new IllegalArgumentException("Invalid Excel FormData field '" + item
                        + "'. Use field:value or file:@filename.");
            String key = match.group(1);
            String value = match.group(2).trim();
            if (value.startsWith("@")) files.put(key, Path.of(value.substring(1).trim()));
            else fields.put(key, value);
        }
        return new ParsedFormData(fields, files);
    }

    /** Semicolons in header/form values are preserved unless followed by another key. */
    private static List<String> splitRecords(String input) {
        return java.util.Arrays.asList(input.split("\\r?\\n|;(?=\\s*[A-Za-z_][A-Za-z0-9_.-]*\\s*[:=])"));
    }

    private static Map<String, String> parseExcelHeaders(String raw, GlobalVariableHandler variables) {
        Map<String, String> result = new LinkedHashMap<>();
        if (raw == null || raw.isBlank() || "NA".equalsIgnoreCase(raw.trim())) return result;
        // Support Postman-style newline or semicolon-separated Name: value headers.
        // Header values such as Cookie: a=b; c=d must not be truncated.
        for (String pair : raw.split("\\r?\\n|;(?=\\s*[A-Za-z0-9-]+\\s*:)")) {
            String entry = pair.trim();
            // Legacy Excel cells commonly end a header line with a delimiter ';'.
            if (entry.endsWith(";")) entry = entry.substring(0, entry.length() - 1).trim();
            if (entry.isEmpty()) continue;
            int colon = entry.indexOf(':');
            if (colon <= 0) throw new IllegalArgumentException("Invalid Excel header: " + entry);
            String name = entry.substring(0,colon).trim();
            String value = variables.globalvariablevaluereplacer(entry.substring(colon+1).trim());
            // HttpRequest validates header names/values; do not silently discard them.
            result.put(name, value);
        }
        return result;
    }

    private static boolean isTransportManagedHeader(String name) {
        return "host".equalsIgnoreCase(name) || "content-length".equalsIgnoreCase(name)
            || "connection".equalsIgnoreCase(name) || "transfer-encoding".equalsIgnoreCase(name)
            || "expect".equalsIgnoreCase(name) || "upgrade".equalsIgnoreCase(name);
    }

    private static String defaultContentType(String bodyType, ApiTestCase test,
                                             TestRunContext context, GlobalVariableHandler vars) throws IOException {
        return switch (bodyType) {
            case "JSON" -> "application/json";
            case "XML" -> "application/xml";
            case "TEXT" -> "text/plain; charset=UTF-8";
            case "URL_ENCODED" -> "application/x-www-form-urlencoded";
            case "BINARY" -> {
                Path file = resolveUploadPath(context, vars.globalvariablevaluereplacer(safeValue(test.filePath)));
                String type = Files.probeContentType(file);
                yield type == null ? "application/octet-stream" : type;
            }
            default -> null;
        };
    }

    private static HttpRequest.BodyPublisher buildMultipartBody(
            Map<String, String> fields,
            Map<String, Path> files,
            String boundary) throws Exception {

        // Stream directly from each file. The previous ByteArrayOutputStream
        // held every attachment in JVM RAM (100 MB attachments could exhaust
        // the server while other users were waiting in FIFO).
        java.util.List<HttpRequest.BodyPublisher> publishers = new java.util.ArrayList<>();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            String key = safeMultipartHeader(entry.getKey());
            String prefix = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"" + key + "\"\r\n\r\n"
                    + entry.getValue() + "\r\n";
            publishers.add(HttpRequest.BodyPublishers.ofByteArray(prefix.getBytes(StandardCharsets.UTF_8)));
        }
        for (Map.Entry<String, Path> entry : files.entrySet()) {
            Path path = entry.getValue();
            if (!Files.isRegularFile(path)) throw new IOException("Upload file not found: " + path);
            String mimeType = Files.probeContentType(path);
            if (mimeType == null || mimeType.isBlank()) mimeType = "application/octet-stream";
            String field = safeMultipartHeader(entry.getKey());
            String filename = safeMultipartHeader(path.getFileName().toString());
            String prefix = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"" + field + "\"; filename=\""
                    + filename + "\"\r\n"
                    + "Content-Type: " + mimeType + "\r\n\r\n";
            publishers.add(HttpRequest.BodyPublishers.ofByteArray(prefix.getBytes(StandardCharsets.UTF_8)));
            publishers.add(HttpRequest.BodyPublishers.ofFile(path));
            publishers.add(HttpRequest.BodyPublishers.ofByteArray("\r\n".getBytes(StandardCharsets.UTF_8)));
        }
        publishers.add(HttpRequest.BodyPublishers.ofByteArray(
                ("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8)));
        return HttpRequest.BodyPublishers.concat(publishers.toArray(new HttpRequest.BodyPublisher[0]));
    }

    private static String safeMultipartHeader(String name) {
        // Untrusted filenames/form keys must not insert additional MIME headers.
        return safeValue(name).replace("\r", "_").replace("\n", "_").replace("\"", "_");
    }

    private static class ParsedFormData {
        Map<String, String> fields;
        Map<String, Path> files;

        ParsedFormData(Map<String, String> fields, Map<String, Path> files) {
            this.fields = fields;
            this.files = files;
        }
    }

    private static void writeToCSV(
            String csvPath,
            String requestUrl,
            String requestHeaders,
            String expectedresponsecode,
            int responseCode,
            String expectedresponsebody,
            String responseBody) {
        File file = new File(csvPath);
        boolean fileExists = file.exists();

        try (CSVWriter writer = new CSVWriter(new FileWriter(csvPath, true))) {
            if (!fileExists) {
                writer.writeNext(new String[] {
                        "Request URL",
                        "Request Headers",
                        "Expected Response Code",
                        "Actual Response Code",
                        "Expected Response Body",
                        "Actual Response Body"
                });
            }
            writer.writeNext(new String[] {
                    requestUrl,
                    requestHeaders,
                    expectedresponsecode,
                    String.valueOf(responseCode),
                    expectedresponsebody,
                    responseBody
            });
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private static void writeToHTML(
            String htmlPath,
            String testName,
            String requestUrl,
            String requestHeaders,
            String expectedresponsecode,
            int responseCode,
            String expectedresponsebody,
            String responseBody, boolean passed) {
        File htmlFile = new File(htmlPath);

        try (BufferedWriter writer = new BufferedWriter(new FileWriter(htmlPath, true))) {
            if (!htmlFile.exists() || htmlFile.length() == 0) {
                writer.write(
                        "<html><head><style>" +
                                "body { font-family: Arial; padding: 20px; }" +
                                "table { border-collapse: collapse; width: 100%;}" +
                                "th, td { border: 1px solid #ddd; padding: 8px; vertical-align: top; }" +
                                "th { background-color: #f2f2f2; }" +
                                ".pass { background-color: #d4edda; }" +
                                ".fail { background-color: #f8d7da; }" +
                                "</style></head><body>" +
                                "<h2>API Debug Report</h2><table>");
                writer.write(
                        "<tr>" +
                                "<th>Test Name</th>" +
                                "<th>Request URL</th>" +
                                "<th>Request Headers</th>" +
                                "<th>Expected Response Code</th>" +
                                "<th>Actual Response Code</th>" +
                                "<th>Expected Response Body</th>" +
                                "<th>Actual Response Body</th>" +
                                "</tr>");
            }

            String status = passed ? "PASS" : "FAIL";
            String rowClass = passed ? "pass" : "fail";

            writer.write("<tr class='" + rowClass + "'>");
            writer.write("<td>" + escapeHTML(testName) + "</td>");
            writer.write("<td>" + escapeHTML(requestUrl) + "</td>");
            writer.write("<td><pre>" + escapeHTML(requestHeaders) + "</pre></td>");
            writer.write("<td>" + escapeHTML(expectedresponsecode) + "</td>");
            writer.write("<td>" + responseCode + "</td>");
            writer.write("<td><pre>" + escapeHTML(expectedresponsebody) + "</pre></td>");
            writer.write("<td><pre>" + escapeHTML(responseBody) + "</pre></td>");
            writer.write("</tr>");
            writer.flush();
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private static ExtentReports getExtent(TestRunContext context) {
        return extentMap.computeIfAbsent(context.runId, runId -> {
            ExtentReports extent = new ExtentReports();
            ExtentSparkReporter spark = new ExtentSparkReporter(context.extentPath);
            extent.attachReporter(spark);
            return extent;
        });
    }

    private static void extendReport(
            // String extentPath,
            TestRunContext context,
            String testName,
            String requestUrl,
            String requestHeaders,
            String expectedresponsecode,
            int responseCode,
            String expectedresponsebody,
            String responseBody, boolean passed) {
        ExtentReports extent = getExtent(context);

        ExtentTest test = extent.createTest(testName);
        test.info(requestUrl);
        test.info(requestHeaders);
        test.info(expectedresponsecode);
        test.info(expectedresponsebody);

        if (passed) test.pass("HTTP status, response expectation and attachment equality (if linked) PASSED");
        else test.fail("HTTP status, response expectation, global variable or attachment equality FAILED");

        test.info("Response Body").info(responseBody);
        extent.flush();
    }

    public static void closeRun(String runId) {
        ExtentReports extent = extentMap.remove(runId);
        if (extent != null) {
            try {
                extent.flush();
            } catch (Exception ignored) {
            }
        }
    }

    private static String escapeHTML(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private static String normalizeBodyType(String value) {
        String type = safeValue(value).trim().toUpperCase(Locale.ROOT)
                .replace('-', '_').replace(' ', '_').replace('/', '_');
        if (type.isEmpty() || type.equals("NA") || type.equals("NO_BODY")) return "NONE";
        if (type.equals("FORMDATA") || type.equals("MULTIPART")
                || type.equals("MULTIPART_FORM_DATA")) return "FORM_DATA";
        if (type.equals("URLENCODED") || type.equals("FORM_URLENCODED")
                || type.equals("X_WWW_FORM_URLENCODED") || type.equals("WWW_FORM_URLENCODED")) return "URL_ENCODED";
        if (type.equals("FILE")) return "BINARY";
        return type;
    }

    private static int apiTimeoutSeconds() {
        try {
            int value = Integer.parseInt(System.getenv().getOrDefault("QA_API_TIMEOUT_SECONDS", "120"));
            return Math.max(5, Math.min(value, 300));
        } catch (NumberFormatException ignored) {
            return 120;
        }
    }

    private static String safeValue(String value) {
        return value == null ? "" : value;
    }
}