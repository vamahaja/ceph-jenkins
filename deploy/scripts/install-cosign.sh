#!/bin/bash
# Install a pinned Cosign binary into /usr/local/bin.
# Intended to run as root during agent image build or Virt cloud-init.
set -euo pipefail

COSIGN_VERSION="${COSIGN_VERSION:-2.6.2}"
COSIGN_ARCH="${COSIGN_ARCH:-$(uname -m)}"
COSIGN_INSTALL_DIR="${COSIGN_INSTALL_DIR:-/usr/local/bin}"

case "${COSIGN_ARCH}" in
    amd64|x86_64)
        COSIGN_ARCH="amd64"
        COSIGN_SHA256="${COSIGN_SHA256:-d437b8f0d30f5dec169337607fcfa0238de1348503e175f1bb5b94330b1ee409}"
        ;;
    arm64|aarch64)
        COSIGN_ARCH="arm64"
        COSIGN_SHA256="${COSIGN_SHA256:-3dee37fce75fcf51b00b985dbc64df15c30cf35d9ca9c5cdbf3e8e867a22e43f}"
        ;;
    *)
        echo "Unsupported architecture: ${COSIGN_ARCH}" >&2
        exit 1
        ;;
esac

BASE_URL="https://github.com/sigstore/cosign/releases/download/v${COSIGN_VERSION}"
BINARY="cosign-linux-${COSIGN_ARCH}"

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
        echo "Need curl or wget to download Cosign" >&2
        exit 1
    fi
}

download "${BASE_URL}/${BINARY}" "${BINARY}"
echo "${COSIGN_SHA256}  ${BINARY}" | sha256sum -c -
install -d "${COSIGN_INSTALL_DIR}"
install -m 0755 "${BINARY}" "${COSIGN_INSTALL_DIR}/cosign"
"${COSIGN_INSTALL_DIR}/cosign" version
