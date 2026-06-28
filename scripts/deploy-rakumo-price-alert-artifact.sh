#!/usr/bin/env bash

set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
repo_root="$(cd "${script_dir}/.." && pwd)"

skip_build="${SKIP_BUILD:-0}"
confirm_publish="${CONFIRM_PUBLISH:-0}"
deploy_version="${RAKUMO_PRICE_ALERT_DEPLOY_VERSION:-${ETH_ALERT_DEPLOY_VERSION:-${DEPLOY_VERSION:-}}}"
artifact_name="${RAKUMO_PRICE_ALERT_ARTIFACT_NAME:-${ETH_ALERT_ARTIFACT_NAME:-rakumo-price-alert.apk}}"
release_name="${RAKUMO_PRICE_ALERT_RELEASE_NAME:-${ETH_ALERT_RELEASE_NAME:-rakumo-price-alert}}"
artifact_override="${RAKUMO_PRICE_ALERT_ARTIFACT_LOCAL_PATH:-${ETH_ALERT_ARTIFACT_LOCAL_PATH:-}}"
gradle_task="${RAKUMO_PRICE_ALERT_GRADLE_TASK:-${ETH_ALERT_GRADLE_TASK:-:app:assembleDebug}}"
downloads_remote="${DOWNLOADS_REMOTE:-ecs-user@139.196.167.200}"
downloads_dir="${DOWNLOADS_DIR:-/opt/claw-hub/downloads}"
downloads_ssh_port="${DOWNLOADS_SSH_PORT:-22}"
downloads_stage_dir="${DOWNLOADS_STAGE_DIR:-/tmp/rakumo-price-alert-deploy}"
remote_sudo_cmd="${REMOTE_SUDO_CMD:-sudo}"
releases_dir_name="${RELEASES_DIR_NAME:-releases}"
update_stable_alias="${UPDATE_STABLE_ALIAS:-1}"
deploy_keep_versions="${DEPLOY_KEEP_VERSIONS:-30}"
secrets_file="${RAKUMO_SECRETS_FILE:-${HOME}/.rakumo-secrets.yml}"
getui_app_id="${RAKUMO_PRICE_ALERT_GETUI_APPID:-${GETUI_APPID:-}}"

usage() {
  cat <<EOF_USAGE
Usage: $0 [--skip-build] [--confirm-publish] [--deploy-version VERSION]

Build a Rakumo Price Alert Android APK. By default this only writes a local
APK and SHA256 sidecar. Remote publishing requires --confirm-publish or
CONFIRM_PUBLISH=1.

Default published URLs:
  https://dl.cjj365.cc/releases/rakumo-price-alert/<version>/rakumo-price-alert.apk
  https://dl.cjj365.cc/releases/rakumo-price-alert/latest.json
  https://dl.cjj365.cc/releases/rakumo-price-alert/index.json
  https://dl.cjj365.cc/rakumo-price-alert.apk

Environment overrides:
  RAKUMO_PRICE_ALERT_GRADLE_TASK          Gradle task, default :app:assembleDebug
  RAKUMO_PRICE_ALERT_ARTIFACT_LOCAL_PATH  Use existing APK
  RAKUMO_PRICE_ALERT_DEPLOY_VERSION       Explicit deploy version
  RAKUMO_PRICE_ALERT_ARTIFACT_NAME        Remote APK filename
  RAKUMO_PRICE_ALERT_RELEASE_NAME         Release folder name
  ETH_ALERT_*                            Deprecated aliases kept for compatibility
  DOWNLOADS_REMOTE               default ecs-user@139.196.167.200
  DOWNLOADS_DIR                  default /opt/claw-hub/downloads
  DOWNLOADS_SSH_PORT             default 22
  DEPLOY_KEEP_VERSIONS           default 30, set 0 to disable pruning
EOF_USAGE
}

shell_escape() {
  local value="$1"
  printf "'%s'" "${value//\'/\'\\\'\'}"
}

read_yaml_scalar() {
  local key="$1"
  local file="$2"
  if [[ ! -f "${file}" ]]; then
    return 1
  fi
  awk -F: -v key="${key}" '
    $1 == key {
      value = substr($0, index($0, ":") + 1)
      gsub(/^[[:space:]]+|[[:space:]]+$/, "", value)
      gsub(/^["'\'']|["'\'']$/, "", value)
      print value
      exit
    }
  ' "${file}"
}

load_getui_app_id() {
  if [[ -n "${getui_app_id}" ]]; then
    return 0
  fi
  getui_app_id="$(read_yaml_scalar GETUI_APPID "${secrets_file}" || true)"
}

generate_deploy_version() {
  local timestamp
  local git_sha
  timestamp="$(date -u +%Y%m%dT%H%M%SZ)"
  git_sha="$(git -C "${repo_root}" rev-parse --short=8 HEAD 2>/dev/null || true)"
  if [[ -z "${git_sha}" ]]; then
    git_sha="nogit"
  fi
  printf 'rakumo-price-alert-%s-%s\n' "${timestamp}" "${git_sha}"
}

build_artifact() {
  local output_artifact="$1"
  local apk_dir
  local apk_candidates=()

  cd "${repo_root}"
  load_getui_app_id
  if [[ -z "${getui_app_id}" ]]; then
    echo "GETUI_APPID is required to build a publishable Rakumo Price Alert APK." >&2
    echo "Set GETUI_APPID, RAKUMO_PRICE_ALERT_GETUI_APPID, or ${secrets_file}." >&2
    exit 1
  fi
  ./gradlew "${gradle_task}" "-PGETUI_APPID=${getui_app_id}"

  case "${gradle_task}" in
    *Release*) apk_dir="${repo_root}/app/build/outputs/apk/release" ;;
    *) apk_dir="${repo_root}/app/build/outputs/apk/debug" ;;
  esac

  shopt -s nullglob
  apk_candidates=("${apk_dir}"/*.apk)
  shopt -u nullglob

  if [[ ${#apk_candidates[@]} -eq 0 ]]; then
    echo "APK output not found under: ${apk_dir}" >&2
    exit 1
  fi

  mkdir -p "$(dirname "${output_artifact}")"
  cp "${apk_candidates[0]}" "${output_artifact}"
  chmod 0644 "${output_artifact}"
}

publish_artifact() {
  local local_artifact="$1"
  local sha256_sidecar="${local_artifact}.sha256"
  local sha256_value
  sha256_value="$(cat "${sha256_sidecar}")"

  local remote_tmp="${downloads_stage_dir}/.${artifact_name}.tmp.$$"
  local remote_sha_tmp="${downloads_stage_dir}/.${artifact_name}.sha256.tmp.$$"
  local remote_meta_dir="${downloads_dir}/${releases_dir_name}/${release_name}"
  local remote_release_dir="${remote_meta_dir}/${deploy_version}"
  local remote_final="${remote_release_dir}/${artifact_name}"
  local remote_sha_final="${remote_final}.sha256"
  local remote_alias="${downloads_dir}/${artifact_name}"
  local remote_alias_sha="${remote_alias}.sha256"
  local artifact_url="https://dl.cjj365.cc/${releases_dir_name}/${release_name}/${deploy_version}/${artifact_name}"
  local sha256_url="${artifact_url}.sha256"
  local published_at
  published_at="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

  ssh -p "${downloads_ssh_port}" "${downloads_remote}" \
    "install -d -m 0755 $(shell_escape "${downloads_stage_dir}") && \
     ${remote_sudo_cmd} install -d -m 0755 $(shell_escape "${remote_release_dir}") && \
     if ${remote_sudo_cmd} test -e $(shell_escape "${remote_final}"); then \
       echo 'release artifact already exists: ${remote_final}' >&2; exit 2; \
     fi"

  scp -P "${downloads_ssh_port}" "${local_artifact}" "${downloads_remote}:${remote_tmp}"
  scp -P "${downloads_ssh_port}" "${sha256_sidecar}" "${downloads_remote}:${remote_sha_tmp}"

  if [[ "${update_stable_alias}" == "1" || "${update_stable_alias}" == "true" || "${update_stable_alias}" == "True" ]]; then
    ssh -p "${downloads_ssh_port}" "${downloads_remote}" \
      "${remote_sudo_cmd} mv $(shell_escape "${remote_tmp}") $(shell_escape "${remote_final}") && \
       ${remote_sudo_cmd} mv $(shell_escape "${remote_sha_tmp}") $(shell_escape "${remote_sha_final}") && \
       ${remote_sudo_cmd} chmod 0644 $(shell_escape "${remote_final}") $(shell_escape "${remote_sha_final}") && \
       ${remote_sudo_cmd} ln -sfn $(shell_escape "${remote_final}") $(shell_escape "${remote_alias}") && \
       ${remote_sudo_cmd} ln -sfn $(shell_escape "${remote_sha_final}") $(shell_escape "${remote_alias_sha}")"
  else
    ssh -p "${downloads_ssh_port}" "${downloads_remote}" \
      "${remote_sudo_cmd} mv $(shell_escape "${remote_tmp}") $(shell_escape "${remote_final}") && \
       ${remote_sudo_cmd} mv $(shell_escape "${remote_sha_tmp}") $(shell_escape "${remote_sha_final}") && \
       ${remote_sudo_cmd} chmod 0644 $(shell_escape "${remote_final}") $(shell_escape "${remote_sha_final}")"
  fi

  ssh -p "${downloads_ssh_port}" "${downloads_remote}" \
    "${remote_sudo_cmd} python3 - <<'PY'
import json
import shutil
from pathlib import Path

meta_dir = Path($(shell_escape "${remote_meta_dir}"))
index_json = meta_dir / 'index.json'
latest_json = meta_dir / 'latest.json'
version = $(shell_escape "${deploy_version}")
artifact_url = $(shell_escape "${artifact_url}")
sha256_url = $(shell_escape "${sha256_url}")
sha256 = $(shell_escape "${sha256_value}")
published_at = $(shell_escape "${published_at}")
keep_count = int($(shell_escape "${deploy_keep_versions}"))

meta_dir.mkdir(parents=True, exist_ok=True)
entry = {
    'version': version,
    'artifact_url': artifact_url,
    'sha256_url': sha256_url,
    'sha256': sha256,
    'published_at': published_at,
}

data = json.loads(index_json.read_text()) if index_json.exists() else {'runtime': 'rakumo-price-alert', 'versions': []}
versions = [item for item in data.get('versions', []) if item.get('version') != version]
versions.insert(0, entry)
trimmed = []
if keep_count > 0:
    trimmed = versions[keep_count:]
    versions = versions[:keep_count]

data['runtime'] = 'rakumo-price-alert'
data['versions'] = versions
index_json.write_text(json.dumps(data, indent=2) + '\\n')
latest_json.write_text(json.dumps({'runtime': 'rakumo-price-alert', **entry}, indent=2) + '\\n')

for item in trimmed:
    old_version = item.get('version')
    if old_version:
        old_dir = meta_dir / old_version
        if old_dir.is_dir():
            shutil.rmtree(old_dir)
PY"

  echo "Published Rakumo Price Alert deploy version: ${deploy_version}"
  echo "Immutable artifact URL: ${artifact_url}"
  echo "Latest metadata URL: https://dl.cjj365.cc/${releases_dir_name}/${release_name}/latest.json"
  echo "Version index URL: https://dl.cjj365.cc/${releases_dir_name}/${release_name}/index.json"
  if [[ "${update_stable_alias}" == "1" || "${update_stable_alias}" == "true" || "${update_stable_alias}" == "True" ]]; then
    echo "Stable alias URL: https://dl.cjj365.cc/${artifact_name}"
  fi
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --confirm-publish)
      confirm_publish=1
      shift
      ;;
    --skip-build)
      skip_build=1
      shift
      ;;
    --deploy-version)
      deploy_version="${2:-}"
      if [[ -z "${deploy_version}" ]]; then
        echo "--deploy-version requires a value" >&2
        exit 2
      fi
      shift 2
      ;;
    --deploy-version=*)
      deploy_version="${1#*=}"
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "unknown argument: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if [[ -z "${deploy_version}" ]]; then
  deploy_version="$(generate_deploy_version)"
fi

if [[ ! "${deploy_version}" =~ ^[A-Za-z0-9._-]+$ ]]; then
  echo "deploy version contains unsupported characters: ${deploy_version}" >&2
  exit 2
fi

if [[ ! "${deploy_keep_versions}" =~ ^[0-9]+$ ]]; then
  echo "DEPLOY_KEEP_VERSIONS must be a non-negative integer: ${deploy_keep_versions}" >&2
  exit 2
fi

local_artifact="${artifact_override}"
if [[ -z "${local_artifact}" ]]; then
  local_artifact="${repo_root}/tmp/${artifact_name}"
fi

if [[ "${skip_build}" != "1" ]]; then
  build_artifact "${local_artifact}"
fi

if [[ ! -f "${local_artifact}" ]]; then
  echo "artifact not found: ${local_artifact}" >&2
  exit 1
fi

sha256sum "${local_artifact}" | awk '{print $1}' > "${local_artifact}.sha256"
echo "Artifact SHA256: $(cat "${local_artifact}.sha256")"

if [[ "${confirm_publish}" != "1" && "${confirm_publish}" != "true" && "${confirm_publish}" != "True" ]]; then
  echo "Built local artifact only; remote publish is blocked unless --confirm-publish or CONFIRM_PUBLISH=1 is set."
  echo "Local artifact: ${local_artifact}"
  echo "SHA256 sidecar: ${local_artifact}.sha256"
  exit 0
fi

publish_artifact "${local_artifact}"
