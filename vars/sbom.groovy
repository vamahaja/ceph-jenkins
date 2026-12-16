// Global var `sbom` from the ceph-jenkins shared library.


// Product SBOM of collected binary RPM/DEB packages (not the hermetic
// BuildRequires lock, and not *.src.rpm). Writes CycloneDX JSON under
// artifacts/<distro|codename>/sbom/ so the existing archiveArtifacts glob
// picks it up. Skips when no binary packages exist (source-only /
// hermetic-lock). Pulp publish is unchanged (packages only).
def generateSbom(String distro) {
    def cfg = distros.config(distro)
    def outRoot = distros.artifactRoot(distro)
    def pkgGlob = cfg.kind == "deb" ? "*.deb" : "*.rpm"
    def version = env.CEPH_VERSION ?: "unknown"
    def sbomDir = "${outRoot}/sbom"
    def sbomFile = "${sbomDir}/ceph-${version}-${distro}.cdx.json"

    // Binary packages only: deb under <arch>/, rpm under x86_64/ and noarch/.
    // Skip hermetic/, sbom/, and SRPMS/ (source-only / hermetic-lock builds).
    def binaryDirs = cfg.kind == "deb" \
        ? [cfg.arch ?: "x86_64"] \
        : ["x86_64", "noarch"]
    def found = false
    if (fileExists(outRoot)) {
        dir(outRoot) {
            for (subdir in binaryDirs) {
                if (findFiles(glob: "${subdir}/${pkgGlob}").length > 0) {
                    found = true
                    break
                }
            }
        }
    }
    if (!found) {
        echo "SBOM skipped for ${distro}: no binary ${pkgGlob} under ${outRoot}"
        return
    }

    if (sh(script: 'command -v syft >/dev/null', returnStatus: true) != 0) {
        error(
            "syft is required on this agent to generate an SBOM; " +
            "rebuild distro agents with deploy/scripts/install-syft.sh"
        )
    }
    // Exclude hermetic lock/repo, prior SBOM output, and SRPMs (source-only
    // artifacts are not part of the product SBOM).
    def syftExcludes = [
        "--exclude './hermetic/**'",
        "--exclude './sbom/**'",
    ]
    if (cfg.kind == "rpm") {
        syftExcludes << "--exclude './SRPMS/**'"
    }
    workspace.ensureDir(sbomDir)
    sh """
        syft scan dir:'${outRoot}' \
          ${syftExcludes.join(' \\\n          ')} \
          -o cyclonedx-json='${sbomFile}'
    """.trim()
    if (!workspace.isNonEmptyFile(sbomFile)) {
        error("Syft did not write a non-empty SBOM at ${sbomFile}")
    }
    echo "Wrote SBOM ${sbomFile}"
}

// Map flake distro keys to Grype --distro for advisory matching. RPM SBOMs
// from Syft omit OS identity; without this, Grype often reports no vulns.
def grypeDistro(String distro) {
    def mapping = [
        centos9: "rhel:9",
        rocky10: "rhel:10",
        jammy  : "ubuntu:22.04",
        noble  : "ubuntu:24.04",
    ]
    def value = mapping[distro]
    if (!value) {
        error("No Grype --distro mapping for DISTRO='${distro}'")
    }
    return value
}

// Scan the product SBOM with Grype (report-only). Writes JSON + table next to
// the CycloneDX file so archiveArtifacts picks them up. Does not fail the
// build on findings. Tooling/runtime failures still call error() so the
// Vuln Scan stage can surface UNSTABLE; callers wrap this in catchError so
// Archive / Pulp still run.
def scanSbomVulns(String distro) {
    def outRoot = distros.artifactRoot(distro)
    def version = env.CEPH_VERSION ?: "unknown"
    def sbomDir = "${outRoot}/sbom"
    def sbomFile = "${sbomDir}/ceph-${version}-${distro}.cdx.json"
    def grypeJson = "${sbomDir}/ceph-${version}-${distro}.grype.json"
    def grypeTable = "${sbomDir}/ceph-${version}-${distro}.grype.txt"
    def distroFlag = grypeDistro(distro)

    if (!fileExists(sbomFile)) {
        echo "Grype scan skipped for ${distro}: missing SBOM ${sbomFile}"
        return
    }

    if (sh(script: 'command -v grype >/dev/null', returnStatus: true) != 0) {
        error(
            "grype is required on this agent to scan the SBOM; " +
            "rebuild distro agents with deploy/scripts/install-grype.sh"
        )
    }
    sh(script: 'grype db update', returnStatus: true)
    sh """
        grype "sbom:${sbomFile}" --distro '${distroFlag}' \
          -o json='${grypeJson}' \
          -o table='${grypeTable}'
    """.trim()
    if (!workspace.isNonEmptyFile(grypeJson)) {
        error("Grype did not write a non-empty JSON report at ${grypeJson}")
    }
    if (!workspace.isNonEmptyFile(grypeTable)) {
        error("Grype did not write a non-empty table report at ${grypeTable}")
    }
    echo "Wrote Grype reports ${grypeJson} and ${grypeTable}"
}
