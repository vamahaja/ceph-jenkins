pipelineJob("ceph-dev-build-ci") {
    displayName("Ceph: Dev Build")
    description("A sample job to verify the Ceph build creation.")
    
    definition {
        cpsScm {
            scm {
                git {
                    remote {
                        url("https://github.com/vamahaja/ceph-jenkins.git")
                    }
                    branches("main")
                }
            }
            scriptPath("jobs/pipelines/ceph_dev_build_ci/Jenkinsfile")
        }

        // Add the required parameters for the job
        parameters {
            stringParam(
                "CEPH_REPO", "https://github.com/ceph/ceph.git", "Ceph repository URL"
            )
            stringParam("CEPH_BRANCH", "main", "Ceph branch to build")
            stringParam("DISTRO", "centos9 rocky10 jammy noble", "Distribution to build for")
            stringParam("ARCH", "x86_64", "Architecture to build for")
            choiceParam("FLAVOR", ["default"], "Build flavor")
            stringParam(
                "RPM_BUILD_OPTS",
                "--with tcmalloc --without selinux --without lto",
                "Additional RPM build options"
            )
            stringParam("DEB_BUILD_OPTS", "", "Additional DEB build options")
            booleanParam("PUBLISH_ARTIFACTS", true, "Publish built packages to Pulp")
            booleanParam(
                "BUILD_OCI_IMAGES",
                false,
                "Run ceph-dev-container-ci after this build (build and push container images to Pulp)"
            )
        }
    }
}
