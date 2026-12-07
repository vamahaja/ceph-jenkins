#!/bin/bash
# Install a pinned Grype binary into /usr/local/bin.
# Intended to run as root during agent image build or Virt cloud-init.
set -euo pipefail

GRYPE_VERSION="${GRYPE_VERSION:-0.122.1}"
# sha256 of grype_${GRYPE_VERSION}_linux_amd64.tar.gz from the GitHub release checksums.
GRYPE_SHA256="${GRYPE_SHA256:-f1ba7e2917ee1395618de20a98da0aa7c0fb1788927797651047c50502a37538}"
GRYPE_ARCH="${GRYPE_ARCH:-amd64}"
GRYPE_INSTALL_DIR="${GRYPE_INSTALL_DIR:-/usr/local/bin}"

BASE_URL="https://github.com/anchore/grype/releases/download/v${GRYPE_VERSION}"
TARBALL="grype_${GRYPE_VERSION}_linux_${GRYPE_ARCH}.tar.gz"

tmpdir="$(mktemp -d)"
trap 'rm -rf "${tmpdir}"' EXIT
cd "${tmpdir}"

download() {
    local url="$1"
    local out="$2"
    if command -v curl >/dev/null 2>&1; then
        curl -fsSL -o "${out}" "${url}"
    elif command -v wget >/dev/null 2>&1; then
        wget -q -O "${out}" "${url}"
    else
        echo "Need curl or wget to download Grype" >&2
        exit 1
    fi
}

download "${BASE_URL}/${TARBALL}" "${TARBALL}"
echo "${GRYPE_SHA256}  ${TARBALL}" | sha256sum -c -
tar -xzf "${TARBALL}" grype
install -d "${GRYPE_INSTALL_DIR}"
install -m 0755 grype "${GRYPE_INSTALL_DIR}/grype"
"${GRYPE_INSTALL_DIR}/grype" version
