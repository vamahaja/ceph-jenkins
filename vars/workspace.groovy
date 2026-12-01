// Global var `workspace` from the ceph-jenkins shared library.


// Per-run id so concurrent builds do not share one directory on the RWX volume.
def runId() {
    def job = env.JOB_NAME
    def build = env.BUILD_NUMBER
    if (!job || !build) {
        error("JOB_NAME and BUILD_NUMBER are required for a per-run shared workspace")
    }
    def jobId = job.replaceAll("[^A-Za-z0-9._-]", "_")
    return "${jobId}/${build}"
}

def sharedWorkspace() {
    if (!env.SHARED_WORKSPACE) {
        error("SHARED_WORKSPACE is not set (configure via Casc globalNodeProperties)")
    }
    return "${env.SHARED_WORKSPACE}/${runId()}"
}

// Prefer env from initEnv(); fall back so post/cleanup never NPEs.
def resolveSharedWorkspace() {
    return env.SHARED_WS ?: sharedWorkspace()
}

def initEnv() {
    env.SHARED_WS = sharedWorkspace()
    env.CEPH_DIR = "${env.SHARED_WS}/ceph"
    env.ARTIFACTS_DIR = "${env.SHARED_WS}/artifacts"
}

// Per-build directory under this agent's Jenkins workspace (pwd).
// Permanent VM agents reuse pwd() across builds of the same job; nest by
// BUILD_NUMBER so checkouts and packaging state never collide.
def podWorkspace() {
    def build = env.BUILD_NUMBER
    if (!build) {
        error("BUILD_NUMBER is required for a per-run workspace")
    }
    return "${pwd()}/${build}"
}

// This agent's disk for make-dist / Nix state. Distro agents get the tarball
// by stash, each under their own podWorkspace()/dist/<distro> tree.
def usePodWorkspace() {
    def root = podWorkspace()
    sh "mkdir -p '${root}'"
    env.SHARED_WS = root
    env.CEPH_DIR = "${root}/ceph"
    env.ARTIFACTS_DIR = "${root}/artifacts"
}
