package model;

public class TestRunContext {
    /** Run-scoped POST source attachment(s), keyed by Excel global-variable placeholder. */
    public final java.util.Map<String, java.util.List<java.nio.file.Path>> uploadedFilesByVariable =
            new java.util.concurrent.ConcurrentHashMap<>();
    public String runId;
    public String runDir;
    public String excelPath;
    public String htmlPath;
    public String extentPath;
    public String csvPath;
    public boolean reportPortalEnabled;
    public String projectName;
}
