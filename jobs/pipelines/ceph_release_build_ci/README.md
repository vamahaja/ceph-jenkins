# Ceph Release Build CI

Jenkins job: `ceph-release-build-ci` (display name **Ceph: Release Build**).

Release-style packaging via Ceph's `flake.nix`: shared `make-dist`, then on-host
RPM (`mock`) and Ubuntu DEB (`sbuild`) packaging, including hermetic modes.
Optional keyless signing via private Sigstore instance and optional publish of
built packages to Pulp.

Requires a Ceph tree that includes the packaging flake (for example a fork
branch with `flake.nix`).

Job DSL: [`jobs/ceph_release_build_ci.groovy`](../../ceph_release_build_ci.groovy)  
Pipeline: [`Jenkinsfile`](Jenkinsfile)

## Workflow

```mermaid
flowchart TD
    start([Start]) --> w

    subgraph mdAgent [ceph-make-dist-agent]
        direction TB
        w[workspace.usePodWorkspace<br/>nix.initEnv]
        c1[Checkout this repo]
        c2[Checkout Ceph repo<br/>ceph.checkoutRepo]
        md[nix.makeDist]
        stash[Stash ceph-VERSION.tar.bz2]
        w --> c1 --> c2 --> md --> stash
    end

    stash --> u1
    stash --> u2
    stash --> u3
    stash --> u4

    subgraph centos9 [ceph-build-centos9-agent]
        direction TB
        u1[Checkout Ceph + unstash tarball]
        m1{BUILD_MODE}
        k1[mock on-host packaging]
        s1[Syft SBOM]
        g1[Grype scan]
        z1{SIGN_ARTIFACTS?}
        sg1[Sigstore sign]
        a1[Archive artifacts]
        p1{PUBLISH_ARTIFACTS?}
        u1 --> m1 --> k1 --> s1 --> g1 --> z1
        z1 -->|yes| sg1 --> a1
        z1 -->|no| a1
        a1 --> p1
        p1 -->|yes| pulp1[Publish to Pulp]
        p1 -->|no| clean1[Clean workspace]
        pulp1 --> dl1[Pulp Download + Verify]
        dl1 --> clean1
    end

    subgraph rocky10 [ceph-build-rocky10-agent]
        direction TB
        u2[Checkout Ceph + unstash tarball]
        m2{BUILD_MODE}
        k2[mock on-host packaging]
        s2[Syft SBOM]
        g2[Grype scan]
        z2{SIGN_ARTIFACTS?}
        sg2[Sigstore sign]
        a2[Archive artifacts]
        p2{PUBLISH_ARTIFACTS?}
        u2 --> m2 --> k2 --> s2 --> g2 --> z2
        z2 -->|yes| sg2 --> a2
        z2 -->|no| a2
        a2 --> p2
        p2 -->|yes| pulp2[Publish to Pulp]
        p2 -->|no| clean2[Clean workspace]
        pulp2 --> dl2[Pulp Download + Verify]
        dl2 --> clean2
    end

    subgraph noble [ceph-build-ubuntu-noble-agent]
        direction TB
        u3[Checkout Ceph + unstash tarball]
        m3{BUILD_MODE}
        k3[sbuild on-host packaging]
        s3[Syft SBOM]
        g3[Grype scan]
        z3{SIGN_ARTIFACTS?}
        sg3[Sigstore sign]
        a3[Archive artifacts]
        p3{PUBLISH_ARTIFACTS?}
        u3 --> m3 --> k3 --> s3 --> g3 --> z3
        z3 -->|yes| sg3 --> a3
        z3 -->|no| a3
        a3 --> p3
        p3 -->|yes| pulp3[Publish to Pulp]
        p3 -->|no| clean3[Clean workspace]
        pulp3 --> dl3[Pulp Download + Verify]
        dl3 --> clean3
    end

    subgraph jammy [ceph-build-ubuntu-jammy-agent]
        direction TB
        u4[Checkout Ceph + unstash tarball]
        m4{BUILD_MODE}
        k4[sbuild on-host packaging]
        s4[Syft SBOM]
        g4[Grype scan]
        z4{SIGN_ARTIFACTS?}
        sg4[Sigstore sign]
        a4[Archive artifacts]
        p4{PUBLISH_ARTIFACTS?}
        u4 --> m4 --> k4 --> s4 --> g4 --> z4
        z4 -->|yes| sg4 --> a4
        z4 -->|no| a4
        a4 --> p4
        p4 -->|yes| pulp4[Publish to Pulp]
        p4 -->|no| clean4[Clean workspace]
        pulp4 --> dl4[Pulp Download + Verify]
        dl4 --> clean4
    end

    u1 ~~~ u2 ~~~ u3 ~~~ u4

    clean1 --> done([End])
    clean2 --> done
    clean3 --> done
    clean4 --> done
```

## Stages

| Stage | Agent | What it does |
|-------|--------|--------------|
| Checkout Repositories | `ceph-make-dist-agent` | Per-build pod workspace; checkout this repo |
| Checkout Ceph Repository | `ceph-make-dist-agent` | Clone `CEPH_REPO` @ `CEPH_BRANCH` (must contain `flake.nix`) |
| Make Dist | `ceph-make-dist-agent` | `nix.makeDist` → `ceph-<version>.tar.bz2`, stash for distro agents |
| Build Artifacts | per-distro labels | Parallel per distro; nested stages: Prepare → Package → SBOM → Vuln Scan → Sign → Archive → Pulp Download → Verify |

Nested under each parallel distro branch (`nix.buildSelected`; branch name is
`distros.config(distro).display`, e.g. `CentOS 9.Stream`). Stage names below
match `stage("…")` in `vars/nix.groovy`; the UI nests them under the branch.

| Nested stage | What it does |
|--------------|--------------|
| `Prepare` | Checkout Ceph, unstash tarball, extract `ceph.spec` (RPM) |
| `Package` | `build-driver.sh` via Nix (`nix.packageDistro`) |
| `SBOM` | Syft product SBOM (`sbom.generateSbom`); soft-fail (`catchError` → stage UNSTABLE) |
| `Vuln Scan` | Grype scan of the SBOM (`sbom.scanSbomVulns`, report-only); soft-fail |
| `Sign` | Optional (`SIGN_ARTIFACTS`): keyless Sigstore cosign signing on the build agent (`sigstore.signPackages`), plus a signed commit-metadata attestation on `SHA256SUMS`; fails the build on error, Jenkins archive still runs, but Pulp publish is skipped |
| `Archive` | `archiveArtifacts`; optional Pulp publish (always runs after Package) |
| `Pulp Download` | Only with `PUBLISH_ARTIFACTS` and `SIGN_ARTIFACTS` after a successful `Sign`: downloads the signature material and the published packages from Pulp URLs only (`pulp.downloadPublished`) into `<distro root>/.pulp-download`, outside the artifact tree; fails the build on a missing file, HTTP error, empty download or failed signature upload |
| `Verify` | Same gating, on the downloaded copy (`sigstore.verifyPublished`): trusted-root cross-check, bundle and attestation verification, `sha256sum -c`; fails the build on any mismatch |

Distro agents (from `vars/distros.groovy`):

| Key | Kind | Packager | Agent label |
|-----|------|----------|-------------|
| `centos9` | RPM | `mock` | `ceph-build-centos9-agent` |
| `rocky10` | RPM | `mock` | `ceph-build-rocky10-agent` |
| `noble` | DEB | `sbuild` | `ceph-build-ubuntu-noble-agent` |
| `jammy` | DEB | `sbuild` | `ceph-build-ubuntu-jammy-agent` |

## Parameters

| Parameter | Default | Description |
|-----------|---------|-------------|
| `CEPH_REPO` | `https://github.com/vamahaja/ceph.git` | Ceph URL that includes `flake.nix` |
| `CEPH_BRANCH` | `nix-build` | Branch with the packaging flake |
| `DISTRO` | `centos9 rocky10 noble jammy` | Space-separated flake distro apps |
| `ARCH` | `x86_64` | Architecture filter |
| `BUILD_MODE` | `normal` | Packaging mode (see below) |
| `SIGN_ARTIFACTS` | `false` | Sign packages and reports with the private Sigstore instance |
| `PUBLISH_ARTIFACTS` | `false` | Publish packages to Pulp |

### Build modes

| Mode | `build-driver.sh` invocations |
|------|-------------------------------|
| `normal` | `on-host` |
| `source-only` | `source-only on-host` |
| `hermetic-lock` | `hermetic-lock on-host` |
| `hermetic` | `hermetic-lock on-host`, then `hermetic on-host` |

## Shared library

Uses `@Library('ceph-jenkins') _`:

- `workspace` — `usePodWorkspace()` / `podWorkspace()` (agent-local, not RWX shared volume)
- `nix` — make-dist, stash/unstash, on-host packaging, artifact collection
- `sbom` — Syft product SBOM and Grype vulnerability scan
- `ceph` — checkout, builder/Nix state helpers
- `sigstore` — keyless artifact signing and verification via Cosign
- `pulp` — optional package publish
- `distros` — distro identity and agent labels

## Artifacts layout

Per distro cell, collected under `dist/<distro>/artifacts/`:

| Path | Contents |
|------|----------|
| RPM: `<distro>/{x86_64,noarch,SRPMS}/`; DEB: `<codename>/x86_64/` | Built packages |
| `.../hermetic/` | Hermetic BuildRequires lock/repo (`hermetic-lock` / `hermetic`) |
| `.../sbom/ceph-<version>-<distro>.cdx.json` | Product SBOM (CycloneDX JSON via Syft) |
| `.../sbom/ceph-<version>-<distro>.grype.json` | Grype findings (JSON, report-only) |
| `.../sbom/ceph-<version>-<distro>.grype.txt` | Grype findings (table) |
| `.../<file>.sigstore.json` | Detached Sigstore bundle for each signed package/report |
| `.../sigstore-trust/trusted_root.json` | TUF trusted root for bundle verification |
| `.../SHA256SUMS` | SHA256 checksum manifest of all packages & reports |
| `.../SHA256SUMS.sigstore.json` | Detached signature for the whole tree manifest |
| `.../SHA256SUMS.predicate.json` | Commit metadata (`sha1`, `branch`, `version`, `distro`, `arch`, `repo`, `buildUrl`) used as the attestation predicate |
| `.../SHA256SUMS.attestation.sigstore.json` | Signed in-toto attestation (`cosign attest-blob`) binding that commit metadata to `SHA256SUMS` |

The hermetic tree records **build-time** locked dependencies. The SBOM catalogs
**shipped** package contents. They are complementary; Syft does not replace the
lock. SBOM generation runs after packaging when binary `*.rpm` / `*.deb` are
present (`normal` / `hermetic`); `*.src.rpm` alone does not count, so
`source-only` / `hermetic-lock` skip. Grype then scans that SBOM when the
`.cdx.json` exists.
Findings are archived for review and do **not** fail the cell. SBOM and Vuln
Scan are wrapped in `catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE')`
so missing tools, Grype DB/network failures, or empty reports mark the stage
UNSTABLE but still allow Archive and Pulp publish. Pulp still publishes
packages only.

Grype needs an explicit `--distro` for advisory matching (Syft RPM SBOMs omit
OS identity):

| Distro | Grype `--distro` |
|--------|------------------|
| `centos9` | `rhel:9` |
| `rocky10` | `rhel:10` |
| `jammy` | `ubuntu:22.04` |
| `noble` | `ubuntu:24.04` |

Distro agents should have Syft and Grype baked in
(`deploy/scripts/install-syft.sh`, `deploy/scripts/install-grype.sh` via
Containerfiles / Virt cloud-init). Rebuild agent images (or refresh Virt
guests) so SBOM/Grype stages succeed; without that rebuild the stages go
UNSTABLE but packaging archive/publish still completes.

## Sigstore signing

With `SIGN_ARTIFACTS` enabled, each distro cell signs its packages keyless
(Fulcio certificate, Rekor v2 log entry, TSA timestamp) with `cosign` directly
on the build agent. Detached Sigstore bundles (`<file>.sigstore.json`) are
generated next to each file. Packages are never modified.

| Signed individually | Covered by `SHA256SUMS` only |
|---------------------|------------------------------|
| Built RPMs/SRPMs or DEBs, `sbom/*` reports, `SHA256SUMS` itself | `hermetic/` (upstream dependency packages) |

Each signed file gets a sibling `<file>.sigstore.json`. Verify with:
```bash
cosign verify-blob --bundle <file>.sigstore.json --new-bundle-format \
  --use-signed-timestamps --trusted-root trusted_root.json \
  --certificate-identity <id> --certificate-oidc-issuer <issuer> <file>
```
The commit metadata is attested on `SHA256SUMS` (the manifest covers every
package), so one attestation binds the whole tree to the build's git SHA:
```bash
cosign verify-blob-attestation --bundle SHA256SUMS.attestation.sigstore.json \
  --new-bundle-format --use-signed-timestamps --trusted-root trusted_root.json \
  --type urn:ceph-jenkins:attestation:release-build:v1 \
  --certificate-identity <id> --certificate-oidc-issuer <issuer> SHA256SUMS
```
The `Sign` stage runs this check and also compares the signed predicate's
`sha1`, `branch`, `version`, `distro` and `arch` with the build. `SHA1` must be
a 40-hex commit id (Make Dist sets `unknown` when `git rev-parse` fails, which
fails signing) and `CEPH_VERSION` must be set; both come from Make Dist.
Note: `rpm -K` and `dnf` do not understand Sigstore bundles.

With both `SIGN_ARTIFACTS` and `PUBLISH_ARTIFACTS` enabled, the signature
material is also published to Pulp as generic file content, next to the
package repositories: a `file` repository `<repoBase>-signatures` (for example
`ceph-<branch>-<distro>-<version>-<flavor>-signatures`), a publication and a
distribution served at
`<PULP_SERVER_URL>/pulp/content/repos/ceph/<branch>/<sha1>/<distro>/<version>/flavors/<flavor>/signatures/`.
It holds, with paths relative to the artifact root preserved:
- every `<file>.sigstore.json` bundle (packages, `sbom/*`, `SHA256SUMS`) and
  `SHA256SUMS.attestation.sigstore.json`
- `SHA256SUMS` and `SHA256SUMS.predicate.json`
- `sigstore-trust/trusted_root.json`

The distribution carries the same labels as the package distributions plus
`content=signatures`. Each publish replaces the repository content with this
build's files only. As with package publishing, a failed signature upload is
logged and skipped (`pulp.publishDistroArtifacts` then returns a null
`signatureBaseUrl`); the build is not failed here. Without `SIGN_ARTIFACTS`,
Pulp publish uploads only `.rpm`/`.deb` as before. The files also stay in the
Jenkins archive (`dist/<distro>/artifacts/**`).

### Download and verification from Pulp

After publishing, `Pulp Download` and `Verify` check what Pulp actually serves,
without reading the local artifact tree. They run only with `SIGN_ARTIFACTS`
and `PUBLISH_ARTIFACTS` and a successful `Sign`.

`Pulp Download` (`pulp.downloadPublished`) uses plain `curl` against the Pulp
content URLs (TLS validation on, connect and total timeouts, `SIGSTORE_CA_FILE`
as `--cacert` when set; no credentials, like the yum baseurl for containers):
- the signature set listed in the `PULP_MANIFEST` of the `.../signatures/`
  distribution, which must contain `SHA256SUMS`, `SHA256SUMS.sigstore.json`,
  the attestation bundle and `sigstore-trust/trusted_root.json`
- every package named in the downloaded `SHA256SUMS` that is published to
  Pulp, found by file name in the HTML directory listing of the package
  distribution (`.../<SRPMS|noarch|aarch64|x86_64>/` for RPM, `.../<arch>/`
  for DEB), so the repository layout does not matter

The build fails on a null `signatureBaseUrl` (failed signature upload), a
missing file, an HTTP error or an empty download. Files go to
`<distro root>/.pulp-download`, removed with the per-build workspace.
`sbom/*` reports, `hermetic/` and DEB `.dsc`/`.changes` files are listed in
`SHA256SUMS` but not published to Pulp, so they are not downloaded; they stay
covered by the `Sign` stage gate.

`Verify` (`sigstore.verifyPublished`), all with `SIGSTORE_CERT_IDENTITY` and
`SIGSTORE_CERT_OIDC_ISSUER`:
1. the `trusted_root.json` served by Pulp must equal the trusted root of this
   build (TUF mirror or `SIGSTORE_TRUSTED_ROOT`); verification uses the
   latter, not a file fetched from the same place as the artifacts
2. every published package has a bundle, and no bundle lacks its file or its
   `SHA256SUMS` entry (orphan)
3. `verify-blob` on `SHA256SUMS` and on every downloaded package bundle, and
   `verify-blob-attestation` with `sha1`, `branch`, `version`, `distro` and
   `arch` equal to this build
4. explicit transparency log check asserting that every bundle contains a
   Rekor log entry with an inclusion proof under `verificationMaterial.tlogEntries`;
   verification never bypasses the log (`--insecure-ignore-tlog` is not used)
5. `sha256sum -c --ignore-missing SHA256SUMS` over the downloaded packages

Rekor v2 has no search-by-hash API; instead, `cosign` embeds the transparency
log entry and its cryptographic inclusion proof directly into each
`<file>.sigstore.json` bundle. Verification is self-contained and offline:
`cosign verify-blob` and `verify-blob-attestation` validate the inclusion proof
against the Rekor public keys in `trusted_root.json` without contacting the
Rekor log at verify time. Both the `Sign` stage gate and the `Verify` stage log
a count summary (`Transparency log check - Bundles: X  Tlog entries: Y`).

A consumer pulling from Pulp does the same: download the `signatures/`
distribution and the packages, obtain the trusted root from the Sigstore TUF
mirror (not from Pulp), run the `cosign verify-blob` / `verify-blob-attestation`
commands above and `sha256sum -c --ignore-missing SHA256SUMS`.

Setup / Environment:
- Agents need `cosign` (`deploy/scripts/install-cosign.sh` baked in images / Virt cloud-init).
- Environment variables configured via CasC `globalNodeProperties` (see the
  `SIGSTORE_*` entries in `properties.yaml`) or agent env:
  - Trust bootstrap, one of:
    - `SIGSTORE_SIGNING_CONFIG` and `SIGSTORE_TRUSTED_ROOT`: files staged on the agent (no TUF mirror).
    - `SIGSTORE_TUF_MIRROR` and `SIGSTORE_TUF_ROOT_JSON`: initialize from a TUF mirror that serves TUF metadata.
    - `SIGSTORE_FULCIO_URL`, `SIGSTORE_REKOR_URL`, `SIGSTORE_TSA_URL`: generate a signing config.
  - `SIGSTORE_CA_FILE` (optional): CA bundle for private Sigstore routes
    (`SSL_CERT_FILE` for cosign and for curl during TUF bootstrap, and
    `--cacert` for the `Pulp Download` stage).
  - `SIGSTORE_IGNORE_SCT` (optional, `true`): skip the SCT check when Fulcio runs without a CT log.
  - `SIGSTORE_CERT_IDENTITY`, `SIGSTORE_CERT_OIDC_ISSUER` (both required; used by the verification gate).
  - `SIGSTORE_OIDC_TOKEN_FILE`, or a projected token at
    `/var/run/secrets/tokens/sigstore-token` (preferred; audience must match
    Fulcio). The default Kubernetes SA token path is only a last-resort
    fallback and often has the wrong audience. Signing fails if no readable
    token file exists.
  - `SIGSTORE_JOBS` (optional, default 4): parallel signing/verification branches.
  - `SIGSTORE_ATTESTATION_TYPE` (optional, default
    `urn:ceph-jenkins:attestation:release-build:v1`): in-toto predicate type of the
    commit-metadata attestation. Verifiers must pass the same value as `--type`.
- Signing runs as Groovy in `vars/sigstore.groovy` and needs the `pipeline-utility-steps` plugin
  (already in `deploy/images/controller/plugins.txt`).

## Notes

- Unlike the dev build pipeline, distro agents do **not** share the make-dist
  workspace. They receive only the stashed tarball and check out Ceph again.
- Each distro stage uses `${pwd()}/${BUILD_NUMBER}/dist/<distro>` so permanent
  VM agents never reuse another build's checkout or packaging state.
- `hermetic` locks BuildRequires then rebuilds offline in the same cell.
- Missing `flake.nix` fails early in `nix.makeDist` with a clear error.
