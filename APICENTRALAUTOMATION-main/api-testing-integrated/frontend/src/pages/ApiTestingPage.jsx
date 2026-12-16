import React, { useMemo, useRef, useState, useEffect } from "react";
import Select from "react-select";
import "../styles/global.css";
import {
  ensurePortalSession,
  getRunHeaders,
  saveRun,
  loadLastRun,
  clearLastRun,
  markAutoDownloaded,
} from "../utils/runOwnership";

const API_BASE_URL =
  import.meta.env.VITE_API_BASE_URL || "http://localhost:9090";

const REQUIRED_COLUMNS = [
  "TestName",
  "Method",
  "URL",
  "Headers",
  "BodyType",
  "Payload",
  "FormData",
  "FilePath",
  "ExpectedStatus",
  "ExpectedResponseContains",
  "Skip?",
  "GlobalVariableJsonorXMLPath",
  "GlobalVariable",
  "JsonorXML",
];

const API_TESTING_DOCUMENTS = [
  {
    name: "API Testing Excel Template",
    url: "/docs/Dummy File For API Testing.xlsx",
  },
  {
    name: "API TEST PDF",
    url: "/docs/",
  },
  {
    name: "API Testing Process Document",
    url: "/docs/api-testing-process.docx",
  },
];

export default function App() {
  const [authType, setAuthType] = useState("BASIC");
  const [file, setFile] = useState(null);
  const [requiredAttachments, setRequiredAttachments] = useState([]);
  const [manifestLoading, setManifestLoading] = useState(false);
  const [manifestLoaded, setManifestLoaded] = useState(false);
  const [manifestError, setManifestError] = useState("");
  const [folderFiles, setFolderFiles] = useState([]);
  const attachmentFolderRef = useRef(null);
  const [status, setStatus] = useState("");
  const [busy, setBusy] = useState(false);
  const [reportUrl, setReportUrl] = useState("");
  const [showClientSecret, setShowClientSecret] = useState(false);
  const [dragActive, setDragActive] = useState(false);
  const [logs, setLogs] = useState([]);
  const [showDocsModal, setShowDocsModal] = useState(false);
  const [runId, setRunId] = useState(null);
  const [runProgress, setRunProgress] = useState(null);
  const [cancelToken, setCancelToken] = useState("");
  const [cancelling, setCancelling] = useState(false);
  const completedDownloadsRef = useRef(new Set());

  // Recovery after refresh in the same browser tab.
  // Important: check the run status BEFORE restoring the run/log panel.
  // Finished runs must not repopulate old UI logs after a refresh.
  useEffect(() => {
    let cancelled = false;

    async function recoverActiveRun() {
      const stored = loadLastRun();
      if (!stored?.runId || !stored?.accessToken) return;

      try {
        const response = await fetch(
          `${API_BASE_URL}/runs/${stored.runId}/status`,
          {
            headers: getRunHeaders(stored.runId),
            cache: "no-store",
          },
        );

        if (cancelled) return;

        // An expired/invalid ownership session must not restore stale UI state.
        if (response.status === 403 || response.status === 404) {
          clearLastRun(stored.runId);
          setLogs([]);
          setRunProgress(null);
          setRunId(null);
          setCancelToken("");
          setBusy(false);
          return;
        }

        if (!response.ok) {
          // Keep the saved run pointer for a later refresh if the backend is only
          // temporarily unavailable, but do not display stale logs now.
          setLogs([]);
          setStatus(`Unable to restore previous run (${response.status}).`);
          return;
        }

        const run = await response.json();
        const activeStatuses = ["QUEUED", "RUNNING", "CANCELLING"];

        if (activeStatuses.includes(run.status)) {
          setRunId(stored.runId);
          setCancelToken(stored.cancelToken || "");
          setRunProgress(run);
          setBusy(true);
          if (stored.autoDownloaded)
            completedDownloadsRef.current.add(stored.runId);
          return;
        }

        // COMPLETED / CANCELLED / FAILED (or any other terminal state):
        // start with a clean UI after refresh. Server-side logs/reports stay intact.
        clearLastRun(stored.runId);
        setLogs([]);
        setRunProgress(null);
        setRunId(null);
        setCancelToken("");
        setBusy(false);
        setCancelling(false);
        setStatus("");
      } catch (error) {
        if (!cancelled) {
          setLogs([]);
          setStatus(`Unable to restore previous run: ${error.message}`);
        }
      }
    }

    recoverActiveRun();
    return () => {
      cancelled = true;
    };
  }, []);

  const [projects, setProjects] = useState([]);
  const [selectedProject, setSelectedProject] = useState("");

  const [newProject, setNewProject] = useState("");
  const [showAddProjectModal, setShowAddProjectModal] = useState(false);
  const [reportPortalEnabled, setReportPortalEnabled] = useState(false);
  const [projectsLoading, setProjectsLoading] = useState(false);

  const fileInputRef = useRef(null);
  const [form, setForm] = useState({
    username: "",
    password: "",
    clientId: "",
    clientSecret: "",
    tokenUrl: "",
    grantType: "client_credentials",
  });

  // The browser grants access only to files explicitly selected by the user.
  // Never try to read an Excel C:\... path directly.
  const attachmentMatches = useMemo(() => {
    // O(folder files + workbook references); duplicates are never guessed.
    const byRelative = new Map();
    const byFilename = new Map();
    const insert = (map, key, candidate) => {
      if (!map.has(key)) map.set(key, []);
      map.get(key).push(candidate);
    };
    for (const candidate of folderFiles) {
      insert(byRelative, candidate.relative.toLowerCase(), candidate);
      insert(byFilename, candidate.file.name.toLowerCase(), candidate);
    }
    const matches = [],
      missing = [],
      ambiguous = [];
    for (const key of requiredAttachments) {
      // Filename-only references are ambiguous if a folder has duplicate basenames.
      const options = key.includes("/")
        ? byRelative.get(key.toLowerCase()) || []
        : byFilename.get(key.toLowerCase()) || [];
      if (options.length === 1) matches.push({ key, file: options[0].file });
      else if (!options.length) missing.push(key);
      else ambiguous.push(key);
    }
    return { matches, missing, ambiguous };
  }, [requiredAttachments, folderFiles]);

  const canRun =
    !!file &&
    !busy &&
    !manifestLoading &&
    manifestLoaded &&
    !manifestError &&
    attachmentMatches.missing.length === 0 &&
    attachmentMatches.ambiguous.length === 0;

  useEffect(() => {
    let cancelled = false;
    setRequiredAttachments([]);
    setManifestLoaded(false);
    setManifestLoading(false);
    setManifestError("");
    if (!file)
      return () => {
        cancelled = true;
      };
    async function preview() {
      setManifestLoading(true);
      try {
        const session = await ensurePortalSession();
        const form = new FormData();
        form.append("file", file);
        const response = await fetch(`${API_BASE_URL}/attachment-manifest`, {
          method: "POST",
          headers: { "X-QA-Session": session },
          body: form,
        });
        const json = await response.json().catch(() => ({}));
        if (!response.ok)
          throw new Error(
            json.message ||
              `Excel attachment preview failed (${response.status})`,
          );
        if (!cancelled) {
          setRequiredAttachments(json.requiredFiles || []);
          setManifestLoaded(true);
        }
      } catch (error) {
        if (!cancelled)
          setManifestError(
            error.message || "Could not read Excel file references",
          );
      } finally {
        if (!cancelled) setManifestLoading(false);
      }
    }
    preview();
    return () => {
      cancelled = true;
    };
  }, [file]);

  const onAttachmentFolderChange = (event) => {
    const candidates = Array.from(event.target.files || []).map((selected) => {
      const relative = (
        selected.webkitRelativePath || selected.name
      ).replaceAll("\\", "/");
      const pieces = relative.split("/");
      return {
        file: selected,
        relative: (pieces.length > 1 ? pieces.slice(1) : pieces).join("/"),
      };
    });
    setFolderFiles(candidates);
    setStatus(
      `Selected local folder: ${candidates.length} file(s) available; only workbook references will be uploaded.`,
    );
  };

  // FILE SELECTION
  const handleSelectedFile = (selected) => {
    setStatus("");
    setReportUrl("");

    if (!selected) {
      setFile(null);
      return;
    }

    const lower = selected.name.toLowerCase();

    if (!(lower.endsWith(".xlsx") || lower.endsWith(".xls"))) {
      setStatus("Only .xlsx or .xls files are allowed.");
      setFile(null);
      return;
    }

    setFolderFiles([]);
    if (attachmentFolderRef.current) attachmentFolderRef.current.value = "";
    setFile(selected);
    setStatus(`Selected file: ${selected.name}`);
  };

  const onFileChange = (event) => {
    const selected = event.target.files?.[0];
    handleSelectedFile(selected);
  };

  // DRAG & DROP

  const handleDrag = (event) => {
    event.preventDefault();
    event.stopPropagation();

    if (event.type === "dragenter" || event.type === "dragover") {
      setDragActive(true);
    } else if (event.type === "dragleave") {
      setDragActive(false);
    }
  };

  const handleDrop = (event) => {
    event.preventDefault();
    event.stopPropagation();

    setDragActive(false);

    const droppedFile = event.dataTransfer.files?.[0];

    handleSelectedFile(droppedFile);
  };

  // FORM UPDATE

  const updateField = (key, value) => {
    setForm((prev) => ({
      ...prev,
      [key]: value,
    }));
  };

  useEffect(() => {
    if (!runId) return;
    let stopped = false;
    let polling = false;
    let interval;
    async function poll() {
      if (polling || stopped) return;
      polling = true;
      try {
        const [statusResponse, logsResponse] = await Promise.all([
          fetch(`${API_BASE_URL}/runs/${runId}/status`, {
            headers: getRunHeaders(runId),
            cache: "no-store",
          }),
          fetch(`${API_BASE_URL}/runs/${runId}/logs`, {
            headers: getRunHeaders(runId),
            cache: "no-store",
          }),
        ]);
        if (logsResponse.ok) setLogs(await logsResponse.json());
        if (!statusResponse.ok)
          throw new Error(`Status fetch failed (${statusResponse.status})`);
        const run = await statusResponse.json();
        setRunProgress(run);
        const progress = `${run.executedTests ?? 0}/${run.totalTests ?? "?"} tests`;
        if (run.status === "RUNNING")
          setStatus(`Running ${progress} — ${runId}`);
        else if (run.status === "QUEUED") setStatus(`Queued — ${runId}`);
        else if (run.status === "CANCELLING")
          setStatus(`Cancelling — saving ${progress}`);
        else if (["COMPLETED", "CANCELLED", "FAILED"].includes(run.status)) {
          stopped = true;
          setBusy(false);
          setCancelling(false);
          const message =
            run.status === "COMPLETED"
              ? `Execution completed — ${run.failedTests ?? 0} FAILED test(s)`
              : run.status === "CANCELLED"
                ? "Execution cancelled; completed results are retained"
                : `${run.errorCode || "FAILED"}: ${run.message || "Execution failed"}`;
          setStatus(`${message} (${progress}). Run ID: ${runId}`);
          if (
            !completedDownloadsRef.current.has(runId) &&
            (run.partialReportAvailable || run.status !== "FAILED")
          ) {
            completedDownloadsRef.current.add(runId);
            try {
              await downloadReport(runId);
              markAutoDownloaded(runId);
            } catch (error) {
              setStatus(`${message}. Report download: ${error.message}`);
            }
          }
        }
      } catch (error) {
        // An authorization failure is not a transient network failure.
        if (error.message.includes("(403)")) {
          stopped = true;
          setBusy(false);
          setCancelling(false);
          setStatus(
            "Run access denied or browser session expired. Start a new run from this tab.",
          );
        } else {
          setStatus(
            `Connection to run ${runId} interrupted: ${error.message}. Retrying...`,
          );
        }
      } finally {
        polling = false;
        if (stopped && interval) clearInterval(interval);
      }
    }
    interval = window.setInterval(poll, 1200);
    poll();
    return () => {
      stopped = true;
      clearInterval(interval);
    };
  }, [runId]);

  const cancelRun = async () => {
    if (!runId || !cancelToken || cancelling) return;
    setCancelling(true);
    setStatus(
      "Sending cancellation request; completed results will be downloaded...",
    );
    try {
      const response = await fetch(`${API_BASE_URL}/runs/${runId}/cancel`, {
        method: "POST",
        headers: { ...getRunHeaders(runId), "X-Run-Cancel-Token": cancelToken },
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok)
        throw new Error(body.message || `Cancel failed (${response.status})`);
      setStatus(
        `Cancellation accepted — preparing partial results for ${runId}`,
      );
    } catch (error) {
      setCancelling(false);
      setStatus(`Unable to cancel run: ${error.message}`);
    }
  };

  const downloadReport = async (id) => {
    const response = await fetch(`${API_BASE_URL}/runs/${id}/report`, {
      headers: getRunHeaders(id),
      cache: "no-store",
    });
    if (!response.ok) {
      const body = await response.json().catch(() => ({}));
      throw new Error(
        body.message || `Report download failed (${response.status})`,
      );
    }
    const blob = await response.blob();
    const url = window.URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `${id}_api-test-results.zip`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setReportUrl(url);
  };

  // Download Documents from the Document Function
  const handleDocumentDownload = async (doc) => {
    try {
      const fileUrl = `${window.location.origin}${doc.url}`;

      const response = await fetch(fileUrl, {
        cache: "no-store",
      });

      if (!response.ok) {
        setStatus(`Document not found: ${doc.name} (${response.status})`);
        return;
      }

      const contentType = response.headers.get("content-type") || "";

      // Prevent downloading Vite's HTML fallback page
      if (contentType.includes("text/html")) {
        setStatus(`Document path is wrong or file is missing: ${doc.name}`);
        return;
      }

      const blob = await response.blob();

      if (!blob || blob.size === 0) {
        setStatus(`Document is empty or unavailable: ${doc.name}`);
        return;
      }

      const url = window.URL.createObjectURL(blob);

      const a = document.createElement("a");

      a.href = url;
      a.download = doc.url.split("/").pop() || doc.name;

      document.body.appendChild(a);

      a.click();

      document.body.removeChild(a);

      window.URL.revokeObjectURL(url);

      setStatus(`Document downloaded: ${doc.name}`);
    } catch (error) {
      console.error("Document download error:", error);

      setStatus(`Unable to download document: ${doc.name}`);
    }
  };

  const loadProjects = async () => {
    try {
      setProjectsLoading(true);
      const response = await fetch(`${API_BASE_URL}/projects`);
      const body = await response.json().catch(() => []);
      if (!response.ok) {
        throw new Error(
          body.message || `Unable to load projects (${response.status})`,
        );
      }
      const values = Array.isArray(body) ? body : [];
      setProjects([...new Set(values.filter(Boolean))]);
      if (selectedProject && !values.includes(selectedProject)) {
        setSelectedProject("");
      }
    } catch (error) {
      setProjects([]);
      setStatus(error.message || "Unable to load ReportPortal projects.");
    } finally {
      setProjectsLoading(false);
    }
  };

  // ============================================================
  // LOAD PROJECTS
  // ============================================================

  useEffect(() => {
    if (reportPortalEnabled) loadProjects();
  }, [reportPortalEnabled]);

  const addProject = async () => {
    const projectName = newProject.trim();

    if (!projectName) {
      setStatus("Please enter project name.");
      return;
    }

    try {
      const response = await fetch(`${API_BASE_URL}/projects`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ name: projectName }),
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok) {
        throw new Error(
          body.message || `Unable to add project (${response.status})`,
        );
      }
      const values = Array.isArray(body) ? body : [];
      setProjects([...new Set(values.filter(Boolean))]);
      setSelectedProject(projectName);
      setNewProject("");

      setShowAddProjectModal(false);

      setStatus(`Project "${projectName}" added successfully.`);
    } catch (error) {
      setStatus(error.message || "Unable to add ReportPortal project.");
    }
  };

  // RUN TEST Button Function
  const runTests = async () => {
    setStatus("");
    setReportUrl("");
    setLogs([]);
    setRunId(null);
    setRunProgress(null);
    setCancelToken("");
    setCancelling(false);

    if (!file) {
      setStatus("Please choose an Excel file.");
      return;
    }
    if (authType === "BASIC" && (!form.username || !form.password)) {
      setStatus("Username and password are required for Basic authentication.");
      return;
    }
    if (
      authType === "OAUTH" &&
      (!form.clientId || !form.clientSecret || !form.tokenUrl)
    ) {
      setStatus(
        "Token URL, Client ID and Client Secret are required for OAuth.",
      );
      return;
    }
    if (reportPortalEnabled && !selectedProject) {
      setStatus(
        "Please select or create a project when ReportPortal is enabled.",
      );
      return;
    }

    if (
      !manifestLoaded ||
      manifestError ||
      attachmentMatches.missing.length ||
      attachmentMatches.ambiguous.length
    ) {
      setStatus(
        manifestError ||
          "Select a local folder containing each file referenced in Excel (no duplicate names).",
      );
      return;
    }

    const data = new FormData();
    data.append("file", file);
    for (const match of attachmentMatches.matches) {
      data.append("attachmentKeys", match.key);
      data.append("attachmentFiles", match.file, match.file.name);
    }
    data.append("authType", authType);
    data.append("username", form.username);
    data.append("password", form.password);
    data.append("clientId", form.clientId);
    data.append("clientSecret", form.clientSecret);
    data.append("tokenUrl", form.tokenUrl);
    data.append("grantType", form.grantType || "client_credentials");
    data.append("projectName", selectedProject);
    data.append("reportPortalEnabled", String(reportPortalEnabled));

    try {
      setBusy(true);
      setStatus("Submitting test run...");
      const ownerSession = await ensurePortalSession();
      const response = await fetch(`${API_BASE_URL}/run-tests`, {
        method: "POST",
        headers: { "X-QA-Session": ownerSession },
        body: data,
      });
      const body = await response.json().catch(() => ({}));
      if (!response.ok)
        throw new Error(body.message || `Request failed (${response.status})`);
      const id = body.runId || response.headers.get("X-Run-Id");
      if (!id) throw new Error("Backend did not return a Run ID.");
      saveRun(id, body.accessToken, body.cancelToken);
      setCancelToken(body.cancelToken || "");
      setRunId(id);
      setStatus(`Run ${id} submitted. Waiting for execution...`);
    } catch (error) {
      setStatus(error.message || "Unable to start execution.");
      setBusy(false);
    }
  };

  return (
    <div className="pageWithActions">
      {/* ======================================================
          TOP ACTIONS
      ====================================================== */}

      <div className="topActionsBar">
        <button className="documentsBtn" onClick={() => setShowDocsModal(true)}>
          Documents
        </button>
      </div>

      {/* ======================================================
          MAIN CARD
      ====================================================== */}

      <div className="card">
        <h1>API Automation Framework</h1>

        <p className="subtitle">
          Choose Authentication & Upload your Excel File
        </p>

        {/* ====================================================
            AUTHENTICATION TYPE
        ==================================================== */}

        <div className="section">
          <label>Authentication Type</label>

          <select
            value={authType}
            onChange={(e) => setAuthType(e.target.value)}
          >
            <option value="BASIC">Basic</option>

            <option value="OAUTH">OAuth</option>
          </select>
        </div>

        {/* ====================================================
            BASIC AUTH
        ==================================================== */}

        {authType === "BASIC" ? (
          <div className="grid two">
            <div>
              <label>Username</label>

              <input
                value={form.username}
                onChange={(e) => updateField("username", e.target.value)}
                placeholder="Enter username"
              />
            </div>

            <div>
              <label>Password</label>

              <input
                type="password"
                value={form.password}
                onChange={(e) => updateField("password", e.target.value)}
                placeholder="Enter password"
              />
            </div>
          </div>
        ) : (
          /* ==================================================
             OAUTH
          ================================================== */

          <div className="grid two">
            <div>
              <label>Token URL</label>

              <input
                value={form.tokenUrl}
                onChange={(e) => updateField("tokenUrl", e.target.value)}
                placeholder="https://.../token"
              />
            </div>

            <div>
              <label>Grant Type</label>

              <input
                value={form.grantType}
                onChange={(e) => updateField("grantType", e.target.value)}
                placeholder="client_credentials"
                disabled
              />
            </div>

            <div>
              <label>Client ID</label>

              <input
                value={form.clientId}
                onChange={(e) => updateField("clientId", e.target.value)}
                placeholder="Enter client id"
              />
            </div>

            <div className="input-wrapper">
              <label>Client Secret</label>

              <div className="input-field">
                <input
                  type={showClientSecret ? "text" : "password"}
                  value={form.clientSecret}
                  onChange={(e) => updateField("clientSecret", e.target.value)}
                  placeholder="Enter client secret"
                />

                <button
                  type="button"
                  className="toggle-btn"
                  onClick={() => setShowClientSecret((prev) => !prev)}
                >
                  {showClientSecret ? "Hide" : "Show"}
                </button>
              </div>
            </div>
          </div>
        )}

        <div className="section reportPortalToggle">
          <label className="checkboxLabel">
            <input
              type="checkbox"
              checked={reportPortalEnabled}
              onChange={(e) => {
                setReportPortalEnabled(e.target.checked);
                if (!e.target.checked) setSelectedProject("");
              }}
            />
            <span>Send results to ReportPortal</span>
          </label>
        </div>

        {/*  {reportPortalEnabled ? (
          <div className="section">
            <label>ReportPortal Project</label>
            <div className="projectSelectRow">
              <select
                className="projectDropdown"
                value={selectedProject}
                onChange={(e) => setSelectedProject(e.target.value)}
                disabled={projectsLoading}
              >
                <option value="">
                  {projectsLoading ? "Loading projects..." : "Select a project"}
                </option>
                {projects.map((project) => (
                  <option key={project} value={project}>
                    {project}
                  </option>
                ))}
              </select>
              <button
                type="button"
                className="addProjectBtn"
                onClick={() => setShowAddProjectModal(true)}
              >
                + Add Project
              </button>
            </div>
          </div>
        ) : null}*/}

        {reportPortalEnabled ? (
          <div className="section">
            <label>ReportPortal Project</label>

            <div className="projectSelectRow">
              <Select
                className="projectDropdown"
                classNamePrefix="project"
                value={
                  selectedProject
                    ? {
                        value: selectedProject,
                        label: selectedProject,
                      }
                    : null
                }
                onChange={(option) => {
                  setSelectedProject(option?.value || "");
                }}
                options={projects.map((project) => ({
                  value: project,
                  label: project,
                }))}
                isSearchable
                isDisabled={projectsLoading}
                isClearable
                placeholder={
                  projectsLoading ? "Loading projects..." : "Select a project"
                }
                noOptionsMessage={() => "No projects found"}
              />

              <button
                type="button"
                className="addProjectBtn"
                onClick={() => setShowAddProjectModal(true)}
              >
                + Add Project
              </button>
            </div>
          </div>
        ) : null}

        <div className="section">
          <label>Excel File</label>

          <div
            className={`dropzone ${dragActive ? "active" : ""}`}
            onDragEnter={handleDrag}
            onDragOver={handleDrag}
            onDragLeave={handleDrag}
            onDrop={handleDrop}
            onClick={() => fileInputRef.current?.click()}
            style={{
              cursor: "pointer",
            }}
          >
            <p>
              {file
                ? `Selected file: ${file.name}`
                : "Drag & drop your Excel file here, or click to browse"}
            </p>

            <input
              ref={fileInputRef}
              type="file"
              accept=".xlsx,.xls"
              style={{
                display: "none",
              }}
              onChange={onFileChange}
            />
          </div>

          <small>
            <b>Expected sheet columns:</b> {REQUIRED_COLUMNS.join(", ")}
          </small>
        </div>

        {/* Browser-authorized attachment folder; no additional Excel columns. */}
        {manifestLoading && (
          <div className="status">
            Reading referenced attachment filenames from Excel...
          </div>
        )}
        {manifestError && (
          <div className="status" style={{ color: "#a00" }}>
            Excel error: {manifestError}
          </div>
        )}
        {manifestLoaded && requiredAttachments.length > 0 && (
          <div className="section">
            <label>Local attachment folder (select once)</label>
            <p className="subtitle">
              Excel references {requiredAttachments.length} attachment file(s).
              Choose their containing folder on your own computer. Only matched
              files are temporarily uploaded for this run, not the entire
              folder.
            </p>
            <input
              ref={attachmentFolderRef}
              type="file"
              webkitdirectory=""
              directory=""
              multiple
              onChange={onAttachmentFolderChange}
              aria-label="Select local attachment folder"
            />
            <div className="status">
              Matched: {attachmentMatches.matches.length}/
              {requiredAttachments.length}
              {attachmentMatches.missing.length > 0 && (
                <div style={{ color: "#a00" }}>
                  Missing: {attachmentMatches.missing.join(", ")}
                </div>
              )}
              {attachmentMatches.ambiguous.length > 0 && (
                <div style={{ color: "#a00" }}>
                  Ambiguous duplicate filenames:{" "}
                  {attachmentMatches.ambiguous.join(", ")}
                </div>
              )}
            </div>
          </div>
        )}
        {manifestLoaded && requiredAttachments.length === 0 && (
          <div className="status">
            No local attachments referenced. Workbook is ready.
          </div>
        )}

        {/* ====================================================
            RUN TEST BUTTON
        ==================================================== */}

        <button className="runBtn" disabled={!canRun} onClick={runTests}>
          {busy ? "Running..." : "Run Tests"}
        </button>

        {runId && busy && cancelToken ? (
          <button
            type="button"
            className="cancelRunBtn"
            disabled={cancelling}
            onClick={cancelRun}
          >
            {cancelling ? "Cancelling..." : "Cancel Run & Save Results"}
          </button>
        ) : null}
        {runId && runProgress?.partialReportAvailable ? (
          <button
            type="button"
            className="downloadDocBtn"
            style={{ marginLeft: 12 }}
            onClick={() =>
              downloadReport(runId).catch((e) => setStatus(e.message))
            }
          >
            Download Current Results
          </button>
        ) : null}
        {runProgress ? (
          <div className="status">
            Progress: {runProgress.executedTests ?? 0} /{" "}
            {runProgress.totalTests ?? "?"} tests — {runProgress.status}
          </div>
        ) : null}
        {status ? <div className="status">{status}</div> : null}

        {/* {logs.length > 0 && (
          <div className="status logsBox">
            <strong>Execution Logs</strong>
            <div className="logsList">
              {logs.map((log, index) => (
                <div key={index} className="logLine">
                  • {log}
                </div>
              ))}
            </div>
        </div>
        )} */}
        {/* <div className="status logsBox">
          <strong>Execution Logs</strong>

          <div className="logsList">
            {logs.length === 0 ? (
              <div className="logLine">Waiting for logs...</div>
            ) : (
              logs.map((log, index) => (
                <div key={index} className="logLine">
                  • {log}
                </div>
              ))
            )}
          </div>
        </div> */}

        {runId ? (
          <div className="status logsBox">
            <strong>Execution Logs — {runId}</strong>
            <div className="logsList">
              {logs.length === 0 ? (
                <div className="logLine">Waiting for logs...</div>
              ) : (
                logs.map((log, index) => (
                  <div key={index} className="logLine">
                    • {log}
                  </div>
                ))
              )}
            </div>
          </div>
        ) : null}

        {/* ====================================================
            GENERATED REPORT
        ==================================================== */}

        {reportUrl ? (
          <div className="section">
            <a href={reportUrl} target="_blank" rel="noreferrer">
              Download generated report
            </a>
          </div>
        ) : null}
      </div>

      {/* ======================================================
          DOCUMENTS MODAL
      ====================================================== */}

      {showDocsModal && (
        <div className="modalOverlay" onClick={() => setShowDocsModal(false)}>
          <div className="modalCard" onClick={(e) => e.stopPropagation()}>
            <div className="modalHeader">
              <h2>API Testing Documents</h2>

              <button
                className="closeModalBtn"
                onClick={() => setShowDocsModal(false)}
              >
                ✕
              </button>
            </div>

            <div className="documentsList">
              {API_TESTING_DOCUMENTS.map((doc, index) => (
                <div className="documentRow" key={index}>
                  <span>{doc.name}</span>

                  <button
                    type="button"
                    className="downloadDocBtn"
                    onClick={() => handleDocumentDownload(doc)}
                  >
                    Download
                  </button>
                </div>
              ))}
            </div>
          </div>
        </div>
      )}

      {/* 
          ADD PROJECT MODAL
       */}

      {showAddProjectModal && (
        <div
          className="modalOverlay"
          onClick={() => setShowAddProjectModal(false)}
        >
          <div className="modalCard" onClick={(e) => e.stopPropagation()}>
            <div className="modalHeader">
              <h2>Add ReportPortal Project</h2>
              <button
                className="closeModalBtn"
                onClick={() => setShowAddProjectModal(false)}
              >
                ✕
              </button>
            </div>

            <div className="section">
              <label>Project Name</label>

              <input
                value={newProject}
                placeholder="Enter project name"
                onChange={(e) => setNewProject(e.target.value)}
                onKeyDown={(e) => {
                  if (e.key === "Enter") addProject();
                }}
              />
            </div>
            <button className="runBtn" type="button" onClick={addProject}>
              Save Project
            </button>
          </div>
        </div>
      )}
    </div>
  );
}
