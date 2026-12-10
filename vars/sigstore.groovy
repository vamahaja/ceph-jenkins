// Global var `sigstore` from the ceph-jenkins shared library.
//
// Keyless signing of built packages with a private Sigstore stack (Fulcio,
// Rekor v2, RFC 3161 TSA, TUF). cosign runs directly on the build agent:
// detached <file>.sigstore.json bundles are generated next to each package and
// report, followed by a signed SHA256SUMS manifest and verification gate.
// Packages are never modified.
//
// Requires the `pipeline-utility-steps` plugin (readJSON / writeJSON / findFiles).

def signPackages(String distro) {
    def outRoot = distros.artifactRoot(distro)

    if (!fileExists(outRoot)) {
        echo "Signing skipped for ${distro}: target directory ${outRoot} does not exist"
        return
    }

    def workDir = prepareWorkDir()

    dir(outRoot) {
        runSigning(outRoot, distros.packageDirs(distro), workDir)
    }
}

// Verifies cosign is installed on the agent, creates the .sigstore work
// directory (config, logs, tuf) and returns its path.
def prepareWorkDir() {
    if (sh(script: 'command -v cosign >/dev/null', returnStatus: true) != 0) {
        error(
            "cosign is required on this agent to sign artifacts; " +
            "rebuild distro agents with deploy/scripts/install-cosign.sh"
        )
    }

    def workDir = "${env.SHARED_WS ?: pwd()}/.sigstore"
    // dir() creates the directory when it does not exist.
    for (String sub : ["config", "logs", "tuf"]) {
        dir("${workDir}/${sub}") {
            echo "Preparing Sigstore directory ${workDir}/${sub}"
        }
    }
    return workDir
}

// Runs in the artifact root of the distro (inside dir(outRoot)).
def runSigning(String outRoot, List dirs, String workDir) {
    // Read SIGSTORE_<NAME>, falling back to the default.
    def signingConfig = cfgValue("SIGNING_CONFIG", "${workDir}/config/signing_config.json")
    def trustedRoot = cfgValue("TRUSTED_ROOT", "${workDir}/config/trusted_root.json")
    def certIdentity = cfgValue("CERT_IDENTITY")
    def certIssuer = cfgValue("CERT_OIDC_ISSUER")
    def jobsStr = cfgValue("JOBS", "4")

    if (!(jobsStr ==~ /[1-9][0-9]*/)) {
        error("SIGSTORE_JOBS must be a positive integer, got '${jobsStr}'")
    }
    int jobs = jobsStr.toInteger()

    def tokenFile = findTokenFile()

    // Identity and issuer used by the verification gate must be configured explicitly
    if (!certIdentity || !certIssuer) {
        error("SIGSTORE_CERT_IDENTITY and SIGSTORE_CERT_OIDC_ISSUER must be set")
    }

    // 1) Trust bootstrap: initialize TUF or verify existing config
    def runEnv = bootstrapTrust(workDir, signingConfig, trustedRoot)

    // 2) Gather payload of files to sign
    def payload = []
    for (String d : dirs + ["sbom"]) {
        if (fileExists(d)) {
            payload << d
        }
    }
    def files = listFiles(paths: payload, notName: "*.sigstore.json")
    if (!files) {
        echo "No packages or reports to sign under ${outRoot}; skipping"
        return
    }

    // 3) Generate SHA256SUMS covering all files (including hermetic/ dependencies).
    // Drop any bundle from a previous run: it would not match the new manifest.
    def manifestDirs = payload + (fileExists("hermetic") ? ["hermetic"] : [])
    sh "rm -f SHA256SUMS.sigstore.json"
    def manifestFiles = listFiles(paths: manifestDirs, notName: "*.sigstore.json")
    writeFile(file: "SHA256SUMS", text: sha256Sums(manifestFiles))
    files << "SHA256SUMS"

    // CA bundle trusted by cosign only (private Sigstore routes); other
    // tools in the build keep the system trust store.
    def caFile = cfgValue("CA_FILE")
    if (caFile) {
        runEnv << "SSL_CERT_FILE=${caFile}".toString()
    }
    runEnv += [
        "SIGNING_CONFIG=${signingConfig}".toString(),
        "TRUSTED_ROOT=${trustedRoot}".toString(),
        "OIDC_TOKEN_FILE=${tokenFile}".toString(),
        "CERT_IDENTITY=${certIdentity}".toString(),
        "CERT_OIDC_ISSUER=${certIssuer}".toString(),
    ]

    withEnv(runEnv) {
        // 4) Bulk signing: packages, SBOM reports, and SHA256SUMS manifest
        echo "Signing build artifacts and SHA256SUMS under ${outRoot}"
        def signResults = parallelRun("sign", files, jobs) { String f -> signOne(f) }

        def signCounts = tally(signResults)
        echo "Signing results - Signed: ${signCounts.ok}  Skipped: ${signCounts.skipped}  Failed: ${signCounts.failed}"
        if (signCounts.failed != 0) {
            error("Artifact signing failed")
        }

        // 5) Verification gate
        echo "Verifying detached Sigstore bundles"
        def bundles = listFiles(paths: ["."], name: "*.sigstore.json")
        def verifyResults = parallelRun("verify", bundles, jobs) { String b -> verifyOne(b) }

        def verifyCounts = tally(verifyResults)
        echo "Verification results - Verified: ${verifyCounts.ok}  Failed: ${verifyCounts.failed}"
        if (verifyCounts.failed != 0 || verifyCounts.ok == 0) {
            error("Bundle verification failed")
        }
    }

    // 6) Manifest check
    sh "sha256sum --quiet -c SHA256SUMS"
    echo "SHA256SUMS verified cleanly against artifact tree"

    // Copy trusted_root.json for consumer distribution
    copyFile(trustedRoot, "sigstore-trust/trusted_root.json")
    echo "Wrote trusted root to sigstore-trust/trusted_root.json"
}

// OIDC token source: SIGSTORE_OIDC_TOKEN_FILE, or a projected k8s/OpenShift
// service account token. Returns the path; errors when none is readable.
def findTokenFile() {
    def tokenFile = env.SIGSTORE_OIDC_TOKEN_FILE ?: ""
    if (!tokenFile) {
        for (String candidate : [
            "/var/run/secrets/tokens/sigstore-token",
            "/var/run/secrets/kubernetes.io/serviceaccount/token",
        ]) {
            if (isReadable(candidate)) {
                tokenFile = candidate
                break
            }
        }
    }
    if (!tokenFile || !isReadable(tokenFile)) {
        error("No readable OIDC token: set SIGSTORE_OIDC_TOKEN_FILE or project a service account token")
    }
    return tokenFile
}

// Trust bootstrap. With SIGSTORE_TUF_MIRROR set, initializes TUF from it,
// copies trusted_root.json to `trustedRoot` and the published signing config
// (endpoints overridden) to `signingConfig`. Otherwise, or when no published
// config exists, a missing signing config is generated from the endpoint
// variables. Errors if either file is still missing. Returns the env entries
// (TUF_ROOT) later cosign runs need.
def bootstrapTrust(String workDir, String signingConfig, String trustedRoot) {
    def tufMirror = cfgValue("TUF_MIRROR")
    def tufRootJson = cfgValue("TUF_ROOT_JSON")
    def fulcioUrl = cfgValue("FULCIO_URL")
    def rekorUrl = cfgValue("REKOR_URL")
    def tsaUrl = cfgValue("TSA_URL")
    def runEnv = []

    if (tufMirror) {
        if (!tufRootJson || !fileExists(tufRootJson)) {
            error("SIGSTORE_TUF_MIRROR is set but SIGSTORE_TUF_ROOT_JSON " +
                  "'${tufRootJson}' is not set or does not exist")
        }
        echo "Initializing TUF root from mirror ${tufMirror}"
        def tufRoot = "${workDir}/tuf"
        runEnv << "TUF_ROOT=${tufRoot}".toString()
        withEnv(runEnv) {
            def status = cosign(
                command: "initialize",
                flags: ["--mirror": tufMirror, "--root": tufRootJson],
            )
            if (status != 0) {
                error("cosign initialize failed")
            }
            def matches = []
            dir(tufRoot) {
                matches = findFiles(glob: "**/trusted_root.json").collect { it.path }
            }
            if (!matches) {
                error("trusted_root.json not found under ${tufRoot} after cosign initialize")
            }
            copyFile("${tufRoot}/${matches[0]}", trustedRoot)
        }

        def listing = curl(tufMirror + "/targets/")
        def scName = listing.find(/[0-9a-f]{128}\.signing_config\.v0\.2\.json/)
        if (scName) {
            def published = curl(tufMirror + "/targets/" + scName)
            writeFile(file: "${workDir}/config/signing_config.published.json", text: published)
            writeFile(file: signingConfig, text: published)
            overrideEndpoints(signingConfig, fulcioUrl, rekorUrl, tsaUrl)
        } else {
            echo "No signing_config found in TUF mirror targets; using existing or endpoint-derived config"
        }
    }

    // Fallback: create signing_config.json from endpoint variables if missing
    if (!isNonEmpty(signingConfig) && fulcioUrl && rekorUrl && tsaUrl) {
        writeJSON(file: signingConfig, pretty: 2, json: [
            version: "0.2",
            fulcioCertificateAuthorityUrls: [[url: fulcioUrl, majorApiVersion: 2]],
            rekorTlogUrls: [[url: rekorUrl, majorApiVersion: 2]],
            timestampAuthorityUrls: [[url: tsaUrl, majorApiVersion: 1]],
        ])
    }

    for (String f : [signingConfig, trustedRoot]) {
        if (!isNonEmpty(f)) {
            error("Missing Sigstore configuration: ${f}")
        }
    }
    return runEnv
}

// Counts per-item exit statuses: 0 -> ok, 3 -> skipped, anything else -> failed.
def tally(Map results) {
    def counts = [ok: 0, skipped: 0, failed: 0]
    for (def status : results.values()) {
        if (status == 0) {
            counts.ok = counts.ok + 1
        } else if (status == 3) {
            counts.skipped = counts.skipped + 1
        } else {
            counts.failed = counts.failed + 1
        }
    }
    return counts
}

// Signs one file into <file>.sigstore.json. Exit status: 0 signed, 3 skipped
// (bundle already present), anything else failed.
def signOne(String f) {
    def out = "${f}.sigstore.json".toString()
    if (isNonEmpty(out)) {
        echo "SKIP ${f}"
        return 3
    }
    def status = cosign(
        command: "sign-blob",
        flags: [
            "--yes": true,
            "--signing-config": env.SIGNING_CONFIG,
            "--trusted-root": env.TRUSTED_ROOT,
            "--bundle": out,
        ],
        target: f,
        tokenFile: env.OIDC_TOKEN_FILE,
    )
    if (status != 0) {
        sh "rm -f ${shq(out)}"
    }
    return status
}

// Verifies one <file>.sigstore.json bundle against its file. Exit status 0 on success.
// SIGSTORE_IGNORE_SCT=true skips the embedded SCT check, needed when the
// private Fulcio runs without a CT log (its certificates carry no SCT).
def verifyOne(String bundle) {
    def f = bundle.replaceAll(/\.sigstore\.json$/, "")
    if (!fileExists(f)) {
        echo "ORPHAN ${bundle}"
        return 1
    }
    return cosign(
        command: "verify-blob",
        flags: [
            "--bundle": bundle,
            "--new-bundle-format": true,
            "--use-signed-timestamps": true,
            "--insecure-ignore-sct": cfgValue("IGNORE_SCT") == "true",
            "--trusted-root": env.TRUSTED_ROOT,
            "--certificate-identity": env.CERT_IDENTITY,
            "--certificate-oidc-issuer": env.CERT_OIDC_ISSUER,
        ],
        target: f,
    )
}

// Returns `sha256sum` output (one "<hash>  <path>" line per file) for the given
// files, sorted by path. Files are hashed in batches to keep command lines short.
def sha256Sums(List files, int batchSize = 200) {
    def sorted = files.collect { it.toString() }.sort()
    def sums = new StringBuilder()
    for (int i = 0; i < sorted.size(); i += batchSize) {
        def batch = new ArrayList(sorted.subList(i, Math.min(i + batchSize, sorted.size())))
        sums << sh(script: "sha256sum -- ${shqAll(batch)}", returnStdout: true)
    }
    return sums.toString()
}

// Builds and runs `cosign <command> [flags] <target>` and returns its exit
// status. `command` is required; `target` is optional (e.g. `initialize` has
// none); `flags` maps a flag name to its
// value (true emits the bare flag, empty values are omitted); `tokenFile` is
// optional and is read into SIGSTORE_ID_TOKEN, which is passed through the
// environment so the token never appears in the command line or the log. All
// values are shell-quoted. cosign output is captured; on failure its last 20
// lines are printed.
// Example: cosign(command: "verify-blob", flags: ["--bundle": b], target: f)
def cosign(Map args) {
    def target = args.target ? args.target.toString() : ""
    def label = target ?: args.command.toString()
    def cmd = "cosign ${args.command}".toString()
    def flags = args.flags ?: [:]
    for (String flag : flags.keySet()) {
        def value = flags[flag]
        if (value == true) {
            cmd += " ${flag}"
        } else if (value) {
            cmd += " ${flag} ${shq(value.toString())}"
        }
    }
    if (target) {
        cmd += " ${shq(target)}"
    }

    def envVars = []
    if (args.tokenFile) {
        if (!fileExists(args.tokenFile.toString())) {
            echo "FAIL ${label} (no token)"
            return 1
        }
        envVars << "SIGSTORE_ID_TOKEN=${readFile(file: args.tokenFile.toString()).trim()}".toString()
    }

    def log = "${pwd(tmp: true)}/cosign-${UUID.randomUUID()}.log".toString()
    int status = 0
    withEnv(envVars) {
        status = sh(returnStatus: true, script: "${cmd} > ${shq(log)} 2>&1")
    }
    def output = fileExists(log) ? readFile(log) : ""
    sh "rm -f ${shq(log)}"

    if (status == 0) {
        echo "OK   ${label}"
    } else {
        def tail = output.trim().readLines().takeRight(20).collect { "  cosign: ${it}" }
        echo (["FAIL ${label}"] + tail).join("\n")
    }
    return status
}

// Rewrites the Fulcio / Rekor / TSA entries of a signing config to the given
// endpoints. An empty URL leaves the published entries untouched.
def overrideEndpoints(String cfgPath, String fulcioUrl, String rekorUrl, String tsaUrl) {
    def rules = [
        [pattern: "(ca|fulcio).*urls", url: fulcioUrl],
        [pattern: "rekor.*urls", url: rekorUrl],
        [pattern: "(tsa|timestamp).*urls", url: tsaUrl],
    ]
    def cfg = readJSON(file: cfgPath, returnPojo: true)
    for (String key : new ArrayList(cfg.keySet())) {
        for (def rule : rules) {
            def entries = cfg[key]
            if (rule.url && entries instanceof List && key.toLowerCase().matches(rule.pattern)) {
                for (def entry : entries) {
                    entry.url = rule.url
                }
            }
        }
    }
    writeJSON(file: cfgPath, json: cfg, pretty: 2)
}

// Runs body(item) for every item on at most `jobs` parallel branches and
// returns [item: result]. Each branch handles every `workers`-th item.
def parallelRun(String label, List items, int jobs, Closure body) {
    def results = [:]
    def branches = [:]
    int workers = Math.min(jobs, items.size())
    for (int w = 0; w < workers; w++) {
        int start = w
        branches["${label} ${w + 1}".toString()] = {
            for (int i = start; i < items.size(); i += workers) {
                def item = items[i]
                results[item] = body(item)
            }
        }
    }
    if (branches) {
        parallel branches
    }
    return results
}

// Recursively lists regular files (not directories) under each of `paths`,
// relative to the current directory, using the `findFiles` step. Only `paths`
// is required; `name` is an optional glob the file name must match and
// `notName` an optional glob to exclude, both matched at any depth.
// Example: listFiles(paths: ["sbom"], notName: "*.sigstore.json")
def listFiles(Map args) {
    def results = []
    for (String p : args.paths) {
        def base = p == "." ? "" : "${p}/"
        def query = [glob: "${base}**/${args.name ?: '*'}".toString()]
        if (args.notName) {
            query.excludes = "**/${args.notName}".toString()
        }
        for (def f : findFiles(query)) {
            if (!f.directory) {
                results << f.path
            }
        }
    }
    return results
}

def cfgValue(String name, String fallback = "") {
    return (env.getProperty("SIGSTORE_" + name) ?: fallback).toString()
}

def isReadable(String path) {
    return sh(script: "test -r ${shq(path)}", returnStatus: true) == 0
}

// True when `path` exists and has content. Only used for small files (signing
// config, bundles), so reading it into memory is fine.
def isNonEmpty(String path) {
    return fileExists(path) && readFile(file: path).length() > 0
}

// Copies a small text file (JSON config) using readFile/writeFile; writeFile
// creates missing parent directories.
def copyFile(String src, String dest) {
    writeFile(file: dest, text: readFile(file: src))
}

// GET `url` with curl and return the body; fails the step on HTTP errors.
def curl(String url) {
    return sh(
        script: "curl -fsSL --connect-timeout 10 --max-time 60 ${shq(url)}",
        returnStdout: true
    )
}

// Single-quote a string for safe use in a shell command line.
def shq(String s) {
    return "'" + s.replace("'", "'\\''") + "'"
}

def shqAll(List items) {
    def quoted = []
    for (def item : items) {
        quoted << shq(item.toString())
    }
    return quoted.join(" ")
}
