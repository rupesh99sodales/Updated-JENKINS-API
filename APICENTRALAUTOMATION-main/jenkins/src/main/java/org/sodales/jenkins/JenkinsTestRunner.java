package org.sodales.jenkins;

import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipFile;
import java.io.*;

public final class JenkinsTestRunner {
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final String base = required("BACKEND_URL").replaceAll("/+$", "");
    private String session, access;
    private static String env(String key, String fallback) { return System.getenv().getOrDefault(key, fallback); }
    private static String required(String key) { String v = env(key, ""); if (v.isBlank()) throw new IllegalArgumentException("Missing " + key); return v; }
    private HttpRequest.Builder request(String path) {
        var b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(120));
        if (session != null) b.header("X-QA-Session", session);
        if (access != null) b.header("X-Run-Access-Token", access);
        return b;
    }
    private byte[] send(HttpRequest r) throws Exception {
        var response = client.send(r, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() / 100 != 2) throw new IOException("HTTP " + response.statusCode());
        return response.body();
    }
    private JsonNode read(HttpRequest r) throws Exception { return json.readTree(send(r)); }
    private static String field(JsonNode n, String key) { String v = n.required(key).asText(); if (v.isBlank()) throw new IllegalStateException("Empty " + key); return v; }
    private static final class Multipart {
        final String boundary = UUID.randomUUID().toString();
        final List<HttpRequest.BodyPublisher> parts = new ArrayList<>();
        void text(String s) { parts.add(HttpRequest.BodyPublishers.ofString(s, StandardCharsets.UTF_8)); }
        void header(String name, String filename) {
            text("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"" + (filename == null ? "" : "; filename=\"" + filename.replaceAll("[\\r\\n\"]", "_") + "\"\r\nContent-Type: application/octet-stream") + "\r\n\r\n");
        }
        void value(String name, String value) { header(name, null); text(value); text("\r\n"); }
        void file(String name, Path path) throws IOException { header(name, path.getFileName().toString()); parts.add(HttpRequest.BodyPublishers.ofFile(path)); text("\r\n"); }
        void bytes(String name, String filename, byte[] bytes) { header(name, filename); parts.add(HttpRequest.BodyPublishers.ofByteArray(bytes)); text("\r\n"); }
        HttpRequest finish(HttpRequest.Builder b) { text("--" + boundary + "--\r\n"); return b.header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(HttpRequest.BodyPublishers.concat(parts.toArray(HttpRequest.BodyPublisher[]::new))).build(); }
    }
    int run() throws Exception {
        if (!base.startsWith("https://") && !(base.startsWith("http://") && env("ALLOW_INSECURE_HTTP", "false").equals("true"))) throw new IllegalArgumentException("HTTPS required");
        Path excel = Path.of(required("EXCEL_FILE"));
        Path reports = Files.createDirectories(Path.of("reports"));
        String auth = required("AUTH_TYPE");
        Multipart form = new Multipart(); form.file("file", excel); form.value("authType", auth);
        switch (auth) {
            case "BASIC" -> { form.value("username", required("API_USER")); form.value("password", required("API_SECRET")); }
            case "OAUTH2" -> { form.value("clientId", required("API_USER")); form.value("clientSecret", required("API_SECRET")); form.value("tokenUrl", required("TOKEN_URL")); form.value("grantType", env("GRANT_TYPE", "client_credentials")); }
            default -> throw new IllegalArgumentException("Unsupported auth");
        }
        boolean rp = Boolean.parseBoolean(env("REPORT_PORTAL_ENABLED", "false"));
        form.value("reportPortalEnabled", Boolean.toString(rp)); if (rp) form.value("projectName", required("PROJECT_NAME"));
        session = field(read(request("/portal-session").POST(HttpRequest.BodyPublishers.noBody()).build()), "sessionToken");
        Multipart manifest = new Multipart(); manifest.file("file", excel);
        JsonNode keys = read(manifest.finish(request("/attachment-manifest"))).required("requiredFiles");
        if (!keys.isArray()) throw new IOException("Invalid manifest");
        if (!keys.isEmpty()) try (ZipFile zip = new ZipFile(required("ATTACHMENTS_ZIP"))) {
            long total = 0;
            for (JsonNode node : keys) {
                String key = node.asText(); var entry = zip.getEntry(key);
                if (entry == null || entry.isDirectory() || entry.getSize() < 0 || entry.getSize() > 100L*1024*1024 || (total += entry.getSize()) > 100L*1024*1024) throw new IOException("Missing or oversized attachment");
                try (var in = zip.getInputStream(entry)) { byte[] bytes = in.readNBytes((int)entry.getSize()+1); if (bytes.length != entry.getSize()) throw new IOException("Invalid attachment size"); form.bytes("attachmentFiles", key.replace('\\','/').replaceAll(".*/", ""), bytes); }
                form.value("attachmentKeys", key);
            }
        }
        JsonNode start = read(form.finish(request("/run-tests")));
        String id = field(start,"runId"); if (!id.matches("[A-Za-z0-9_-]+")) throw new IOException("Invalid run ID");
        access = field(start,"accessToken"); String cancel = field(start,"cancelToken"); String path = "/runs/" + id;
        var terminal = new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable cancellation = () -> { if (terminal.compareAndSet(false,true)) try { send(request(path+"/cancel").timeout(Duration.ofSeconds(15)).header("X-Run-Cancel-Token",cancel).POST(HttpRequest.BodyPublishers.noBody()).build()); } catch(Exception e) { System.err.println("Cancellation not confirmed"); } };
        Thread hook = new Thread(cancellation); Runtime.getRuntime().addShutdownHook(hook);
        try {
            long deadline = System.nanoTime() + Duration.ofHours(2).toNanos();
            while (System.nanoTime() < deadline) {
                JsonNode status = read(request(path+"/status").GET().build()); String state = field(status,"status");
                int executed = status.required("executedTests").intValue(), count = status.required("totalTests").intValue(), failed = status.required("failedTests").intValue();
                System.out.printf("%s: %s %d/%d failed=%d%n",id,state,executed,count,failed);
                if (Set.of("COMPLETED","FAILED","CANCELLED").contains(state)) {
                    terminal.set(true);
                    var summary = json.createObjectNode().put("runId",id).put("status",state).put("executedTests",executed).put("totalTests",count).put("failedTests",failed);
                    json.writerWithDefaultPrettyPrinter().writeValue(reports.resolve("status.json").toFile(),summary);
                    Files.write(reports.resolve("api-test-results.zip"),send(request(path+"/report").GET().build()));
                    return state.equals("COMPLETED") && count > 0 && executed == count && failed == 0 ? 0 : 1;
                }
                Thread.sleep(10000);
            }
            throw new IOException("Run timed out");
        } finally { cancellation.run(); Runtime.getRuntime().removeShutdownHook(hook); }
    }
    public static void main(String[] args) { try { System.exit(new JenkinsTestRunner().run()); } catch(Exception e) { System.err.println("Execution failed: " + e.getClass().getSimpleName()); System.exit(1); } }
}
