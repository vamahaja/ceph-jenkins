# Ceph Release Build CI

Jenkins job: `ceph-release-build-ci` (display name **Ceph: Release Build**).

Release-style packaging via Ceph's `flake.nix`: shared `make-dist`, then on-host
RPM (`mock`) and Ubuntu DEB (`sbuild`) packaging, including hermetic modes.
Optional publish of built packages to Pulp.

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
        a1[Archive artifacts]
        p1{PUBLISH_ARTIFACTS?}
        u1 --> m1 --> k1 --> a1 --> p1
        p1 -->|yes| pulp1[Publish to Pulp]
        p1 -->|no| clean1[Clean workspace]
        pulp1 --> clean1
    end

    subgraph rocky10 [ceph-build-rocky10-agent]
        direction TB
        u2[Checkout Ceph + unstash tarball]
        m2{BUILD_MODE}
        k2[mock on-host packaging]
        a2[Archive artifacts]
        p2{PUBLISH_ARTIFACTS?}
        u2 --> m2 --> k2 --> a2 --> p2
        p2 -->|yes| pulp2[Publish to Pulp]
        p2 -->|no| clean2[Clean workspace]
        pulp2 --> clean2
    end

    subgraph noble [ceph-build-ubuntu-noble-agent]
        direction TB
        u3[Checkout Ceph + unstash tarball]
        m3{BUILD_MODE}
        k3[sbuild on-host packaging]
        a3[Archive artifacts]
        p3{PUBLISH_ARTIFACTS?}
        u3 --> m3 --> k3 --> a3 --> p3
        p3 -->|yes| pulp3[Publish to Pulp]
        p3 -->|no| clean3[Clean workspace]
        pulp3 --> clean3
    end

    subgraph jammy [ceph-build-ubuntu-jammy-agent]
        direction TB
        u4[Checkout Ceph + unstash tarball]
        m4{BUILD_MODE}
        k4[sbuild on-host packaging]
        a4[Archive artifacts]
        p4{PUBLISH_ARTIFACTS?}
        u4 --> m4 --> k4 --> a4 --> p4
        p4 -->|yes| pulp4[Publish to Pulp]
        p4 -->|no| clean4[Clean workspace]
        pulp4 --> clean4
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
| Build Artifacts | per-distro labels | Unstash tarball; run `build-driver.sh` via Nix; archive; optional Pulp |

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
- `ceph` — checkout, builder/Nix state helpers
- `pulp` — optional package publish
- `distros` — distro identity and agent labels

## Notes

- Unlike the dev build pipeline, distro agents do **not** share the make-dist
  workspace. They receive only the stashed tarball and check out Ceph again.
- Each distro stage uses `${pwd()}/${BUILD_NUMBER}/dist/<distro>` so permanent
  VM agents never reuse another build's checkout or packaging state.
- `hermetic` locks BuildRequires then rebuilds offline in the same cell.
- Missing `flake.nix` fails early in `nix.makeDist` with a clear error.
