# API Central Automation — local Windows Jenkins setup (v2)

This version is intended for one trusted local Windows Jenkins instance and the
existing Spring Boot backend on the same Windows machine. Scheduled jobs no
longer check out Git, copy source trees, or execute Maven clean/package. They
execute a prebuilt standalone Java JAR. Your existing React portal and API test
engine remain in place.

## 1. Start the updated backend

1. Stop the old Spring Boot backend (Ctrl+C in its original terminal or stop its
   IDE run configuration). Do not stop the Jenkins service.
2. Extract this ZIP to a normal project directory. If updating an existing
   working copy, preserve your own configuration and make these backend changes:
   - `src/main/java/org/sodales/ApiController.java` (readiness endpoint)
   - `src/main/java/org/sodales/RunManager.java` (finalize reports before terminal status)
   - `src/main/resources/application-jenkins-local.yml` (bind loopback)
3. Open Command Prompt at the extracted project root and run:

   ```bat
   cd api-testing-integrated\backend
   mvn spring-boot:run "-Dspring-boot.run.profiles=jenkins-local"
   ```

   If starting in IntelliJ, set active Spring profile to `jenkins-local` (or
   program arguments `--spring.profiles.active=jenkins-local`). Do not start a
   second backend on the same port.
4. Browser check: http://127.0.0.1:9090/jenkins/health

   Expected JSON (field order may differ):
   `{"status":"UP","integrationVersion":"2"}`

   A 404 means the old backend is running or the URL is wrong. Connection
   refused means the backend is not reachable. Leave the updated backend running.
   The frontend is optional for Jenkins and can still be used locally.

## 2. Install the prebuilt runner JAR

From the extracted project ROOT in Command Prompt:

```bat
mkdir "C:\API-Central-Automation\runner"
copy /Y "jenkins\dist\jenkins-runner-1.0.jar" "C:\API-Central-Automation\runner\jenkins-runner-1.0.jar"
```

If Windows denies creation under C:\, create a suitable folder with your
administrator or choose another directory, and change RUNNER_JAR in Jenkinsfile
to that absolute path (forward slashes are easiest). Do not place it in Jenkins'
workspace, the old target directory, or a writable shared folder. In a shared
installation administrators must control the JAR. Jenkins' Windows service
account needs Read/Execute access to it. The included runner has no third-party
runtime dependencies.

For later source edits only, rebuild outside Jenkins from project root using
`mvn -B -f jenkins/pom.xml package`. The result is
`jenkins/target/jenkins-runner-1.0.jar`. Stop builds before replacing the
installed JAR. A Maven clean within the scheduled job is unnecessary.

## 3. Jenkins settings (localhost:8080)

- Manage Jenkins → Plugins: install/verify Pipeline, Pipeline: Declarative,
  Credentials and Credentials Binding. Git and Maven plugins are not needed for
  this local Pipeline script.
- Manage Jenkins → Tools → JDK installations → Add JDK:
    - Name: JDK17 (exactly as the Jenkinsfile references; the installation may
      actually be JDK 17 or compatible JDK 21).
    - Install automatically: unchecked if Java is already installed.
    - JAVA_HOME: actual JDK root (e.g. C:\Program Files\Java\jdk-17), NOT bin.
      Use `where javac` or `echo %JAVA_HOME%` in CMD to locate it.
    - Save.
  The Java used to launch the Jenkins service is separate; do not change it.
- Manage Jenkins → Nodes → Built-In Node → Configure:
    - Number of executors: 1.
    - Labels: api-tests (append to existing labels).
    - Usage: Only build jobs with label expressions matching this node.
    - Save; node must be online.
  The built-in node is for this isolated local installation only, not for
  executing other users' untrusted jobs.
- Maven Tools configuration is not used by the new job. Maven is needed only
  to build/start the existing backend or to rebuild the runner source.

## 4. Store credentials (local testing)

Manage Jenkins → Credentials → System → Global credentials → Add Credentials.
For actual company deployment use folder-scoped credentials and restrictive
permissions instead.

| Kind | ID | What to enter |
|---|---|---|
| Secret file | api-excel-template | Your original .xlsx/.xls API test workbook |
| Username with password | api-basic-credentials | API username/password (Basic Auth) |
| Username with password | api-oauth-credentials | OAuth client ID/client secret (OAuth 2.0) |
| Secret file (optional) | api-attachments | ZIP of required attachment files, exact manifest paths |

Only add the authentication type(s) you need. These are API credentials, not
your Jenkins login. Use test credentials for loopback HTTP development. Do not
add secret values to the Jenkinsfile or console.

## 5. Reuse your existing job

Dashboard → BEPCAPI_CENTRAL_AUTOMATION → Configure (no new job needed).
- General: job enabled; do NOT manually add parameters (pipeline defines them).
- Triggers: leave all unchecked for first manual test. Remove old schedule if
  present.
- Pipeline → Definition: **Pipeline script**, NOT Pipeline script from SCM.
- Paste the *entire* new root Jenkinsfile in Script. Use Groovy Sandbox checked.
- Verify RUNNER_JAR path matches the installed JAR. Leave BACKEND_URL fixed at
  http://127.0.0.1:9090.
- If using OAuth only, before the first run change AUTH_TYPE choice order to
  ['OAUTH2','BASIC'], AUTH_ID default to api-oauth-credentials and TOKEN_URL to
  your actual OAuth endpoint. Use the actual grant type your existing framework
  expects. Otherwise the existing Basic defaults work with matching credentials.
- Apply → Save.

The first Build Now may attempt the default API suite, so have the correct
credentials/configuration installed first. Once Jenkins processes the script,
Build with Parameters should appear. If only diagnostics are desired initially,
temporarily change CHECK_ONLY defaultValue to true, run once, then restore
false in the script and save/run again before enabling scheduling.

## 6. Test the job

Build with Parameters → CHECK_ONLY checked → Build. This checks Java, JAR and
backend, without uploading Excel or using API credentials. Console should show
"Backend is reachable; Jenkins integration version 2 is ready."

Then Build with Parameters → CHECK_ONLY unchecked → Build.

| Parameter | Basic | OAuth |
|---|---|---|
| AUTH_TYPE | BASIC | OAUTH2 |
| TEMPLATE_ID | api-excel-template | api-excel-template |
| AUTH_ID | api-basic-credentials | api-oauth-credentials |
| TOKEN_URL | blank | actual OAuth HTTPS endpoint |
| GRANT_TYPE | client_credentials (ignored) | actual grant, usually client_credentials |
| ATTACHMENTS_ID | blank / api-attachments | blank / api-attachments |
| REPORT_PORTAL_ENABLED | false (start with false) | false |
| PROJECT_NAME | blank | blank |

Expected stages: Verify local setup, Execute API tests. No Git fetch, robocopy,
or Maven clean is run by this pipeline. If the suite completes, Console Output
reports executed/total and failed counts. Build succeeds only when every
expected test ran, the count is nonzero, zero tests failed and the report
archive was validated. A failed API suite is a genuine failed Jenkins build.

Reports: job → build number → Artifacts →
`reports/<build-number>/status.json` and `api-test-results.zip`. The ZIP includes
existing HTML/CSV/Extent reports when generated, plus the run summary and
downloaded attachments. Early connection/configuration failures may not create
a report. No stale prior-build reports are archived. Restrict report access
because test payloads and downloaded files may be sensitive.

## 7. Turn on daily execution

After a successful real run, ensure **CHECK_ONLY default is false** and
authentication settings/IDs/token URL defaults in the script match the
successful build. Manual build parameters are not automatically saved as future
defaults.

Job → Configure → Triggers → Build periodically → schedule:

```
TZ=Asia/Kolkata
0 9 * * *
```

Save. This queues a build daily at 9 AM IST. Pick a different cron time if needed.
No SCM polling or remote trigger is necessary. The machine, Jenkins service,
and backend must remain running. Users can close their browsers. Verify the next
scheduled build in Build History. The backend's FIFO queue serializes test runs.

If your Jenkins installation does not display Build periodically for this job,
add `triggers { cron('TZ=Asia/Kolkata\\n0 9 * * *') }` directly under options
in the Jenkinsfile, save, and run once. Choose one trigger configuration, not both.

## Troubleshooting

| Error | Correction |
|---|---|
| GitException / repository not found | Definition must be Pipeline script; old SCM script is still active if Git fetch appears. |
| Maven clean cannot delete target | Old script is still active if Jenkins invokes Maven. Replace the entire script. |
| Waiting for executor | Online node must have label api-tests and at least one executor. |
| JDK17 not found | Tools name and pipeline tools name must match exactly. |
| Runner JAR missing/inaccessible | Verify RUNNER_JAR and Jenkins service account read access. |
| Readiness 404 or incompatible | Stop old backend; run updated project/profile. |
| Connection refused | Verify backend listening on 127.0.0.1:9090 on the Jenkins agent's machine. |
| Credentials not found | Ensure exact ID/type exists in this job's accessible credential store. |
| HTTP 400 during workbook validation | Check workbook headers and required file manifest. |
| HTTP 429 | Backend queue is full. Wait for queued runs rather than blindly resubmitting. |
| Finished: FAILURE after report archived | Check status.json and reports; the suite may have failed. |

## Production migration

Do not reuse the isolated local-only configuration verbatim on a shared server.
Use a dedicated trusted Jenkins agent, an administrator-controlled runner JAR,
HTTPS backend endpoint, restricted network access and service authentication,
and folder-level authorization. Remove ALLOW_INSECURE_HTTP; runner refuses
plaintext remote endpoints. The current backend uses anonymous session
capabilities, NOT authenticated per-user access. Existing backend logging and
report payloads require review before any multi-user deployment. The React
Jenkins iframe/proxy configuration is unchanged; use the browser's Jenkins URL
directly for this local setup.

## Verification

Runner source compiled using the available Java 21 compiler with source/target
17 (class file version 61). Mock HTTP integration tests executed using the
packaged JAR: readiness, Basic pass/fail, OAuth + attachment, HTTP 400 and
rejection of remote plaintext HTTP. No actual API credentials were used.
Full Spring Boot Maven compilation and actual Windows Jenkins job execution
were not available in the build workspace. Verify those locally as above.

Additionally, the updated RunManager was compiled and exercised in isolation
with substitute Spring/execution collaborators: terminal status waited for report
finalization, and a missing report produced FAILED. This is not a full backend
integration test.
