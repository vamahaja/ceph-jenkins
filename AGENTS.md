# AGENTS.md

Guidance for AI coding agents working in this repository. See [`README.md`](README.md) for user-facing setup.

## Project overview

Ceph Jenkins: configuration-as-code and deployment tooling for a containerized Jenkins controller that builds Ceph packages (RPM/DEB), container images, and runs Teuthology. Artifacts are published to Pulp.

## Repository layout

| Path | Purpose |
|------|---------|
| `casc/` | Jenkins Configuration as Code. `base.yaml` is shared (security, Job DSL seed, `ceph-jenkins` shared library). `clouds-podman.yaml`, `clouds-openshift.yaml`, `cloud-openshift-virt.yaml` define agent clouds. Load only one clouds file per deployment. |
| `deploy/images/` | Containerfiles for the controller and agents (`seed`, `make-dist`, `centos/9.stream`, `rocky/10`, `ubuntu/{jammy,noble}`, `buildah`), plus `create-images.sh` and `controller/plugins.txt`. |
| `deploy/podman/` | Podman deployment script and README. |
| `deploy/openshift/` | Helm chart (templates, `values.yaml`), `deploy-virt.sh` for hybrid VM agents, and README. |
| `deploy/virtual-machines/` | cloud-init and package lists for VM-based agents. |
| `deploy/scripts/` | Guest setup and Nix install helpers. |
| `jobs/*.groovy` | Job DSL definitions (job names, parameters, SCM pointing at a Jenkinsfile). Picked up by `jobs/seed.groovy` via `jobs/*.groovy`. |
| `jobs/pipelines/<job>/Jenkinsfile` | Declarative pipelines (and helper shell scripts) for each job. |
| `vars/*.groovy` | Jenkins shared library global vars: `workspace`, `ceph`, `artifacts`, `containers`, `distros`, `nix`, `sbom`, `pulp`. |
| `resources/` | Shared library resources (e.g. `containers/ceph.repo.template`). |
| `properties.yaml` | Template for environment config and secrets. Copy it to `$HOME/jenkins_config/properties.yaml` and edit the copy. |

## How things fit together

1. JCasC (`casc/base.yaml`) starts Jenkins and registers the `ceph-jenkins` shared library (this repo, `main`).
2. The `job-dsl-seed` job (`jobs/seed.groovy`, label `ceph-seed-agent`) runs `jobs/*.groovy` to create pipeline jobs.
3. Build and container Jenkinsfiles start with `@Library('ceph-jenkins') _` and call shared library vars, for example `workspace.initEnv()`, `artifacts.buildSelected()`, and `pulp.*`; the Teuthology Jenkinsfiles use dedicated agents and do not load this library.
4. Agent labels map to images or VM nodes: `ceph-seed-agent`, `ceph-make-dist-agent`, `ceph-build-{centos9,rocky10,ubuntu-noble,ubuntu-jammy,buildah}-agent`. A new containerized build distro normally needs a Containerfile, an entry in `vars/distros.groovy`, and labels in the applicable `casc/clouds-*.yaml`; a hybrid VM agent also needs `casc/cloud-openshift-virt.yaml` and matching `deploy/virtual-machines/` assets.

Pipelines:
- `ceph_dev_build_ci`, `ceph_release_build_ci`: make-dist, then per-distro RPM/DEB builds, then publish to Pulp.
- `ceph_dev_container_ci`: buildah container image builds.
- `teuthology_runner_ci`, `teuthology_trigger_ci`: Teuthology runs and triggers.

## Conventions

- Shared library files are global vars: each starts with a `// Global var ... from the ceph-jenkins shared library.` comment and exposes top-level `def` functions. Keep that style, and reuse `distros.groovy` for distro identity instead of duplicating it.
- `workspace.sharedWorkspace()` errors unless the `SHARED_WORKSPACE` env var is set. It comes from `globalNodeProperties` in `casc/base.yaml`; keep it defined when changing workspace logic. Paths are always `${SHARED_WORKSPACE}/${JOB_NAME}/${BUILD_NUMBER}` (or `${pwd()}/${BUILD_NUMBER}` via `workspace.podWorkspace()` / `usePodWorkspace()`) so concurrent and sequential builds never share a Ceph checkout on permanent VM agents.
- On OpenShift, the Jenkins controller uses two distinct PVCs: `ceph-jenkins-home` (for configuration, plugins, and credentials) and `ceph-jenkins-jobs` (default 1Ti, mounted at `/var/jenkins_home/jobs` for build logs, jobs, and archived package artifacts). This prevents massive Ceph build packages from causing disk exhaustion on the controller. Agents run build jobs on isolated high-performance local disks (RWO `dynamicPVC` on pods, RBD block disks on VMs) and transfer dist tarballs via `stash/unstash`.
- Ceph build pipelines are declarative and generally use `agent none`, `skipDefaultCheckout()`, `timestamps()` and `ansiColor`; initialize state with the helper appropriate to the pipeline (for example `workspace.initEnv()` or `nix.initEnv()`). Teuthology pipelines instead declare a dedicated top-level agent rather than `agent none`.
- Keep job parameters in `jobs/*.groovy` and pipeline logic in the Jenkinsfile. Keep reusable logic in `vars/`.
- Containerfiles follow the existing per-distro layout. Run containers as non-root and use minimal base images.
- Shell scripts under `deploy/` use `#!/bin/bash` with `set -euo pipefail`; new scripts should follow this (the Teuthology scripts use `set -eux`).
- When a path or name changes (job, label, image), update all references: `casc/`, `jobs/`, `deploy/`, `vars/` and the READMEs.

## Commits

- Keep the commit subject under 79 characters.
- Keep the description short, with each line under 79 characters.
- Sign off every commit (`git commit -s`) so it carries a `Signed-off-by` line.

## Security

- Never commit real secrets. `properties.yaml` holds placeholders only (`<your_admin_password>`, `<pulp_password>`). Real values live in `$HOME/jenkins_config/properties.yaml`.
- Do not disable TLS or certificate validation, and do not bind services to `0.0.0.0`.
- Do not log credentials. Use Jenkins credentials binding (for example `pulp-credentials`) in pipelines.
- Prefer Red Hat registry base images, and keep Jenkins plugins in `deploy/images/controller/plugins.txt` current.

## Build, deploy and verify

```sh
# Build controller and agent images (requires podman and its user socket)
./deploy/images/create-images.sh

# Podman deployment
./deploy/podman/deploy-containers.sh

# OpenShift deployment (see deploy/openshift/README.md for full flags)
helm upgrade --install ceph-jenkins ./deploy/openshift --namespace ceph-jenkins ...

# OpenShift deployment with hybrid VM build agents
./deploy/openshift/deploy-virt.sh
```

There is no automated test suite. Validate changes as follows:
- Groovy and Jenkinsfile edits: review syntax carefully, then run the relevant job (or the seed job) on a Jenkins instance.
- Helm changes: `helm lint ./deploy/openshift` and `helm template ./deploy/openshift`.
- Shell scripts: `bash -n <script>` and `shellcheck` if available.
- YAML (JCasC, Helm values): check that the file parses.

Logs: `podman logs -f jenkins-controller` (Podman) or `oc logs -f deploy/ceph-jenkins -n <namespace>` (OpenShift).
