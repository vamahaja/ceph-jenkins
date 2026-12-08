// Global var `sbom` from the ceph-jenkins shared library.


// Product SBOM of collected binary RPM/DEB packages (not the hermetic
// BuildRequires lock, and not *.src.rpm). Writes CycloneDX JSON under
// artifacts/<distro|codename>/sbom/ so the existing archiveArtifacts glob
// picks it up. Skips when no binary packages exist (source-only /
// hermetic-lock). Pulp publish is unchanged (packages only).
def generateSbom(String distro) {
    def artifactsDir = env.ARTIFACTS_DIR
    if (!artifactsDir) {
        error("ARTIFACTS_DIR must be set")
    }
    def cfg = distros.config(distro)
    def outRoot = cfg.kind == "deb" \
        ? "${artifactsDir}/${cfg.version}" \
        : "${artifactsDir}/${distro}"
    def pkgGlob = cfg.kind == "deb" ? "*.deb" : "*.rpm"
    def version = env.CEPH_VERSION ?: "unknown"
    def sbomDir = "${outRoot}/sbom"
    def sbomFile = "${sbomDir}/ceph-${version}-${distro}.cdx.json"

    // Use find -quit (not find | head): with pipefail, head closing the pipe
    // makes find exit 141 when more than one package exists.
    // RPM source-only / hermetic-lock still collect *.src.rpm into SRPMS/;
    // those must not count as product packages or SBOM/Grype would run.
    def rpmSrcExclude = cfg.kind == "rpm" ? "! -name '*.src.rpm'" : ""
    def found = sh(
        script: """
            set -euo pipefail
            find '${outRoot}' \\
              \\( -path '${outRoot}/hermetic' -o -path '${outRoot}/sbom' \\) -prune -o \
              -type f -name '${pkgGlob}' ${rpmSrcExclude} -print -quit 2>/dev/null || true
        """.trim(),
        returnStdout: true
    ).trim()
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
    sh "mkdir -p '${sbomDir}'"
    // Exclude hermetic lock/repo, prior SBOM output, and SRPMs (source-only
    // artifacts are not part of the product SBOM).
    def syftExcludes = [
        "--exclude './hermetic/**'",
        "--exclude './sbom/**'",
    ]
    if (cfg.kind == "rpm") {
        syftExcludes << "--exclude './SRPMS/**'"
    }
    sh """
        syft scan dir:'${outRoot}' \
          ${syftExcludes.join(' \\\n          ')} \
          -o cyclonedx-json='${sbomFile}'
    """.trim()
    if (!fileExists(sbomFile) ||
            sh(script: "test -s '${sbomFile}'", returnStatus: true) != 0) {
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
    def artifactsDir = env.ARTIFACTS_DIR
    if (!artifactsDir) {
        error("ARTIFACTS_DIR must be set")
    }
    def cfg = distros.config(distro)
    def outRoot = cfg.kind == "deb" \
        ? "${artifactsDir}/${cfg.version}" \
        : "${artifactsDir}/${distro}"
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
    if (!fileExists(grypeJson) ||
            sh(script: "test -s '${grypeJson}'", returnStatus: true) != 0) {
        error("Grype did not write a non-empty JSON report at ${grypeJson}")
    }
    if (!fileExists(grypeTable) ||
            sh(script: "test -s '${grypeTable}'", returnStatus: true) != 0) {
        error("Grype did not write a non-empty table report at ${grypeTable}")
    }
    echo "Wrote Grype reports ${grypeJson} and ${grypeTable}"
}
