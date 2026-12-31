// Global var `pulp` from the ceph-jenkins shared library.
//
// Groovy port of the Pulp helper scripts (setup_uv.sh, setup_pulp.sh,
// pulp_upload.sh, pulp_container_push.sh). Requires the
// `pipeline-utility-steps` plugin (readJSON, findFiles)
// and the credentials `pulp-credentials` (username/password).

// Single-quote a value for safe use inside an `sh` command line.
def shq(String value) {
    return "'" + value.replace("'", "'\"'\"'") + "'"
}

def log(String message) {
    echo "[pulp] ${message}"
}

// ---------------------------------------------------------------------------
// Client setup (setup_uv.sh, setup_pulp.sh)
// ---------------------------------------------------------------------------

def hasCommand(String name) {
    return sh(script: "command -v ${name}", returnStatus: true) == 0
}

// Install uv via pipx, installing pipx first when missing. uv lands in
// ~/.local/bin, which the later sh steps add to PATH explicitly.
def setupUv() {
    if (!hasCommand("pipx")) {
        if (hasCommand("apt")) {
            sh "sudo apt install -y pipx"
        } else if (hasCommand("dnf")) {
            sh "sudo dnf install -y pipx"
        } else {
            error("pipx is not installed and neither apt nor dnf is available")
        }
    }
    sh "pipx install uv"
}

def setupClient() {
    if (!env.PULP_SERVER_URL) {
        error("PULP_SERVER_URL is not set")
    }

    log("Setting up Pulp client")
    // setup_pulp.sh only sources setup_uv.sh (its main guard keeps setup_uv
    // from running), so uv is expected to exist; install it when missing.
    if (sh(script: localBinScript("command -v uv"), returnStatus: true) != 0) {
        setupUv()
    }

    withCredentials([usernamePassword(
        credentialsId: "pulp-credentials",
        usernameVariable: "PULP_USERNAME",
        passwordVariable: "PULP_PASSWORD"
    )]) {
        log("Installing Pulp client")
        sh(script: localBinScript("uv tool install pulp-cli --with pulp-cli-deb"))

        log("Configuring Pulp client")
        // Single-quoted so the secrets are expanded by the shell, not Groovy.
        pulpRun(
            'config create --base-url "$PULP_SERVER_URL" ' +
            '--username "$PULP_USERNAME" --password "$PULP_PASSWORD" --overwrite'
        )

        log("Checking Pulp client status")
        pulpRun("status")
    }
    log("Pulp client setup complete")
}

// ---------------------------------------------------------------------------
// pulp CLI helpers
// ---------------------------------------------------------------------------

// Prefix a command with ~/.local/bin on PATH (where pipx/uv install tools).
def localBinScript(String command) {
    return "export PATH=\"\$HOME/.local/bin:\$PATH\"\n${command}"
}

def pulpScript(String args) {
    return localBinScript("pulp ${args}")
}

// Run pulp; fail the build on a non-zero exit.
def pulpRun(String args) {
    sh(script: pulpScript(args))
}

// Run pulp and return stdout (stderr, where pulp prints progress, is excluded).
def pulpOut(String args) {
    return sh(script: pulpScript(args), returnStdout: true).trim()
}

// Run pulp and return its exit status.
def pulpStatus(String args) {
    return sh(script: pulpScript(args), returnStatus: true)
}

// Run pulp, redirecting stdout to a file; returns [status:, out:].
// Used where the script tolerates failure (it logs and moves on).
def pulpCapture(String args) {
    def outFile = "${pwd(tmp: true)}/pulp_stdout.out"
    def status = pulpStatus("${args} > ${shq(outFile)}")
    def out = fileExists(outFile) ? readFile(outFile).trim() : ""
    return [status: status, out: out]
}

def parseJson(String text) {
    return readJSON(text: text, returnPojo: true)
}

// ---------------------------------------------------------------------------
// Upload and publish (pulp_upload.sh)
// ---------------------------------------------------------------------------

def pulpProject() {
    return "ceph"
}

// Number of repository versions to retain. The purge-policy file used by the
// shell version is not part of this library; override via the environment.
def repoVersionsToRetain() {
    return env.PULP_REPO_VERSIONS_TO_RETAIN ?: "5"
}

def shortSha(String sha1) {
    return sha1.length() > 8 ? sha1.substring(sha1.length() - 8) : sha1
}

// Metadata labels used by Shaman for discovery.
def distributionLabels(Map ctx, String repoArch, String packageVersion) {
    def labels = [
        project       : pulpProject(),
        version       : packageVersion,
        ref           : ctx.branch,
        branch        : ctx.branch,
        arch          : repoArch,
        sha1          : ctx.sha1,
        distro        : ctx.distro,
        distro_version: ctx.distroVersion,
        flavors       : ctx.flavor,
    ]
    // Tells the signature distribution apart from the package ones.
    if (ctx.pkgType == "file") {
        labels.content = "signatures"
    }
    return labels
}

// Create the Pulp repository if it does not exist yet.
def createRepository(Map ctx, String repoName, String repoArch, String packageVersion) {
    log("Checking if Pulp repository ${repoName} already exists")
    if (pulpStatus("${ctx.pkgType} repository show --name ${shq(repoName)} > /dev/null 2>&1") == 0) {
        log("WARNING: Pulp repository ${repoName} already exists")
        return
    }

    def labels = distributionLabels(ctx, repoArch, packageVersion)
    def labelsJson = groovy.json.JsonOutput.toJson(labels)
    def retain = repoVersionsToRetain()

    log("Creating Pulp repository ${repoName} (pkgType=${ctx.pkgType})")
    if (ctx.pkgType == "rpm") {
        pulpRun(
            "rpm repository create --name ${shq(repoName)} --no-autopublish " +
            "--retain-repo-versions ${shq(retain)} --labels ${shq(labelsJson)}"
        )
    } else if (ctx.pkgType == "deb") {
        pulpRun(
            "deb repository create --name ${shq(repoName)} " +
            "--retain-repo-versions ${shq(retain)}"
        )
        log("Setting repository labels: ${labelsJson}")
        labels.each { key, value ->
            pulpRun(
                "deb repository label set --repository ${shq(repoName)} " +
                "--key ${shq(key)} --value ${shq(value)}"
            )
        }
    } else if (ctx.pkgType == "file") {
        pulpRun(
            "file repository create --name ${shq(repoName)} --no-autopublish " +
            "--retain-repo-versions ${shq(retain)} --labels ${shq(labelsJson)}"
        )
    } else {
        error("Unsupported pkgType='${ctx.pkgType}'")
    }
    log("Pulp repository ${repoName} created")
}

// Content UUID is the last segment of .prn in the JSON object that pulp prints
// after its progress output. Returns null if it cannot be parsed.
def parseUploadUuid(String uploadOutput) {
    def lines = uploadOutput.readLines()
    def start = -1
    for (int i = 0; i < lines.size(); i++) {
        if (lines[i].startsWith("{")) {
            start = i
        }
    }
    if (start < 0) {
        log("ERROR: No JSON found in pulp upload output")
        return null
    }
    def prn = null
    try {
        prn = parseJson(lines.drop(start).join("\n")).prn
    } catch (Exception e) {
        prn = null
    }
    if (!prn) {
        log("ERROR: Failed to parse pulp upload UUID from output")
        return null
    }
    return prn.tokenize(":").last()
}

// Upload a single package; returns its content UUID, or null on failure.
def uploadPackage(String pkgType, String repoName, String file) {
    def outFile = "${pwd(tmp: true)}/pulp_upload.out"
    def extra = pkgType == "rpm" ? " --no-publish" : ""
    def status = pulpStatus(
        "${pkgType} content -t package upload --repository ${shq(repoName)} " +
        "--file ${shq(file)}${extra} > ${shq(outFile)} 2>&1"
    )
    def output = fileExists(outFile) ? readFile(outFile) : ""
    if (status != 0) {
        log("WARNING: Failed to upload ${file} to ${repoName}")
        return null
    }
    def uuid = parseUploadUuid(output)
    if (!uuid) {
        log("WARNING: Failed to parse upload UUID for ${file}")
    }
    return uuid
}

def uploadFiles(String pkgType, String repoName, List files) {
    def uuids = []
    for (file in files) {
        def uuid = uploadPackage(pkgType, repoName, file)
        if (!uuid) {
            return null
        }
        uuids << uuid
    }
    return uuids ? uuids : null
}

// Discover and upload RPMs; returns UUIDs, or null on failure / none found.
def uploadRpms(String rpmDir, String repoName) {
    log("Discovering RPM artifacts under ${rpmDir}")
    if (!fileExists(rpmDir)) {
        log("Finished RPM uploads (repository=${repoName})")
        return null
    }
    def files = []
    dir(rpmDir) {
        files = findFiles(glob: "**/*.rpm").collect { "${rpmDir}/${it.path}".toString() }
    }
    def uuids = uploadFiles("rpm", repoName, files)
    log("Finished RPM uploads (repository=${repoName})")
    return uuids
}

// Discover and upload .deb packages (<arch> and all); de-duplicated by name.
def uploadDebs(String debDir, String repoName, String arch) {
    def debArch = arch
    if (arch == "x86_64") {
        debArch = "amd64"
    } else if (arch == "aarch64") {
        debArch = "arm64"
    }

    log("Discovering .deb packages (${debArch} and all) under ${debDir}")
    if (!fileExists(debDir)) {
        error("DEB directory not found: ${debDir}")
    }
    def found = []
    dir(debDir) {
        found = (
            findFiles(glob: "**/*${debArch}.deb").toList() +
            findFiles(glob: "**/*all.deb").toList()
        ).collect { "${debDir}/${it.path}".toString() }
    }

    def seen = [:]
    def files = []
    for (path in found) {
        def name = path.substring(path.lastIndexOf("/") + 1)
        if (!seen[name]) {
            seen[name] = true
            files << path
        }
    }
    def uuids = uploadFiles("deb", repoName, files)
    log("Finished DEB uploads (repository=${repoName}, count=${files.size()})")
    return uuids
}

// Prefers pool/main (APT pool layout), then WORKDIR, then the deb tree root.
def resolveDebUploadDir(String debTree) {
    def poolMain = "${debTree}/pool/main"
    if (fileExists(poolMain)) {
        log("Using APT pool layout under ${poolMain}")
        return poolMain
    }
    def workdir = "${debTree}/WORKDIR"
    if (fileExists(workdir)) {
        log("pool/main not found; falling back to ${workdir}")
        return workdir
    }
    log("WARNING: no pool/main or WORKDIR under ${debTree}; searching ${debTree}")
    return debTree
}

def addUploadedPackagesToRepository(String pkgType, String repoName, List uuids) {
    log("Adding ${pkgType.toUpperCase()} content to repository ${repoName}")
    def items = uuids.collect {
        '{"pulp_href":"/pulp/api/v3/content/' + pkgType + '/packages/' + it + '/"}'
    }
    def addContent = "[" + items.join(",") + "]"
    pulpRun(
        "${pkgType} repository content modify --repository ${shq(repoName)} " +
        "--add-content ${shq(addContent)}"
    )
}

// Create a publication and distribution, then apply metadata labels.
// Returns true on success, false when a failure was logged and skipped.
def publishDistribution(
    Map ctx, String repoName, String repoEndpoint, String repoArch, String packageVersion
) {
    def pkgType = ctx.pkgType
    def pubArgs
    def lookupFlag
    // `label set` selects the distribution with --distribution for file as well.
    def labelFlag
    if (pkgType == "rpm") {
        pubArgs = "rpm publication create --repository ${shq(repoName)}"
        lookupFlag = "--distribution"
        labelFlag = lookupFlag
    } else if (pkgType == "deb") {
        pubArgs = "deb publication create --repository ${shq(repoName)} " +
            "--simple --no-structured"
        lookupFlag = "--name"
        labelFlag = lookupFlag
    } else if (pkgType == "file") {
        pubArgs = "file publication create --repository ${shq(repoName)}"
        lookupFlag = "--name"
        labelFlag = "--distribution"
    } else {
        error("Unsupported pkgType='${pkgType}'")
    }

    // Like the shell version, publication/distribution failures are logged
    // and skip this repository instead of aborting the whole run.
    def pub = pulpCapture(pubArgs)
    def pubHref = (pub.status == 0 && pub.out.startsWith("{")) \
        ? parseJson(pub.out).pulp_href : null
    if (!pubHref) {
        log("ERROR: Failed to create ${pkgType} publication")
        return false
    }
    log("Created ${pkgType} publication: ${pubHref}")

    def distNameStr = "dist-${repoName}-${shortSha(ctx.sha1)}"

    log("Checking if Pulp distribution ${distNameStr} already exists")
    if (pulpStatus("${pkgType} distribution show ${lookupFlag} ${shq(distNameStr)} > /dev/null 2>&1") == 0) {
        log("Pulp distribution ${distNameStr} already exists; deleting")
        if (pulpStatus("${pkgType} distribution destroy ${lookupFlag} ${shq(distNameStr)}") != 0) {
            log("ERROR: Failed to delete existing ${pkgType} distribution")
            return false
        }
    }

    // A distribution created before FLAVOR was part of the naming scheme may
    // still own this base_path under a different name; base_paths are unique
    // in Pulp, so it has to be removed before the new one is created.
    def listed = pulpCapture(
        "${pkgType} distribution list --base-path ${shq(repoEndpoint)} 2>/dev/null"
    )
    def staleDist = null
    if (listed.status == 0 && listed.out.startsWith("[")) {
        def existing = parseJson(listed.out)
        if (existing) {
            staleDist = existing[0]?.name
        }
    }
    if (staleDist && staleDist != distNameStr) {
        log("Distribution ${staleDist} owns base_path ${repoEndpoint}; deleting")
        if (pulpStatus("${pkgType} distribution destroy ${lookupFlag} ${shq(staleDist)}") != 0) {
            log("ERROR: Failed to delete ${pkgType} distribution ${staleDist}")
            return false
        }
    }

    log("Creating distribution ${distNameStr} with base_path=${repoEndpoint}")
    if (pulpStatus(
            "${pkgType} distribution create --name ${shq(distNameStr)} " +
            "--base-path ${shq(repoEndpoint)} --publication ${shq(pubHref)}"
        ) != 0) {
        log("ERROR: Failed to create ${pkgType} distribution")
        return false
    }

    def labels = distributionLabels(ctx, repoArch, packageVersion)
    log("Setting distribution labels: ${labels}")
    labels.each { key, value ->
        pulpRun(
            "${pkgType} distribution label set ${labelFlag} ${shq(distNameStr)} " +
            "--key ${shq(key)} --value ${shq(value)}"
        )
    }

    log("Pulp upload and distribution publish completed (repository=${repoName})")
    return true
}

// Create repo, upload packages from `dirPath`, attach and publish.
def publishRepoArtifacts(
    Map ctx, String dirPath, String repoSuffix, String repoArch,
    String endpointSuffix, String packageVersion
) {
    def repoName = "${ctx.repoBase}-${repoSuffix}"
    createRepository(ctx, repoName, repoArch, packageVersion)

    log("Uploading ${repoArch} packages to ${repoName}")
    def uuids = ctx.pkgType == "rpm" \
        ? uploadRpms(dirPath, repoName) \
        : uploadDebs(dirPath, repoName, ctx.arch)
    if (!uuids) {
        log("WARNING: ${repoArch} upload failed; skipping content modification " +
            "and publication for ${repoName}")
        return
    }

    addUploadedPackagesToRepository(ctx.pkgType, repoName, uuids)
    publishDistribution(
        ctx, repoName, "${ctx.endpointBase}/${endpointSuffix}", repoArch, packageVersion
    )
}

// "<Version>-<Release>" from ceph.spec (Release truncated at the first '%').
def rpmPackageVersion(String specPath) {
    def lines = readFile(specPath).readLines()
    def versionLine = lines.find { it.startsWith("Version:") }
    def releaseLine = lines.find { it.startsWith("Release:") }
    if (!versionLine || !releaseLine) {
        error("Version/Release not found in ${specPath}")
    }
    def version = versionLine.substring("Version:".length()).trim()
    def release = releaseLine.substring("Release:".length()).trim().split("%")[0]
    return "${version}-${release}"
}

def findSpec() {
    def candidates = []
    if (env.CEPH_DIR) {
        candidates << "${env.CEPH_DIR}/ceph.spec"
        candidates << "${env.CEPH_DIR}/dist/ceph.spec"
    }
    def spec = candidates.find { fileExists(it) }
    if (!spec) {
        error("ceph.spec not found under CEPH_DIR (${env.CEPH_DIR})")
    }
    return spec
}

// Naming context shared by publishing and the post-publish download: package
// type, labels, repository base name and distribution endpoint base.
def distroContext(String distro, String flavor = "default") {
    if (!params.CEPH_BRANCH || !env.SHA1) {
        error("Pulp context requires CEPH_BRANCH and SHA1")
    }

    def cfg = distros.config(distro)
    def pkgType = cfg.kind
    if (pkgType != "rpm" && pkgType != "deb") {
        error("Unknown artifact kind '${pkgType}' for DISTRO='${distro}'")
    }

    // Ubuntu repositories are named after the codename, other distros after
    // the numeric version.
    def osVersionLabel = "${cfg.version}"
    def ctx = [
        branch       : params.CEPH_BRANCH,
        sha1         : env.SHA1,
        flavor       : flavor ?: "default",
        pkgType      : pkgType,
        distro       : cfg.name,
        distroVersion: pkgType == "deb" ? distros.ubuntuVersion(cfg.version) : osVersionLabel,
        arch         : cfg.arch ?: "x86_64",
    ]
    // FLAVOR is part of the repository name so that default and debug builds
    // of the same branch/sha1 do not share repositories.
    ctx.repoBase = "${pulpProject()}-${ctx.branch}-${cfg.name}-${osVersionLabel}-${ctx.flavor}"
    ctx.endpointBase = "repos/${pulpProject()}/${ctx.branch}/${ctx.sha1}/${cfg.name}" +
        "/${osVersionLabel}/flavors/${ctx.flavor}"
    return ctx
}

// Upload and publish a distro's artifacts from ARTIFACTS_DIR to Pulp.
// With `signatures`, the Sigstore signature material is also published (see
// publishSignatures). Returns [packageManagerVersion:, repoApiUrl:,
// signatureBaseUrl:]; signatureBaseUrl is the content URL of the signature
// distribution, or null when signatures were not requested or their upload
// failed.
def publishDistroArtifacts(
    String distro, String flavor = "default", boolean signatures = false
) {
    def cfg = distros.config(distro)
    def ctx = distroContext(distro, flavor)
    def pkgType = ctx.pkgType

    setupClient()

    def packageVersion
    def primaryRepo
    if (pkgType == "rpm") {
        packageVersion = rpmPackageVersion(findSpec())
        log("Package version label (RPM): ${packageVersion}")

        // Same order as the shell version; a repository is created for each
        // kind, and a missing directory is a skipped (warned) upload.
        def root = distros.artifactRoot(distro)
        def kinds = [
            [dir: "SRPMS", suffix: "source", arch: "source", endpoint: "SRPMS"],
            [dir: "noarch", suffix: "noarch", arch: "noarch", endpoint: "noarch"],
            [dir: "aarch64", suffix: "aarch64", arch: "aarch64", endpoint: "aarch64"],
            [dir: "x86_64", suffix: "x86_64", arch: "x86_64", endpoint: "x86_64"],
        ]
        for (kind in kinds) {
            publishRepoArtifacts(
                ctx, "${root}/${kind.dir}", kind.suffix, kind.arch, kind.endpoint,
                packageVersion
            )
        }
        // rpm repositories are named after the rpm arch (aarch64), not arm64.
        primaryRepo = "${ctx.repoBase}-${ctx.arch == 'arm64' ? 'aarch64' : ctx.arch}"
    } else {
        def version = env.VERSION ?: env.CEPH_VERSION
        if (!version) {
            error("VERSION is required to publish DEB packages")
        }
        packageVersion = "${version}-1${cfg.version}"

        def debTree = "${distros.artifactRoot(distro)}/${ctx.arch}"
        if (!fileExists(debTree)) {
            error("DEB artifacts not found at ${debTree}")
        }
        publishRepoArtifacts(
            ctx, resolveDebUploadDir(debTree), ctx.arch, ctx.arch, ctx.arch, packageVersion
        )
        primaryRepo = "${ctx.repoBase}-${ctx.arch}"
    }

    def signatureBaseUrl = null
    if (signatures) {
        signatureBaseUrl = publishSignatures(
            ctx, distros.artifactRoot(distro), packageVersion
        )
    }

    // Hand off repo metadata to the shaman notify step, which runs as a
    // separate process. Both values end up in the repo record's extra
    // metadata; the repository's API href must NOT become the record's
    // chacra_url (shaman's dedup key) because it is branch-scoped and reused
    // across sha1s. See notify_shaman_pulp_repo.sh.
    def repoHref = parseJson(
        pulpOut("${pkgType} repository show --name ${shq(primaryRepo)}")
    ).pulp_href
    def repoInfo = "PACKAGE_MANAGER_VERSION=${shq(packageVersion)}\n" +
        "PULP_REPO_API_URL=${shq(env.PULP_SERVER_URL + repoHref)}\n"
    writeFile(file: "pulp_repo_info", text: repoInfo)
    return [
        packageManagerVersion: packageVersion,
        repoApiUrl           : "${env.PULP_SERVER_URL}${repoHref}",
        signatureBaseUrl     : signatureBaseUrl,
    ]
}

// ---------------------------------------------------------------------------
// Signature material (generic file content)
// ---------------------------------------------------------------------------

// Files published to the signature distribution, relative to `root`: every
// *.sigstore.json bundle, SHA256SUMS, its predicate and the trusted root.
// Returns null (and logs) when a required file is missing.
def signatureFiles(String root) {
    def files = []
    dir(root) {
        files = sigstore.listFiles(paths: ["."], name: "*.sigstore.json")
        def extra = ["SHA256SUMS", sigstore.predicateFile(), "sigstore-trust/trusted_root.json"]
        files += extra.findAll { fileExists(it) }

        def required = [
            "SHA256SUMS",
            "SHA256SUMS.sigstore.json",
            sigstore.attestationBundle(),
            "sigstore-trust/trusted_root.json",
        ]
        def missing = required.findAll { !files.contains(it) }
        if (missing) {
            log("ERROR: signature files missing under ${root}: ${missing}")
            files = null
        }
    }
    return files
}

// Upload one file as generic file content under its relative path. Returns
// [sha256:, relative_path:] for repository content modify, or null on failure.
def uploadFileContent(String root, String relativePath) {
    def res = pulpCapture(
        "file content upload --relative-path ${shq(relativePath)} " +
        "--file ${shq(root + '/' + relativePath)}"
    )
    if (res.status != 0 || !res.out.startsWith("{")) {
        log("WARNING: Failed to upload ${relativePath}")
        return null
    }
    def content = parseJson(res.out)
    if (!content.sha256 || !content.relative_path) {
        log("WARNING: Unexpected upload output for ${relativePath}")
        return null
    }
    return [sha256: content.sha256, relative_path: content.relative_path]
}

// Publish the signature material of a distro as a Pulp `file` repository,
// publication and distribution next to the package distributions
// (<endpointBase>/signatures), preserving relative paths. Like the package
// publish, failures are logged and skipped; returns the content URL of the
// distribution, or null on failure so the download stage can fail on it.
def publishSignatures(Map ctx, String root, String packageVersion) {
    def files = signatureFiles(root)
    if (!files) {
        return null
    }

    def sigCtx = ctx + [pkgType: "file"]
    def repoName = "${ctx.repoBase}-signatures"
    def endpoint = "${ctx.endpointBase}/signatures"
    createRepository(sigCtx, repoName, ctx.arch, packageVersion)

    log("Uploading ${files.size()} signature files to ${repoName}")
    def entries = []
    for (file in files) {
        def entry = uploadFileContent(root, file)
        if (!entry) {
            log("WARNING: signature upload failed; skipping publication for ${repoName}")
            return null
        }
        entries << entry
    }

    // --base-version 0 starts from an empty repository version, so the
    // publication holds exactly this build's files (the repository is shared
    // by every sha1 of the branch). The list goes in a file because it can
    // exceed the maximum argument length.
    def entriesFile = "${pwd(tmp: true)}/pulp_signature_content.json"
    writeFile(file: entriesFile, text: groovy.json.JsonOutput.toJson(entries))
    if (pulpStatus(
            "file repository content modify --repository ${shq(repoName)} " +
            "--base-version 0 --add-content ${shq('@' + entriesFile)}"
        ) != 0) {
        log("ERROR: Failed to add signature content to ${repoName}")
        return null
    }

    if (!publishDistribution(sigCtx, repoName, endpoint, ctx.arch, packageVersion)) {
        return null
    }
    return "${env.PULP_SERVER_URL}/pulp/content/${endpoint}/"
}

// ---------------------------------------------------------------------------
// Download of published content
// ---------------------------------------------------------------------------

// True when publishDistroArtifacts uploads `path` (relative to the artifact
// root) as a package. Reports (sbom/), hermetic/ and DEB source files
// (.dsc, .changes) are signed or listed in SHA256SUMS but never reach Pulp.
def isPublishedPackage(String distro, String path) {
    def cfg = distros.config(distro)
    if (cfg.kind == "rpm") {
        if (!path.endsWith(".rpm")) {
            return false
        }
        for (String dirName : ["SRPMS", "noarch", "aarch64", "x86_64"]) {
            if (path.startsWith("${dirName}/")) {
                return true
            }
        }
        return false
    }
    def arch = cfg.arch ?: "x86_64"
    def debArch = arch == "x86_64" ? "amd64" : (arch == "aarch64" ? "arm64" : arch)
    return path.startsWith("${arch}/") &&
        (path.endsWith("${debArch}.deb") || path.endsWith("all.deb"))
}

// curl options for Pulp content: TLS validation stays on, with timeouts and
// the optional SIGSTORE_CA_FILE bundle (--cacert replaces the system store).
def curlFlags(String caFile, int maxTime) {
    def caFlag = caFile ? " --cacert ${shq(caFile)}" : ""
    return "-fsSL --connect-timeout 10 --max-time ${maxTime}${caFlag}"
}

def fetchText(String url, String caFile) {
    return sh(script: "curl ${curlFlags(caFile, 60)} ${shq(url)}", returnStdout: true)
}

// Download `url` to `dest`; a failed or empty download leaves no file.
// Returns the exit status.
def downloadFile(String url, String dest, String caFile) {
    def d = shq(dest)
    def status = sh(
        returnStatus: true,
        script: "mkdir -p \"\$(dirname ${d})\" && " +
            "curl ${curlFlags(caFile, 3600)} -o ${d} ${shq(url)} && test -s ${d} " +
            "|| { rm -f ${d}; exit 1; }"
    )
    if (status != 0) {
        echo "FAIL download ${url}"
    }
    return status
}

// Downloads [relative path: url] into `dest` on parallel branches; fails the
// build on any failed download.
def downloadAll(Map urls, String dest, String caFile, int jobs) {
    def paths = []
    for (String p : urls.keySet()) {
        paths << p
    }
    def results = sigstore.parallelRun("download", paths, jobs) { String p ->
        downloadFile(urls[p], "${dest}/${p}".toString(), caFile)
    }
    def counts = sigstore.tally(results)
    log("Downloaded ${counts.ok} files, failed ${counts.failed}")
    if (counts.failed != 0 || counts.ok == 0) {
        error("Pulp download failed")
    }
}

// Maps file name -> URL for every file under `baseUrl`, following the HTML
// directory listings Pulp serves (so the repository layout of the package
// distribution does not matter). repodata/ and dists/ only hold metadata.
def listContent(String baseUrl, String caFile) {
    def files = [:]
    def pending = [baseUrl]
    while (pending) {
        def url = pending.remove(0)
        for (String anchor : fetchText(url, caFile).findAll(/href="[^"]+"/)) {
            def href = anchor.substring(6, anchor.length() - 1)
            if (href.startsWith("/") || href.startsWith(".") || href.contains(":") ||
                    href.contains("?") || href.contains("#")) {
                continue
            }
            if (href.endsWith("/")) {
                if (href != "repodata/" && href != "dists/") {
                    pending << (url + href).toString()
                }
            } else {
                files[href] = (url + href).toString()
            }
        }
    }
    return files
}

// Relative paths from Pulp must stay inside the download directory.
def isSafePath(String path) {
    return path && !path.startsWith("/") && !path.split("/").contains("..")
}

// Downloads, using only Pulp URLs, what Pulp serves for a published distro
// into a fresh directory next to (not inside) the artifact tree: the signature
// set listed in the signature distribution's PULP_MANIFEST, then every package
// listed in the downloaded SHA256SUMS that publishDistroArtifacts uploads
// (see isPublishedPackage). A missing item, HTTP error or empty file fails.
// `signatureBaseUrl` is the value returned by publishDistroArtifacts; null
// means the signature upload failed. Returns the download directory.
def downloadPublished(String distro, String signatureBaseUrl, String flavor = "default") {
    if (!signatureBaseUrl) {
        error("No signature distribution for ${distro}: the signature upload to Pulp failed")
    }
    if (!env.PULP_SERVER_URL) {
        error("PULP_SERVER_URL is not set")
    }
    def ctx = distroContext(distro, flavor)
    def caFile = sigstore.cfgValue("CA_FILE")
    int jobs = sigstore.jobCount()
    def dest = "${env.SHARED_WS ?: pwd()}/.pulp-download".toString()
    sh "rm -rf ${shq(dest)} && mkdir -p ${shq(dest)}"

    // 1) Signature set: exactly the files of the signature publication.
    def sigBase = signatureBaseUrl.endsWith("/") ? signatureBaseUrl : signatureBaseUrl + "/"
    log("Downloading signature material from ${sigBase}")
    def sigUrls = [:]
    for (String line : fetchText(sigBase + "PULP_MANIFEST", caFile).readLines()) {
        def path = line.trim() ? line.trim().split(",")[0] : ""
        if (!path) {
            continue
        }
        if (!isSafePath(path)) {
            error("Unsafe path in PULP_MANIFEST: ${path}")
        }
        sigUrls[path] = (sigBase + path).toString()
    }
    def required = [
        "SHA256SUMS",
        "SHA256SUMS.sigstore.json",
        sigstore.attestationBundle(),
        "sigstore-trust/trusted_root.json",
    ]
    def missing = required.findAll { !sigUrls.containsKey(it) }
    if (missing) {
        error("Signature distribution lacks required files: ${missing}")
    }
    downloadAll(sigUrls, dest, caFile, jobs)

    // 2) Packages named by the downloaded manifest, from the package
    // distributions (<endpointBase>/<SRPMS|noarch|aarch64|x86_64|arch>/).
    def packages = []
    for (String path : sigstore.manifestPaths(readFile("${dest}/SHA256SUMS"))) {
        if (!isSafePath(path)) {
            error("Unsafe path in SHA256SUMS: ${path}")
        }
        if (isPublishedPackage(distro, path)) {
            packages << path
        }
    }
    if (!packages) {
        error("SHA256SUMS lists no package published to Pulp for ${distro}")
    }
    log("Downloading ${packages.size()} packages")

    def contentBase = "${env.PULP_SERVER_URL}/pulp/content/${ctx.endpointBase}"
    def listings = [:]
    def pkgUrls = [:]
    def absent = []
    for (String path : packages) {
        def dirName = path.substring(0, path.indexOf("/"))
        if (!listings.containsKey(dirName)) {
            listings[dirName] = listContent("${contentBase}/${dirName}/".toString(), caFile)
        }
        def url = listings[dirName][path.substring(path.lastIndexOf("/") + 1)]
        if (url) {
            pkgUrls[path] = url
        } else {
            absent << path
        }
    }
    if (absent) {
        error("${absent.size()} packages in SHA256SUMS are not served by Pulp, " +
            "for example: ${absent.take(10)}")
    }
    downloadAll(pkgUrls, dest, caFile, jobs)
    return dest
}

// Pulp RPM content URL used as yum baseurl when building container images.
def contentRepoUrl(
    String branch = null,
    String sha1 = null,
    String distro = null,
    String distroVersion = null,
    String flavor = null
) {
    def b = branch ?: params.CEPH_BRANCH
    def s = sha1 ?: env.SHA1
    def d = distro ?: env.DISTRO ?: env.DIST
    def v = distroVersion ?: env.RELEASE ?: env.DIST_VERSION
    def f = flavor ?: (params.FLAVOR ?: "default")

    if (!env.PULP_SERVER_URL) {
        error("PULP_SERVER_URL is not set")
    }
    if (!b || !s || !d || !v) {
        error("contentRepoUrl requires branch, sha1, distro, and distroVersion")
    }

    return "${env.PULP_SERVER_URL}/pulp/content/repos/ceph/${b}/${s}/${d}/${v}/flavors/${f}/"
}

// ---------------------------------------------------------------------------
// Container push (pulp_container_push.sh)
// ---------------------------------------------------------------------------

// Strip the scheme (and trailing slash) from a registry URL for image refs.
def registryHostFromUrl(String url) {
    return url.replaceFirst("/+\$", "")
        .replaceFirst("^https://", "")
        .replaceFirst("^http://", "")
}

// Find the local dev container image: <CONTAINER_REPO_HOSTNAME>/
// <CONTAINER_REPO_ORGANIZATION>/ceph:<tag containing SHA1>.
def findLocalContainerImage(String sha1) {
    def host = env.CONTAINER_REPO_HOSTNAME
    def org = env.CONTAINER_REPO_ORGANIZATION
    if (!host || !org) {
        error("CONTAINER_REPO_HOSTNAME and CONTAINER_REPO_ORGANIZATION are required")
    }
    def repoPath = "${host}/${org}/ceph"
    def images = sh(
        script: "sudo podman images --format '{{.Repository}}:{{.Tag}}'",
        returnStdout: true
    ).trim().readLines()

    def image = images.find { it.startsWith("${repoPath}:") && it.contains(sha1) }
    if (!image) {
        log("ERROR: No local container image found for ${repoPath}:*${sha1}*")
        log("Images matching ${org}/ceph: ${images.findAll { it.contains("${org}/ceph") }}")
        error("No local container image found for ${repoPath}:*${sha1}*")
    }
    return image
}

// Push a locally built container image to the Pulp container registry as
// <registry>/<basePath>/ceph:<SHA1>-<image arch>.
// `sourceImage` defaults to the local image found by findLocalContainerImage.
def publishImage(String sourceImage = null, String basePath = null) {
    def sha1 = env.SHA1
    def branch = params.CEPH_BRANCH
    def flavor = params.FLAVOR ?: "default"
    if (!sha1 || !branch || !env.ARCH) {
        error("publishImage requires SHA1, CEPH_BRANCH, and ARCH")
    }
    def serverUrl = env.PULP_SERVER_URL
    if (!serverUrl) {
        error("PULP_SERVER_URL is not set")
    }
    def registryBasePath = basePath ?: (env.PULP_REGISTRY_BASE_PATH ?: "ceph-ci")
    def tlsVerify = env.PULP_REGISTRY_TLS_VERIFY ?: "true"

    def source = sourceImage ?: findLocalContainerImage(sha1)
    log("Source image: ${source}")

    def imageArch = sh(
        script: "sudo podman inspect --format '{{.Architecture}}' ${shq(source)}",
        returnStdout: true
    ).trim()
    def dest = "${registryHostFromUrl(serverUrl)}/${registryBasePath}/" +
        "${pulpProject()}:${sha1}-${imageArch}"

    withCredentials([usernamePassword(
        credentialsId: "pulp-credentials",
        usernameVariable: "PULP_USERNAME",
        passwordVariable: "PULP_PASSWORD"
    )]) {
        log("Logging in to ${serverUrl}")
        // Password goes over stdin so it never appears in a process list.
        sh(
            script: 'printf %s "$PULP_PASSWORD" | sudo podman login ' +
                "--tls-verify=${shq(tlsVerify)} " +
                '-u "$PULP_USERNAME" --password-stdin ' + shq(serverUrl)
        )
    }

    log("Tagging ${source} -> ${dest}")
    sh "sudo podman tag ${shq(source)} ${shq(dest)}"

    log("Pushing ${dest}")
    sh "sudo podman push --tls-verify=${shq(tlsVerify)} ${shq(dest)}"

    log("Pulp container push completed: ${dest} " +
        "(branch=${branch}, flavor=${flavor}, arch=${env.ARCH})")
}
