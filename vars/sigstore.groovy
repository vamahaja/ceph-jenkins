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
        runSigning(outRoot, distros.packageDirs(distro), workDir, distro)
    }
}

// in-toto predicate type of the commit-metadata attestation on SHA256SUMS.
// SIGSTORE_ATTESTATION_TYPE overrides the default; signer and verifier must
// use the same value.
def attestationType() {
    return cfgValue("ATTESTATION_TYPE", "urn:ceph-jenkins:attestation:release-build:v1")
}

// Commit metadata bound to the SHA256SUMS manifest. SHA1 and CEPH_VERSION are
// set by nix.makeDist; the attestation is meaningless without them. makeDist
// sets SHA1 to "unknown" when `git rev-parse HEAD` fails, so require a real
// 40-hex commit id rather than any non-empty value.
def provenanceFields(String distro) {
    if (!((env.SHA1 ?: "") ==~ /[0-9a-f]{40}/)) {
        error("SHA1 must be a 40-character git commit id for the commit-metadata attestation, got '${env.SHA1}'")
    }
    if (!env.CEPH_VERSION || !params.CEPH_BRANCH) {
        error("CEPH_VERSION and CEPH_BRANCH are required for the commit-metadata attestation")
    }
    return [
        sha1    : env.SHA1,
        branch  : params.CEPH_BRANCH,
        version : env.CEPH_VERSION,
        distro  : distro,
        arch    : distros.config(distro).arch ?: "x86_64",
        repo    : params.CEPH_REPO ?: "",
        buildUrl: env.BUILD_URL ?: "",
    ]
}

// Verifies cosign is installed on the agent and returns the .sigstore work
// directory path (created on first write).
def prepareWorkDir() {
    if (sh(script: 'command -v cosign >/dev/null', returnStatus: true) != 0) {
        error(
            "cosign is required on this agent to sign artifacts; " +
            "rebuild distro agents with deploy/scripts/install-cosign.sh"
        )
    }

    // config/ is created by writeFile and tuf/ by `cosign initialize`.
    return "${env.SHARED_WS ?: pwd()}/.sigstore"
}

// Runs in the artifact root of the distro (inside dir(outRoot)).
def runSigning(String outRoot, List dirs, String workDir, String distro) {
    // Read SIGSTORE_<NAME>, falling back to the default.
    def signingConfig = cfgValue("SIGNING_CONFIG", "${workDir}/config/signing_config.json")
    def trustedRoot = cfgValue("TRUSTED_ROOT", "${workDir}/config/trusted_root.json")
    def certIdentity = cfgValue("CERT_IDENTITY")
    def certIssuer = cfgValue("CERT_OIDC_ISSUER")
    int jobs = jobCount()

    def tokenFile = findTokenFile()

    // Identity and issuer used by the verification gate must be configured explicitly
    if (!certIdentity || !certIssuer) {
        error("SIGSTORE_CERT_IDENTITY and SIGSTORE_CERT_OIDC_ISSUER must be set")
    }

    // CA bundle for private Sigstore routes (cosign + curl during TUF bootstrap).
    // Other tools in the build keep the system trust store.
    def caFile = cfgValue("CA_FILE")

    // 1) Trust bootstrap: initialize TUF or verify existing config
    def runEnv = bootstrapTrust(workDir, signingConfig, trustedRoot, caFile)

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
    // Drop any bundles from a previous run: they would not match the new manifest.
    def manifestDirs = payload + (fileExists("hermetic") ? ["hermetic"] : [])
    sh "rm -f SHA256SUMS.sigstore.json ${attestationBundle()}"
    def manifestFiles = listFiles(paths: manifestDirs, notName: "*.sigstore.json")
    writeFile(file: "SHA256SUMS", text: sha256Sums(manifestFiles))
    files << "SHA256SUMS"

    // Predicate for the commit-metadata attestation on SHA256SUMS. It sits in
    // the artifact root, outside the signed payload directories.
    def provenance = provenanceFields(distro)
    writeJSON(file: predicateFile(), json: provenance, pretty: 2)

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
        echo "Signing results - Signed: ${signCounts.ok}  Failed: ${signCounts.failed}"
        if (signCounts.failed != 0) {
            error("Artifact signing failed")
        }

        // 5) Commit-metadata attestation on the manifest
        echo "Attesting commit metadata for SHA256SUMS"
        if (attestManifest() != 0) {
            error("Commit-metadata attestation failed")
        }

        // 6) Verification gate. The attestation bundle is verified separately
        // (it is not a signature bundle of a sibling file).
        echo "Verifying detached Sigstore bundles"
        def bundles = listFiles(
            paths: ["."], name: "*.sigstore.json", notName: attestationBundle()
        )
        def verifyResults = parallelRun("verify", bundles, jobs) { String b -> verifyOne(b) }

        def verifyCounts = tally(verifyResults)
        echo "Verification results - Verified: ${verifyCounts.ok}  Failed: ${verifyCounts.failed}"
        if (verifyCounts.failed != 0 || verifyCounts.ok == 0) {
            error("Bundle verification failed")
        }

        echo "Verifying commit-metadata attestation"
        if (verifyAttestation(attestationBundle(), "SHA256SUMS", provenance) != 0) {
            error("Attestation verification failed")
        }

        def allBundles = bundles + [attestationBundle()]
        def tlogCount = countTlogEntries(allBundles)
        echo "Transparency log check - Bundles: ${allBundles.size()}  Tlog entries: ${tlogCount}"
    }

    // 7) Manifest check
    sh "sha256sum --quiet -c SHA256SUMS"
    echo "SHA256SUMS verified cleanly against artifact tree"

    // Copy trusted_root.json for consumer distribution
    copyFile(trustedRoot, "sigstore-trust/trusted_root.json")
    echo "Wrote trusted root to sigstore-trust/trusted_root.json"
}

// Number of parallel signing / verification / download branches.
def jobCount() {
    def jobsStr = cfgValue("JOBS", "4")
    if (!(jobsStr ==~ /[1-9][0-9]*/)) {
        error("SIGSTORE_JOBS must be a positive integer, got '${jobsStr}'")
    }
    return jobsStr.toInteger()
}

// Paths listed in a `sha256sum` manifest ("<hash>  <path>" per line).
def manifestPaths(String text) {
    def paths = []
    for (String line : text.readLines()) {
        if (line.trim()) {
            paths << line.replaceFirst(/^[0-9a-f]{64} [ *]/, "")
        }
    }
    return paths
}

// Verifies content downloaded from Pulp (see pulp.downloadPublished) using
// only the downloaded files, the trusted root and the expected signer identity
// and commit metadata of this build:
//   1. the trusted_root.json served by Pulp equals the one this build trusts
//      (TUF mirror or SIGSTORE_TRUSTED_ROOT); verification uses the latter,
//      never a root that was only fetched from the same place as the artifacts
//   2. every published package has a bundle and every bundle has its file
//   3. SHA256SUMS bundle, commit-metadata attestation, then per-file bundles
//   4. sha256sum -c SHA256SUMS over the downloaded packages
// Files listed in SHA256SUMS but not published to Pulp (sbom/, hermetic/, DEB
// source files) are not downloaded; their bundles are counted, not verified.
def verifyPublished(String distro, String downloadDir) {
    def workDir = prepareWorkDir()
    def signingConfig = cfgValue("SIGNING_CONFIG", "${workDir}/config/signing_config.json")
    def trustedRoot = cfgValue("TRUSTED_ROOT", "${workDir}/config/trusted_root.json")
    def certIdentity = cfgValue("CERT_IDENTITY")
    def certIssuer = cfgValue("CERT_OIDC_ISSUER")
    if (!certIdentity || !certIssuer) {
        error("SIGSTORE_CERT_IDENTITY and SIGSTORE_CERT_OIDC_ISSUER must be set")
    }
    int jobs = jobCount()
    def expected = provenanceFields(distro)

    def runEnv = bootstrapTrust(workDir, signingConfig, trustedRoot, cfgValue("CA_FILE"))
    runEnv += [
        "TRUSTED_ROOT=${trustedRoot}".toString(),
        "CERT_IDENTITY=${certIdentity}".toString(),
        "CERT_OIDC_ISSUER=${certIssuer}".toString(),
    ]

    // 1) Trust-root cross-check
    def servedRoot = "${downloadDir}/sigstore-trust/trusted_root.json"
    if (readJSON(file: servedRoot, returnPojo: true) != readJSON(file: trustedRoot, returnPojo: true)) {
        error("trusted_root.json served by Pulp differs from the trusted root of this build")
    }
    echo "trusted_root.json from Pulp matches the trusted root of this build"

    withEnv(runEnv) {
        dir(downloadDir) {
            // 2) Structure: published packages, their bundles, orphan bundles
            def manifest = manifestPaths(readFile("SHA256SUMS"))
            int problems = 0
            for (String path : manifest) {
                if (pulp.isPublishedPackage(distro, path)) {
                    for (String f : [path, "${path}.sigstore.json".toString()]) {
                        if (!fileExists(f)) {
                            echo "MISSING ${f}"
                            problems++
                        }
                    }
                }
            }
            def manifestBundle = "SHA256SUMS.sigstore.json"
            def bundles = []
            int notPublished = 0
            for (String b : listFiles(paths: ["."], name: "*.sigstore.json", notName: attestationBundle())) {
                def subject = b.replaceAll(/\.sigstore\.json$/, "")
                if (b == manifestBundle) {
                    continue
                } else if (!manifest.contains(subject)) {
                    // Not covered by the signed manifest, whether or not the file exists.
                    echo "ORPHAN ${b}"
                    problems++
                } else if (fileExists(subject)) {
                    bundles << b
                } else {
                    notPublished++
                }
            }
            if (problems != 0) {
                error("Downloaded content is incomplete or inconsistent (${problems} problems)")
            }

            // 3) Signatures: manifest, attestation, then per-file bundles
            if (verifyOne(manifestBundle) != 0) {
                error("SHA256SUMS bundle verification failed")
            }
            echo "Verifying commit-metadata attestation"
            if (verifyAttestation(attestationBundle(), "SHA256SUMS", expected) != 0) {
                error("Attestation verification failed")
            }
            def results = parallelRun("verify", bundles, jobs) { String b -> verifyOne(b) }
            def counts = tally(results)
            echo "Verification results - Verified: ${counts.ok}  Failed: ${counts.failed}  " +
                "Not published to Pulp: ${notPublished}"
            if (counts.failed != 0 || counts.ok == 0) {
                error("Bundle verification failed")
            }

            def allBundles = [manifestBundle, attestationBundle()] + bundles
            def tlogCount = countTlogEntries(allBundles)
            echo "Transparency log check - Bundles: ${allBundles.size()}  Tlog entries: ${tlogCount}"

            // 4) Manifest check on what Pulp served
            sh "sha256sum --quiet --ignore-missing -c SHA256SUMS"
            echo "SHA256SUMS verified cleanly against the content downloaded from Pulp"
        }
    }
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
// (TUF_ROOT) later cosign runs need. `caFile` is optional and is passed to
// curl when fetching TUF targets over a private CA.
def bootstrapTrust(String workDir, String signingConfig, String trustedRoot, String caFile = "") {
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
        def initEnv = runEnv.collect()
        if (caFile) {
            initEnv << "SSL_CERT_FILE=${caFile}".toString()
        }
        withEnv(initEnv) {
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

        def listing = curl(tufMirror + "/targets/", caFile)
        def scName = listing.find(/[0-9a-f]{128}\.signing_config\.v0\.2\.json/)
        if (scName) {
            def published = curl(tufMirror + "/targets/" + scName, caFile)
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

// Counts per-item exit statuses: 0 -> ok, anything else -> failed.
def tally(Map results) {
    def counts = [ok: 0, failed: 0]
    for (def status : results.values()) {
        if (status == 0) {
            counts.ok = counts.ok + 1
        } else {
            counts.failed = counts.failed + 1
        }
    }
    return counts
}

// Signs one file into <file>.sigstore.json (always re-signs). Exit status
// 0 on success, non-zero on failure.
def signOne(String f) {
    def out = "${f}.sigstore.json".toString()
    sh "rm -f ${shq(out)}"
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

// Verifies one <file>.sigstore.json bundle against its file and asserts that
// the bundle contains a transparency log entry with an inclusion proof.
// Exit status 0 on success.
// SIGSTORE_IGNORE_SCT=true skips the embedded SCT check, needed when the
// private Fulcio runs without a CT log (its certificates carry no SCT).
def verifyOne(String bundle) {
    def f = bundle.replaceAll(/\.sigstore\.json$/, "")
    if (!fileExists(f)) {
        echo "ORPHAN ${bundle}"
        return 1
    }
    def status = cosign(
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
    if (status != 0) {
        return status
    }
    return checkTlog(bundle)
}

// Bundle holding the signed commit-metadata attestation for SHA256SUMS, and
// the predicate file it is generated from (both in the distro artifact root).
def attestationBundle() {
    return "SHA256SUMS.attestation.sigstore.json"
}

def predicateFile() {
    return "SHA256SUMS.predicate.json"
}

// Attests the commit metadata in predicateFile() against SHA256SUMS into
// attestationBundle(). Exit status 0 on success.
def attestManifest() {
    def out = attestationBundle()
    sh "rm -f ${shq(out)}"
    def status = cosign(
        command: "attest-blob",
        flags: [
            "--yes": true,
            "--signing-config": env.SIGNING_CONFIG,
            "--trusted-root": env.TRUSTED_ROOT,
            "--predicate": predicateFile(),
            "--type": attestationType(),
            "--bundle": out,
        ],
        target: "SHA256SUMS",
        tokenFile: env.OIDC_TOKEN_FILE,
    )
    if (status != 0) {
        sh "rm -f ${shq(out)}"
    }
    return status
}

// Verifies the attestation bundle against `blob` (signature, signer identity,
// subject digest, predicate type), checks that the signed predicate
// carries the expected commit metadata, and asserts that the bundle contains
// a transparency log entry with an inclusion proof. Exit status 0 on success.
def verifyAttestation(String bundle, String blob, Map expected) {
    def status = cosign(
        command: "verify-blob-attestation",
        flags: [
            "--bundle": bundle,
            "--new-bundle-format": true,
            "--type": attestationType(),
            "--use-signed-timestamps": true,
            "--insecure-ignore-sct": cfgValue("IGNORE_SCT") == "true",
            "--trusted-root": env.TRUSTED_ROOT,
            "--certificate-identity": env.CERT_IDENTITY,
            "--certificate-oidc-issuer": env.CERT_OIDC_ISSUER,
        ],
        target: blob,
    )
    if (status != 0) {
        return status
    }
    def predStatus = checkPredicate(bundle, expected)
    if (predStatus != 0) {
        return predStatus
    }
    return checkTlog(bundle)
}

// Reads the in-toto statement from the DSSE envelope of `bundle` (already
// verified by cosign), checks its predicateType is attestationType(), and
// compares its commit-metadata fields with `expected`. The explicit type
// check keeps a validly signed statement of an unrelated type from passing.
def checkPredicate(String bundle, Map expected) {
    def payload = readJSON(file: bundle, returnPojo: true).dsseEnvelope?.payload
    if (!payload) {
        echo "FAIL ${bundle}: no DSSE payload"
        return 1
    }
    def statement = readJSON(
        text: new String(java.util.Base64.getDecoder().decode(payload.toString()), "UTF-8"),
        returnPojo: true
    )
    int mismatches = 0
    if (statement.predicateType?.toString() != attestationType()) {
        echo "FAIL ${bundle}: predicateType='${statement.predicateType}', expected '${attestationType()}'"
        mismatches++
    }
    def predicate = statement.predicate ?: [:]
    for (String key : ["sha1", "branch", "version", "distro", "arch"]) {
        if (predicate[key]?.toString() != expected[key]?.toString()) {
            echo "FAIL ${bundle}: predicate ${key}='${predicate[key]}', expected '${expected[key]}'"
            mismatches++
        }
    }
    return mismatches == 0 ? 0 : 1
}

// Asserts that `bundle` contains at least one transparency log entry with an
// inclusion proof in its verificationMaterial. Rekor v2 embeds the tlog entry
// and inclusion proof directly in the bundle; verifiers validate it offline
// against the trusted root (Rekor v2 has no search-by-hash API).
// Returns 0 on success, 1 on failure.
def checkTlog(String bundle) {
    def entries = tlogEntries(bundle)
    if (!entries) {
        echo "FAIL ${bundle}: missing transparency log entry or inclusion proof"
        return 1
    }
    return 0
}

// Returns the list of transparency log entries with inclusion proofs from
// `bundle`, filtering out entries that lack a proof. Returns an empty list if
// none are present.
def tlogEntries(String bundle) {
    def json = readJSON(file: bundle, returnPojo: true)
    def entries = json?.verificationMaterial?.tlogEntries
    if (!(entries instanceof List) || entries.isEmpty()) {
        return []
    }
    def valid = []
    for (def entry : entries) {
        if (entry instanceof Map && entry.inclusionProof) {
            valid << entry
        }
    }
    return valid
}

// Counts total transparency log entries across a list of bundles.
def countTlogEntries(List bundles) {
    int total = 0
    for (String b : bundles) {
        total += tlogEntries(b).size()
    }
    return total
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
// optional and is read into SIGSTORE_ID_TOKEN inside the shell (never held in
// a Groovy/withEnv string). When a token is used, shell xtrace is disabled for
// the load + cosign section so Jenkins `sh` tracing cannot print the JWT.
// All values are shell-quoted. cosign output is captured; on failure its last
// 20 lines are printed.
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

    def log = "${pwd(tmp: true)}/cosign-${UUID.randomUUID()}.log".toString()
    def script
    if (args.tokenFile) {
        def tokenPath = args.tokenFile.toString()
        if (!fileExists(tokenPath)) {
            echo "FAIL ${label} (no token)"
            return 1
        }
        // Read the JWT in the shell only; keep it out of Groovy/withEnv.
        // set +x around load + cosign so xtrace cannot echo the expanded JWT.
        script = """
            _xtrace_was_on=0
            case "\$-" in *x*) _xtrace_was_on=1;; esac
            { set +x; } 2>/dev/null
            SIGSTORE_ID_TOKEN=\$(tr -d '\\n' < ${shq(tokenPath)})
            export SIGSTORE_ID_TOKEN
            ${cmd} > ${shq(log)} 2>&1
            status=\$?
            unset SIGSTORE_ID_TOKEN
            [ "\$_xtrace_was_on" -eq 1 ] && set -x
            exit \$status
        """.stripIndent().trim()
    } else {
        script = "${cmd} > ${shq(log)} 2>&1"
    }

    int status = sh(returnStatus: true, script: script)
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
// returns [item: result]. Each branch handles every `workers`-th item and
// returns its own map; results are merged after parallel completes so
// branches never mutate a shared map.
def parallelRun(String label, List items, int jobs, Closure body) {
    def branches = [:]
    int workers = Math.min(jobs, items.size())
    for (int w = 0; w < workers; w++) {
        int start = w
        branches["${label} ${w + 1}".toString()] = {
            def partial = [:]
            for (int i = start; i < items.size(); i += workers) {
                def item = items[i]
                partial[item] = body(item)
            }
            return partial
        }
    }
    def results = [:]
    if (branches) {
        def branchResults = parallel branches
        for (def partial : branchResults.values()) {
            if (partial instanceof Map) {
                results.putAll(partial)
            }
        }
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
// When `caFile` is set, curl trusts that CA bundle (private Sigstore mirrors).
def curl(String url, String caFile = "") {
    def caFlag = caFile ? " --cacert ${shq(caFile)}" : ""
    return sh(
        script: "curl -fsSL --connect-timeout 10 --max-time 60${caFlag} ${shq(url)}",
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
