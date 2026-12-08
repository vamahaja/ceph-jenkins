#!/bin/bash
# Install a pinned Syft binary into /usr/local/bin.
# Intended to run as root during agent image build or Virt cloud-init.
set -euo pipefail

SYFT_VERSION="${SYFT_VERSION:-1.57.2}"
# sha256 of syft_${SYFT_VERSION}_linux_amd64.tar.gz from the GitHub release checksums.
SYFT_SHA256="${SYFT_SHA256:-ad92bd3ec1b94a3df01d4d0aec199afa9c42b72e86da436ff5f837914d32706b}"
SYFT_ARCH="${SYFT_ARCH:-amd64}"
SYFT_INSTALL_DIR="${SYFT_INSTALL_DIR:-/usr/local/bin}"

BASE_URL="https://github.com/anchore/syft/releases/download/v${SYFT_VERSION}"
TARBALL="syft_${SYFT_VERSION}_linux_${SYFT_ARCH}.tar.gz"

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
        echo "Need curl or wget to download Syft" >&2
        exit 1
    fi
}

download "${BASE_URL}/${TARBALL}" "${TARBALL}"
echo "${SYFT_SHA256}  ${TARBALL}" | sha256sum -c -
tar -xzf "${TARBALL}" syft
install -d "${SYFT_INSTALL_DIR}"
install -m 0755 syft "${SYFT_INSTALL_DIR}/syft"
"${SYFT_INSTALL_DIR}/syft" version
