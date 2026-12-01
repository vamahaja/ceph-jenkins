# Ceph Dev Container CI

Jenkins job: `ceph-dev-container-ci` (display name **Ceph: Dev Container Build**).

Builds Ceph OCI images with buildah from packages already published under Pulp
for a given branch / SHA1 / version, then pushes the images to Pulp.

Usually triggered by `ceph-dev-build-ci` when `BUILD_OCI_IMAGES` is enabled, but
can also be started manually with the same parameters.

Job DSL: [`jobs/ceph_dev_container_ci.groovy`](../../ceph_dev_container_ci.groovy)  
Pipeline: [`Jenkinsfile`](Jenkinsfile)

## Workflow

```mermaid
flowchart TD
    start([Start]) --> init

    subgraph md [ceph-make-dist-agent]
        init[workspace.initEnv]
    end

    init --> r1
    init --> r2

    subgraph centos9 [ceph-build-buildah-agent]
        direction TB
        r1[Resolve Pulp content repo URL]
        b1[buildah: install ceph packages]
        t1[Commit image tag]
        p1[pulp.publishImage]
        r1 --> b1 --> t1 --> p1
    end

    subgraph rocky10 [ceph-build-buildah-agent]
        direction TB
        r2[Resolve Pulp content repo URL]
        b2[buildah: install ceph packages]
        t2[Commit image tag]
        p2[pulp.publishImage]
        r2 --> b2 --> t2 --> p2
    end

    r1 ~~~ r2

    p1 --> cleanup
    p2 --> cleanup

    subgraph cleanupAgent [ceph-make-dist-agent]
        cleanup[Clean shared workspace]
    end

    cleanup --> done([End])
```

## Stages

| Stage | Agent | What it does |
|-------|--------|--------------|
| Checkout Repositories | `ceph-make-dist-agent` | Init shared workspace (`SHARED_WS`) |
| Build Ceph Container Image | `ceph-build-buildah-agent` (per distro) | Parallel buildah builds + Pulp image publish |

Supported container distros (see `vars/containers.groovy`):

| Key | Base image | Base OS label |
|-----|------------|---------------|
| `centos9` | `quay.io/centos/centos:stream9` | `centos-stream9` |
| `rocky10` | `docker.io/rockylinux/rockylinux:10` | `rocky-10` |

## Parameters

| Parameter | Default | Description |
|-----------|---------|-------------|
| `CEPH_BRANCH` | `main` | Ceph branch whose Pulp packages to consume |
| `SHA1` | _(empty)_ | Git SHA1 from the package build (required) |
| `VERSION` | _(empty)_ | Ceph version string from the package build (required) |
| `DISTRO` | `centos9 rocky10` | Space-separated container distros |
| `ARCH` | `x86_64` | Architecture filter |
| `FLAVOR` | `default` | Package flavor under Pulp |

## Shared library

Uses `@Library('ceph-jenkins') _`:

- `workspace` — per-build shared path for init/cleanup
- `containers` — parallel buildah build and image tag
- `pulp` — content repo URL and image publish
- `distros` — arch filtering and base distro identity

## Notes

- `SHA1` and `VERSION` are required; without them `containers.buildImage` fails.
- Images install packages from the Pulp content URL for
  `repos/ceph/<branch>/<sha1>/<distro>/<release>/flavors/<flavor>/`.
- Only RPM-oriented container bases are configured today (`centos9`, `rocky10`).
  Values like `jammy` / `noble` in `DISTRO` are skipped.
- When launched from `ceph-dev-build-ci`, `PUBLISH_ARTIFACTS` on that job should
  be true so the content repo exists before buildah runs.
