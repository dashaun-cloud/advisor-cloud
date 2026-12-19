#!/usr/bin/env bash
# Verifies the SLSA Build Level 3 GitHub Artifact Attestations of an
# advisor-cloud JAR before deployment: SLSA build provenance and CycloneDX SBOM
# attestation, both signed by the central isolated reusable workflow in
# dashaun-cloud/.github on GitHub-hosted runners.
#
# Usage:
#   scripts/verify-provenance.sh <path/to/advisor-cloud-X.Y.Z.jar>
#   scripts/verify-provenance.sh <tag>      # downloads the JAR from tetsube Nexus, e.g. v0.1.0
#
# Environment overrides:
#   NEXUS_URL          Base URL of tetsube Nexus (default: http://tetsube:8081)
#   NEXUS_RELEASE_REPO Hosted Maven release repository (default: maven-releases)
#   OWNER / REPO       GitHub owner/repository (default: dashaun-cloud/advisor-cloud)
#
# Needs the gh CLI, authenticated (gh auth login, or GH_TOKEN in CI).
# Exits non-zero if either attestation is missing or does not verify.
set -euo pipefail

OWNER="${OWNER:-dashaun-cloud}"
REPO="${REPO:-${OWNER}/advisor-cloud}"
SIGNER_WORKFLOW="${SIGNER_WORKFLOW:-dashaun-cloud/.github/.github/workflows/slsa-maven-release.yml}"
CYCLONEDX_PREDICATE="https://cyclonedx.org/bom"
NEXUS_URL="${NEXUS_URL:-http://tetsube:8081}"
NEXUS_RELEASE_REPO="${NEXUS_RELEASE_REPO:-maven-releases}"
GROUP_PATH="cloud/dashaun"
ARTIFACT_ID="advisor-cloud"

if [ "$#" -ne 1 ]; then
    echo "usage: $0 <jar-path | tag>" >&2
    exit 2
fi

target="$1"
if [ -f "${target}" ]; then
    jar="${target}"
else
    tag="${target}"
    version="${tag#v}"
    download_dir="$(mktemp -d)"
    trap 'rm -rf "${download_dir}"' EXIT
    jar_name="${ARTIFACT_ID}-${version}.jar"
    jar_url="${NEXUS_URL%/}/repository/${NEXUS_RELEASE_REPO}/${GROUP_PATH}/${ARTIFACT_ID}/${version}/${jar_name}"
    echo "Downloading ${jar_name} from ${jar_url}"
    curl -fsSL -o "${download_dir}/${jar_name}" "${jar_url}"
    jar="${download_dir}/${jar_name}"
fi

common=(
    --repo "${REPO}"
    --signer-workflow "${SIGNER_WORKFLOW}"
    --deny-self-hosted-runners
)

echo "Verifying SLSA L3 build provenance for ${jar}"
gh attestation verify "${jar}" "${common[@]}"

echo "Verifying CycloneDX SBOM attestation for ${jar}"
gh attestation verify "${jar}" "${common[@]}" --predicate-type "${CYCLONEDX_PREDICATE}"

echo "OK: ${jar} has verified SLSA L3 provenance and SBOM attestations from ${SIGNER_WORKFLOW}"
