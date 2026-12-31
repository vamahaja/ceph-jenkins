// Global var `nix` from the ceph-jenkins shared library.


def nixProfileBin() {
    return "/nix/var/nix/profiles/default/bin"
}

def nixBin() {
    return "${nixProfileBin()}/nix"
}

def makeDistAgent() {
    return "ceph-make-dist-agent"
}

// nix/build-driver.sh writes every packaging output under $BUILD_DIR (relative
// to the Ceph tree): dist/ (tarball + SRPM), rpms/, debs/<distro>/,
// debs/hermetic/<distro>/ and tmp/. Pin it so collection and the driver agree.
def buildDir() {
    return "build"
}

// Builder PATH may omit the image Nix profile under remoting; prepend it.
def withNixPath(Closure body) {
    def basePath = env.PATH ?: "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
    def nixPath = nixProfileBin()
    def path = basePath.split(":").contains(nixPath) ? basePath : "${nixPath}:${basePath}"
    env.PATH = path
    withEnv(["PATH=${path}"]) {
        body()
    }
}

def initEnv() {
    withNixPath {
        echo "Using nix at ${nixBin()}"
    }
}

// Flake packaging uses the shared RPM (centos9, rocky10) and Ubuntu deb
// (noble, jammy) distro entries.
def distroConfigs() {
    return distros.byKind("rpm") + distros.byKind("deb")
}

def isDeb(String distro) {
    return config(distro).kind == "deb"
}

// build-driver.sh step: RPM distros keep their name; Ubuntu uses ubuntu-<codename>.
def flakeStep(String distro) {
    def cfg = config(distro)
    return cfg.kind == "deb" ? "${cfg.name}-${cfg.version}" : distro
}

def config(String distro) {
    def cfg = distroConfigs()[distro]
    if (!cfg) {
        error("No nix packaging config for DISTRO='${distro}'")
    }
    return cfg
}

def buildSelected(String distroParam = null, String archParam = null) {
    def selected = (distroParam ?: params.DISTRO).tokenize()
    def parallelStages = [:]

    selected.each { d ->
        def distro = d
        if (!distroConfigs().containsKey(distro)) {
            echo "Skipping ${distro}: no nix packaging config"
            return
        }
        if (distros.skipUnsupportedArch(distro, archParam)) {
            return
        }
        def cfg = config(distro)
        parallelStages[cfg.display] = {
            node(cfg.label) {
                // Private tree per build + distro. Permanent VM agents reuse
                // pwd(); nest under BUILD_NUMBER so concurrent/sequential runs
                // do not share the Ceph checkout or packaging state.
                def runRoot = workspace.podWorkspace()
                def root = "${runRoot}/dist/${distro}"
                def cephDir = "${root}/ceph"
                def artifactsDir = "${root}/artifacts"
                try {
                    withEnv([
                        "SHARED_WS=${root}",
                        "CEPH_DIR=${cephDir}",
                        "ARTIFACTS_DIR=${artifactsDir}",
                    ]) {
                        stage("Prepare") {
                            ceph.checkoutRepo(cephDir, null, params.CEPH_BRANCH, false)
                            dir(cephDir) {
                                unstash(distStashName())
                                // deb-inner.sh repacks this tarball into the .orig.tar.gz.
                                if (!isDeb(distro)) {
                                    // make-dist renders ceph.spec into the tarball only.
                                    // make-srpm.sh skips make-dist when that tarball exists.
                                    extractSpec(env.CEPH_VERSION)
                                }
                            }
                        }
                        stage("Package") {
                            packageDistro(distro)
                        }
                        // Soft-fail: missing syft/grype, DB/network issues, or empty
                        // reports must not block Archive / Pulp (packaging already done).
                        stage("SBOM") {
                            catchError(buildResult: "SUCCESS", stageResult: "UNSTABLE") {
                                sbom.generateSbom(distro)
                            }
                        }
                        stage("Vuln Scan") {
                            catchError(buildResult: "SUCCESS", stageResult: "UNSTABLE") {
                                sbom.scanSbomVulns(distro)
                            }
                        }
                        // Runs before Archive so the .sigstore.json bundles are archived
                        // (and sit next to the packages). A failure fails the build but
                        // still lets Jenkins archive run; Pulp publish is gated on
                        // signOk so unsigned packages are never published.
                        def signOk = true
                        def published = null
                        def downloadDir = null
                        stage("Sign") {
                            if (params.SIGN_ARTIFACTS) {
                                signOk = false
                                catchError(buildResult: "FAILURE", stageResult: "FAILURE") {
                                    sigstore.signPackages(distro)
                                    signOk = true
                                }
                            } else {
                                echo "Sigstore signing skipped (SIGN_ARTIFACTS=false)"
                            }
                        }
                        stage("Archive") {
                            dir(runRoot) {
                                archiveArtifacts(
                                    artifacts: "dist/${distro}/artifacts/**",
                                    allowEmptyArchive: true
                                )
                            }
                            if (params.PUBLISH_ARTIFACTS) {
                                if (params.SIGN_ARTIFACTS && !signOk) {
                                    echo "Pulp publish skipped for ${distro}: signing failed"
                                } else {
                                    // Signature material is published only when signing ran.
                                    published = pulp.publishDistroArtifacts(
                                        distro, "default", params.SIGN_ARTIFACTS
                                    )
                                }
                            }
                        }
                        // Fetch what Pulp serves (packages and signature material) into a
                        // clean directory, then verify that copy independently. A failure
                        // fails the build; a failed signature upload fails the download.
                        stage("Pulp Download") {
                            if (params.PUBLISH_ARTIFACTS && params.SIGN_ARTIFACTS && signOk) {
                                catchError(buildResult: "FAILURE", stageResult: "FAILURE") {
                                    downloadDir = pulp.downloadPublished(
                                        distro, published?.signatureBaseUrl
                                    )
                                }
                            } else {
                                echo "Pulp download skipped (needs PUBLISH_ARTIFACTS, " +
                                    "SIGN_ARTIFACTS and a successful Sign stage)"
                            }
                        }
                        stage("Verify") {
                            if (downloadDir) {
                                catchError(buildResult: "FAILURE", stageResult: "FAILURE") {
                                    sigstore.verifyPublished(distro, downloadDir)
                                }
                            } else {
                                echo "Verification of Pulp content skipped (nothing downloaded)"
                            }
                        }
                    }
                } finally {
                    // Archive sbuild logs under debs/ only, plus mock logs from rpms/
                    // and rpms/hermetic-calc-<distro>/ (hermetic-lock resultdir) with
                    // non-recursive globs; a wider glob would walk the mock chroots.
                    try {
                        def logRoot = "dist/${distro}/ceph/${buildDir()}"
                        def rpmLogs = "${logRoot}/rpms/*.log,${logRoot}/rpms/hermetic-calc-${distro}/*.log"
                        dir(runRoot) {
                            archiveArtifacts(
                                artifacts: "${logRoot}/debs/**/*.build,${logRoot}/debs/**/*.buildlog,${logRoot}/debs/**/sbuild.log,${rpmLogs}",
                                allowEmptyArchive: true
                            )
                        }
                    } catch (Exception e) {
                        echo "Packaging log archive skipped: ${e}"
                    }
                    // mock leaves root-owned bootstrap trees; jenkins cannot unlink them.
                    echo "Cleaning up per-build workspace ${runRoot} ..."
                    sh "sudo rm -rf '${runRoot}'"
                }
            }
        }
    }

    if (parallelStages.isEmpty()) {
        error(
            "No DISTRO stages to run (DISTRO='${params.DISTRO}', ARCH='${params.ARCH}')"
        )
    }
    parallel parallelStages
}

def buildDriverInvocations(String buildMode) {
    switch (buildMode) {
        case "source-only":
            return ["source-only on-host"]
        case "hermetic-lock":
            return ["hermetic-lock on-host"]
        case "hermetic":
            // Lock BuildRequires, then offline package rebuild (not the agent image).
            return ["hermetic-lock on-host", "hermetic on-host"]
        case "normal":
        default:
            return ["on-host"]
    }
}

def makeDist(String cephDir = null) {
    def targetDir = cephDir ?: env.CEPH_DIR
    if (!targetDir) {
        error("CEPH_DIR is not set")
    }

    dir(targetDir) {
        env.SHA1 = sh(
            script: "git rev-parse HEAD 2>/dev/null || echo unknown",
            returnStdout: true
        ).trim()
        // Match build-driver ceph_rpm_version() so Stage 2 reuses this tarball.
        def described = ceph.describeVersion()
        env.CEPH_VERSION = described.replaceFirst(/^v/, "")
        env.VERSION = env.CEPH_VERSION

        if (!fileExists("flake.nix")) {
            error(
                "No flake.nix in ${targetDir}. " +
                "Point CEPH_REPO/CEPH_BRANCH at a tree that includes the packaging flake " +
                "(e.g. https://github.com/vamahaja/ceph.git @ nix-build)."
            )
        }

        echo "Shared make-dist via flake (CEPH_VERSION=${env.CEPH_VERSION})"
        ceph.withBuilder {
            ceph.withNixState {
                withNixPath {
                    sh "${nixBin()} --version"
                    withEnv(["CEPH_VERSION=${env.CEPH_VERSION}"]) {
                        sh "${nixBin()} develop .#packages -c ./make-dist \"\$CEPH_VERSION\""
                    }
                }
            }
        }
        def tarball = "ceph-${env.CEPH_VERSION}.tar.bz2"
        if (!fileExists(tarball)) {
            error("Expected ${tarball} after make-dist")
        }
        // Hand the tarball to distro agents. They do not read this workspace.
        stash(name: distStashName(), includes: tarball)
    }
}

def distStashName() {
    return "ceph-dist-tarball"
}

// rpmbuild -bs reads ceph.spec from the checkout. The rendered file is inside
// the make-dist tarball (ceph-<version>/ceph.spec), not in the git tree.
def extractSpec(String version) {
    if (!version) {
        error("CEPH_VERSION is not set; cannot extract ceph.spec")
    }
    def tarball = "ceph-${version}.tar.bz2"
    if (!fileExists(tarball)) {
        error("Missing ${tarball}; run make-dist first")
    }
    if (!fileExists("ceph.spec")) {
        sh "tar -xjf '${tarball}' --strip-components=1 'ceph-${version}/ceph.spec'"
    }
}

def packageDistro(String distro, String buildMode = null) {
    def mode = buildMode ?: params.BUILD_MODE
    def targetDir = env.CEPH_DIR
    if (!targetDir) {
        error("CEPH_DIR is not set")
    }

    def invocations = buildDriverInvocations(mode)
    dir(targetDir) {
        invocations.each { modeArgs ->
            echo "Packaging ${distro}: build-driver.sh ${flakeStep(distro)} ${modeArgs}"
            runOnHostPackaging(distro, modeArgs)
        }
    }
    collectArtifacts(distro)
}

def runOnHostPackaging(String distro, String modeArgs) {
    def tarball = "ceph-${env.CEPH_VERSION}.tar.bz2"
    if (!fileExists(tarball)) {
        error("Missing ${tarball}; run make-dist first")
    }

    // Workspace tree has .git; on-host skips nested thin-image podman.
    def packager = isDeb(distro) ? "sbuild" : "mock"
    def step = flakeStep(distro)
    ceph.withBuilder {
        ceph.withNixState {
            withNixPath {
                sh "command -v ${packager}"
                // Sticky workspace TMPDIR (not nix's 0700 /tmp/nix-shell.* or root
                // /tmp); clear PERL5LIB/PATH so host sbuild beats nixpkgs dpkg.
                def packTmp = "${env.SHARED_WS ?: pwd()}/.packaging-tmp"
                workspace.ensureDir(packTmp)
                sh "chmod 1777 '${packTmp}'"
                withEnv(["CEPH_VERSION=${env.CEPH_VERSION}", "BUILD_DIR=${buildDir()}"]) {
                    sh """
                        ${nixBin()} develop .#packages -c \
                          env TMPDIR='${packTmp}' TEMP='${packTmp}' TMP='${packTmp}' \
                              PERL5LIB= PERLLIB= \
                              PATH=/usr/bin:/usr/sbin:/bin:/sbin:\"\$PATH\" \
                              ./nix/build-driver.sh ${step} ${modeArgs}
                    """.trim()
                }
            }
        }
    }
}

// Copies `src` into `destDir`, creating the directory if it is missing, so
// artifact directories only exist when they hold a file.
def installFile(String src, String destDir) {
    sh "install -D -m 0644 '${src}' '${destDir}/${src}'"
}

def syncDir(String src, String dest) {
    if (!fileExists(src)) {
        return
    }
    workspace.ensureDir(dest)
    sh "rsync -a '${src}/' '${dest}/'"
}

// nix/deb-inner.sh writes .deb/.dsc/.changes to
// $BUILD_DIR/debs/ubuntu-<codename>/ and the hermetic lock/repo to
// $BUILD_DIR/debs/hermetic/ubuntu-<codename>/. Layout matches
// pulp.publishDistroArtifacts: <artifacts>/<codename>/<arch>.
def collectDebArtifacts(String distro) {
    def cfg = config(distro)
    def step = flakeStep(distro)
    def arch = cfg.arch ?: "x86_64"
    def outDir = distros.artifactRoot(distro)
    def debsDir = "${env.CEPH_DIR}/${buildDir()}/debs"

    ceph.withBuilder {
        syncDir("${debsDir}/${step}", "${outDir}/${arch}")
        syncDir("${debsDir}/hermetic/${step}", "${outDir}/hermetic")
    }
}

def collectArtifacts(String distro) {
    def cephDir = env.CEPH_DIR
    if (!cephDir) {
        error("CEPH_DIR must be set")
    }
    if (isDeb(distro)) {
        collectDebArtifacts(distro)
        return
    }
    def outDir = distros.artifactRoot(distro)
    // rpm-inner.sh: SRPM + tarball in dist/, mock --resultdir in rpms/.
    def distDir = "${cephDir}/${buildDir()}/dist"
    def rpmsDir = "${cephDir}/${buildDir()}/rpms"

    ceph.withBuilder {
        // mock drops binary RPMs (and a rebuilt SRPM) directly under rpms/. Do not
        // recurse: rpms/hermetic/<distro>/repo and rpms/mock hold other RPMs and
        // chroots that must not reach the publish directories.
        if (fileExists(rpmsDir)) {
            dir(rpmsDir) {
                findFiles(glob: "*.rpm").each { f ->
                    def sub = f.name.endsWith(".src.rpm") ? "SRPMS" \
                        : f.name.endsWith(".noarch.rpm") ? "noarch" : "x86_64"
                    installFile(f.name, "${outDir}/${sub}")
                }
            }
        }

        // make-srpm.sh output, relocated by rpm-inner.sh (the tree root only
        // keeps symlinks).
        if (fileExists(distDir)) {
            dir(distDir) {
                findFiles(glob: "ceph-*.src.rpm").each { f ->
                    installFile(f.name, "${outDir}/SRPMS")
                }
            }
        }

        syncDir("${rpmsDir}/hermetic/${distro}", "${outDir}/hermetic")
    }
}
