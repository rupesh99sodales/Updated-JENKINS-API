package org.sodales.jenkins;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipFile;

/** Standalone Java 17 client. Reuses the existing Spring Boot API runner. */
public final class JenkinsTestRunner {
    private final HttpClient client=HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final String base;
    private String session, access;
    private static String env(String key,String fallback) { return System.getenv().getOrDefault(key,fallback); }
    private static String required(String key) throws IOException {
        String v=env(key,""); if(v.isBlank()) throw new IOException("Missing configuration: "+key); return v;
    }
    JenkinsTestRunner() throws IOException {
        URI u;
        try { u=URI.create(required("BACKEND_URL").replaceAll("/+$","")); }
        catch(IllegalArgumentException e) { throw new IOException("BACKEND_URL is not a valid URL"); }
        boolean loopback=Set.of("127.0.0.1","localhost","[::1]").contains(Objects.toString(u.getHost(),"").toLowerCase(Locale.ROOT));
        if(u.getHost()==null || u.getUserInfo()!=null || u.getQuery()!=null || u.getFragment()!=null ||
           !("https".equalsIgnoreCase(u.getScheme()) || ("http".equalsIgnoreCase(u.getScheme()) && loopback && "true".equals(env("ALLOW_INSECURE_HTTP","false")))))
            throw new IOException("Use HTTPS, or explicitly allow HTTP on the same machine for local testing.");
        base=u.toString();
    }
    private HttpRequest.Builder request(String path) {
        HttpRequest.Builder b=HttpRequest.newBuilder(URI.create(base+path)).timeout(Duration.ofSeconds(120));
        if(session!=null)b.header("X-QA-Session",session);
        if(access!=null)b.header("X-Run-Access-Token",access);
        return b;
    }
    private byte[] send(HttpRequest r,String operation) throws IOException,InterruptedException {
        HttpResponse<byte[]> response;
        try { response=client.send(r,HttpResponse.BodyHandlers.ofByteArray()); }
        catch(IOException e) { throw new IOException(operation+" failed to connect/read ("+e.getClass().getSimpleName()+")"); }
        if(response.statusCode()/100!=2) throw new IOException(operation+" returned HTTP "+response.statusCode()+hint(response.statusCode()));
        return response.body();
    }
    private static String hint(int code) {
        return switch(code) {
            case 400 -> " (check workbook, attachments and job parameters)";
            case 403 -> " (session/run permission rejected)";
            case 404 -> " (check BACKEND_URL and updated backend version)";
            case 413 -> " (upload exceeds backend size limit)";
            case 429 -> " (execution queue full; retry later)";
            default -> "";
        };
    }
    private Map<String,Object> read(HttpRequest r,String operation) throws Exception {
        return Json.object(new String(send(r,operation),StandardCharsets.UTF_8));
    }
    void check() throws Exception {
        var health=read(request("/jenkins/health").GET().build(),"Backend readiness check");
        if(!"UP".equals(health.get("status")) || !"2".equals(health.get("integrationVersion")))
            throw new IOException("Incompatible backend. Start the updated Spring Boot project.");
        System.out.println("Backend is reachable; Jenkins integration version 2 is ready.");
    }
    private static final class Multipart {
        final String boundary=UUID.randomUUID().toString();
        final List<HttpRequest.BodyPublisher> parts=new ArrayList<>();
        void text(String s){parts.add(HttpRequest.BodyPublishers.ofString(s,StandardCharsets.UTF_8));}
        void header(String name,String filename) {
            text("--"+boundary+"\r\nContent-Disposition: form-data; name=\""+name+"\""+
                (filename==null ? "" : "; filename=\""+filename.replaceAll("[\\r\\n\"]","_")+"\"\r\nContent-Type: application/octet-stream")+"\r\n\r\n");
        }
        void value(String name,String value){header(name,null);text(value);text("\r\n");}
        void file(String name,Path path) throws IOException {header(name,path.getFileName().toString());parts.add(HttpRequest.BodyPublishers.ofFile(path));text("\r\n");}
        void bytes(String name,String filename,byte[] bytes){header(name,filename);parts.add(HttpRequest.BodyPublishers.ofByteArray(bytes));text("\r\n");}
        HttpRequest finish(HttpRequest.Builder b){text("--"+boundary+"--\r\n");return b.header("Content-Type","multipart/form-data; boundary="+boundary).POST(HttpRequest.BodyPublishers.concat(parts.toArray(HttpRequest.BodyPublisher[]::new))).build();}
    }
    int run() throws Exception {
        check();
        Path excel=Path.of(required("EXCEL_FILE"));
        if(!Files.isRegularFile(excel) || Files.size(excel)==0 || !excel.getFileName().toString().toLowerCase(Locale.ROOT).matches(".*\\.xls[x]?"))
            throw new IOException("Excel Secret file must be a nonempty .xlsx or .xls file");
        if(Files.size(excel)>100L*1024*1024)throw new IOException("Workbook exceeds 100 MB");
        Path reports=Files.createDirectories(Path.of(env("REPORTS_DIR","reports")));
        String auth=required("AUTH_TYPE");
        Multipart form=new Multipart();form.file("file",excel);form.value("authType",auth);
        switch(auth) {
            case "BASIC" -> {form.value("username",required("API_USER"));form.value("password",required("API_SECRET"));}
            case "OAUTH2" -> {form.value("clientId",required("API_USER"));form.value("clientSecret",required("API_SECRET"));form.value("tokenUrl",required("TOKEN_URL"));form.value("grantType",env("GRANT_TYPE","client_credentials"));}
            default -> throw new IOException("AUTH_TYPE must be BASIC or OAUTH2");
        }
        boolean rp=Boolean.parseBoolean(env("REPORT_PORTAL_ENABLED","false"));
        form.value("reportPortalEnabled",Boolean.toString(rp));if(rp)form.value("projectName",required("PROJECT_NAME"));
        session=Json.string(read(request("/portal-session").POST(HttpRequest.BodyPublishers.noBody()).build(),"Session creation"),"sessionToken");
        Multipart manifest=new Multipart();manifest.file("file",excel);
        Object keys=read(manifest.finish(request("/attachment-manifest")),"Workbook validation").get("requiredFiles");
        if(!(keys instanceof List<?> list))throw new IOException("Invalid attachment manifest");
        if(!list.isEmpty())try(ZipFile zip=new ZipFile(required("ATTACHMENTS_ZIP"))){
            long total=0;
            for(Object item:list){
                if(!(item instanceof String key) || key.isBlank())throw new IOException("Invalid attachment key");
                var entry=zip.getEntry(key);
                if(entry==null || entry.isDirectory() || entry.getSize()<0 || entry.getSize()>100L*1024*1024 || (total+=entry.getSize())>100L*1024*1024)
                    throw new IOException("Missing or oversized attachment in Secret ZIP");
                try(var in=zip.getInputStream(entry)){
                    byte[] bytes=in.readNBytes((int)entry.getSize()+1);
                    if(bytes.length!=entry.getSize())throw new IOException("Invalid attachment size");
                    form.bytes("attachmentFiles",key.replace('\\','/').replaceAll(".*/",""),bytes);
                }
                form.value("attachmentKeys",key);
            }
        }
        System.out.println("Workbook validated; submitting API tests.");
        var start=read(form.finish(request("/run-tests")),"Run submission");
        String id=Json.string(start,"runId");if(!id.matches("run_[A-Za-z0-9_-]+"))throw new IOException("Invalid run ID");
        access=Json.string(start,"accessToken");String cancel=Json.string(start,"cancelToken"),path="/runs/"+id;
        AtomicBoolean terminal=new AtomicBoolean(false);
        Runnable cancelRun=()->{if(terminal.compareAndSet(false,true))try{
            send(request(path+"/cancel").timeout(Duration.ofSeconds(15)).header("X-Run-Cancel-Token",cancel).POST(HttpRequest.BodyPublishers.noBody()).build(),"Cancellation");
            System.out.println("Backend cancellation requested.");
        }catch(Exception e){System.err.println("Cancellation could not be confirmed; check the backend.");}};
        Thread hook=new Thread(cancelRun);Runtime.getRuntime().addShutdownHook(hook);
        try {
            long deadline=System.nanoTime()+Duration.ofHours(2).toNanos();
            while(System.nanoTime()<deadline){
                var status=read(request(path+"/status").GET().build(),"Status polling");
                String state=Json.string(status,"status");
                int executed=Json.count(status,"executedTests"),count=Json.count(status,"totalTests"),failed=Json.count(status,"failedTests");
                System.out.printf("%s: %s %d/%d failed=%d%n",id,state,executed,count,failed);
                if(Set.of("COMPLETED","FAILED","CANCELLED").contains(state)){
                    terminal.set(true);
                    // Only safe counters / identifiers, never tokens or backend error messages.
                    Files.writeString(reports.resolve("status.json"),String.format(Locale.ROOT,
                        "{\"runId\":\"%s\",\"status\":\"%s\",\"executedTests\":%d,\"totalTests\":%d,\"failedTests\":%d}%n",
                        id,state,executed,count,failed));
                    byte[] archive=send(request(path+"/report").GET().build(),"Report download");
                    Path partial=Files.createTempFile(reports,"report-", ".part");
                    try{
                        Files.write(partial,archive);
                        try(ZipFile zip=new ZipFile(partial.toFile())){
                            if(zip.getEntry("RUN_SUMMARY.txt")==null)throw new IOException("Report archive is missing the run summary");
                            if(state.equals("COMPLETED") && zip.getEntry("api_debug_report.csv")==null && zip.getEntry("api_debug_report.html")==null && zip.getEntry("api_extent_debug_report.html")==null)
                                throw new IOException("Report archive is missing test results");
                        }
                        Files.move(partial,reports.resolve("api-test-results.zip"),StandardCopyOption.REPLACE_EXISTING);
                    }finally{Files.deleteIfExists(partial);}
                    System.out.println("Report archive saved; final result: "+state);
                    return state.equals("COMPLETED") && count>0 && executed==count && failed==0 ? 0 : 1;
                }
                if(!Set.of("QUEUED","RUNNING","CANCELLING").contains(state))throw new IOException("Unexpected run status");
                Thread.sleep(5000);
            }
            throw new IOException("Run timed out after two hours");
        }finally{cancelRun.run();Runtime.getRuntime().removeShutdownHook(hook);}
    }
    public static void main(String[] args){
        try{
            JenkinsTestRunner runner=new JenkinsTestRunner();
            if(args.length==1 && "--check".equals(args[0])){runner.check();return;}
            if(args.length>0)throw new IOException("Unknown runner argument");
            System.exit(runner.run());
        }catch(IOException e){
            // Do not print untrusted URL, request data, credentials or server response bodies.
            // Our own diagnostic messages are safe; generic OS errors may contain local paths.
            System.err.println("Execution failed: "+(e.getClass()==IOException.class ? e.getMessage() : e.getClass().getSimpleName()));System.exit(1);
        }catch(Exception e){System.err.println("Execution failed: "+e.getClass().getSimpleName());System.exit(1);}
    }
}
