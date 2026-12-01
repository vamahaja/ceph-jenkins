# Ceph Dev Build CI

Jenkins job: `ceph-dev-build-ci` (display name **Ceph: Dev Build**).

Builds Ceph development packages (RPM/DEB) from a chosen Ceph branch, optionally
publishes them to Pulp, and can trigger the container image pipeline afterward.

Job DSL: [`jobs/ceph_dev_build_ci.groovy`](../../ceph_dev_build_ci.groovy)  
Pipeline: [`Jenkinsfile`](Jenkinsfile)

## Workflow

```mermaid
flowchart TD
    start([Start]) --> c1

    subgraph md1 [ceph-make-dist-agent]
        direction TB
        c1[Checkout this repo<br/>workspace.initEnv / artifacts.initEnv]
        c2[Checkout Ceph repo<br/>ceph.checkoutRepo]
        c3[Build binary / dist tarball<br/>ceph.buildBinary<br/>sets SHA1 and VERSION]
        c1 --> c2 --> c3
    end

    c3 --> r1
    c3 --> r2
    c3 --> d1
    c3 --> d2

    subgraph centos9 [ceph-build-centos9-agent]
        direction TB
        r1[Package RPM centos9]
        p1{PUBLISH_ARTIFACTS?}
        r1 --> p1
        p1 -->|yes| pulp1[Publish to Pulp]
        p1 -->|no| j1([ ])
        pulp1 --> j1
    end

    subgraph rocky10 [ceph-build-rocky10-agent]
        direction TB
        r2[Package RPM rocky10]
        p2{PUBLISH_ARTIFACTS?}
        r2 --> p2
        p2 -->|yes| pulp2[Publish to Pulp]
        p2 -->|no| j2([ ])
        pulp2 --> j2
    end

    subgraph jammy [ceph-build-ubuntu-jammy-agent]
        direction TB
        d1[Package DEB jammy]
        p3{PUBLISH_ARTIFACTS?}
        d1 --> p3
        p3 -->|yes| pulp3[Publish to Pulp]
        p3 -->|no| j3([ ])
        pulp3 --> j3
    end

    subgraph noble [ceph-build-ubuntu-noble-agent]
        direction TB
        d2[Package DEB noble]
        p4{PUBLISH_ARTIFACTS?}
        d2 --> p4
        p4 -->|yes| pulp4[Publish to Pulp]
        p4 -->|no| j4([ ])
        pulp4 --> j4
    end

    r1 ~~~ r2 ~~~ d1 ~~~ d2

    j1 --> ociCheck
    j2 --> ociCheck
    j3 --> ociCheck
    j4 --> ociCheck

    subgraph md2 [ceph-make-dist-agent]
        direction TB
        ociCheck{BUILD_OCI_IMAGES?}
        ociCheck -->|yes| trigger[Trigger ceph-dev-container-ci]
        ociCheck -->|no| cleanup
        trigger --> cleanup[Archive artifacts/**<br/>clean shared workspace]
    end

    cleanup --> done([End])
```

## Stages

| Stage | Agent | What it does |
|-------|--------|--------------|
| Checkout Repositories | `ceph-make-dist-agent` | Init shared workspace; checkout this repo |
| Checkout Ceph Repository | `ceph-make-dist-agent` | Clone `CEPH_REPO` @ `CEPH_BRANCH` (starts shallow; see Notes) |
| Build Binary | `ceph-make-dist-agent` | `make-dist` style staging: `SHA1`, `VERSION`, `dist/ceph.spec`, source tarball |
| Build Artifacts | per-distro labels | Parallel RPM (`build_rpm`) / DEB (`build_deb`); optional Pulp publish |
| Trigger Ceph Container Image Pipeline | `ceph-make-dist-agent` | Downstream `ceph-dev-container-ci` when `BUILD_OCI_IMAGES` is true |

## Parameters

| Parameter | Default | Description |
|-----------|---------|-------------|
| `CEPH_REPO` | `https://github.com/ceph/ceph.git` | Ceph source URL |
| `CEPH_BRANCH` | `main` | Branch or ref to build |
| `DISTRO` | `centos9 rocky10 jammy noble` | Space-separated distros |
| `ARCH` | `x86_64` | Architecture filter |
| `FLAVOR` | `default` | Build flavor (Pulp path) |
| `RPM_BUILD_OPTS` | `--with tcmalloc --without selinux --without lto` | Extra RPM options |
| `DEB_BUILD_OPTS` | _(empty)_ | Extra DEB options |
| `PUBLISH_ARTIFACTS` | `true` | Publish packages to Pulp |
| `BUILD_OCI_IMAGES` | `false` | After packages, run `ceph-dev-container-ci` |

## Shared library

Uses `@Library('ceph-jenkins') _`:

- `workspace` — per-build shared path `${SHARED_WORKSPACE}/${JOB_NAME}/${BUILD_NUMBER}`
- `ceph` — checkout and binary/dist staging
- `artifacts` — parallel packaging and optional Pulp publish
- `distros` — distro identity and agent labels

## Notes

- Concurrent builds do not share a Ceph checkout; each run gets its own
  `${SHARED_WORKSPACE}/${JOB_NAME}/${BUILD_NUMBER}` under `SHARED_WS`.
- Distro agents read the staged tree by path under `SHARED_WORKSPACE`. Setting
  `SHARED_WS` alone does not share storage: every participating agent must mount
  the same filesystem at that path. OpenShift agent `dynamicPVC` volumes are
  per-pod (RWO) at `/home/jenkins/workspace`, so this pipeline's path-based handoff
  does not work across pods there; use a deployment where agents share one volume
  (or a different transfer mechanism such as stash). On Podman, agents mount
  `jenkins_shared_workspace` at `/workspace`, while `casc/base.yaml` defaults
  `SHARED_WORKSPACE` to `/home/jenkins/workspace` — align those (typically set
  `SHARED_WORKSPACE=/workspace` for Podman) or packaging stages will not see the
  make-dist tree.
- Ceph checkout starts as a depth-1 clone, but `ceph.checkoutRepo()` enables version
  resolution by default (`describeVersion()`). That may `--unshallow` the main repo
  (often with `--filter=blob:none`) and, if local `v*` describe fails, fetch `v*` tags
  from upstream `https://github.com/ceph/ceph.git`. Do not plan checkout time, storage,
  or network access around a depth-one clone.
- Post always archives `artifacts/**` when present, then wipes the shared workspace.
- Container images need packages already in Pulp (or reachable via the content URL that
  `containers.buildImage` builds from `SHA1` / `VERSION`).
