#!/usr/bin/env bash
# Idempotent quick-deploy script for SimCity Auto python-brain on Debian 12+ VPS.
# Supports environment variable overrides for rapid VPS migration:
#   REPO_DIR, DATA_DIR, APP_PORT, HTTPS_PORT, DOMAIN, API_TOKEN, SERVICE_USER

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEFAULT_REPO_DIR="$(cd "${SCRIPT_DIR}/../.." && pwd)"
REPO_DIR="${REPO_DIR:-${DEFAULT_REPO_DIR}}"
BRAIN_DIR="${REPO_DIR}/python-brain"
VENV_DIR="${BRAIN_DIR}/.venv"
ENV_FILE="${BRAIN_DIR}/.env"

APP_PORT="${APP_PORT:-8000}"
HTTPS_PORT="${HTTPS_PORT:-8443}"
DOMAIN="${DOMAIN:-}"
PROVIDED_API_TOKEN="${API_TOKEN:-}"

SERVICE_NAME="simcity-brain"
SERVICE_UNIT="/etc/systemd/system/${SERVICE_NAME}.service"
CADDYFILE="/etc/caddy/Caddyfile"

log() {
    printf '[deploy_vps] %s\n' "$*"
}

die() {
    printf '[deploy_vps] ERROR: %s\n' "$*" >&2
    exit 1
}

validate_port() {
    local name="$1"
    local val="$2"
    if [[ ! "${val}" =~ ^[0-9]+$ ]] || (( val < 1 || val > 65535 )); then
        die "${name} must be an integer between 1 and 65535 (got '${val}')."
    fi
}

is_valid_ipv4() {
    local ip="$1"
    local o1 o2 o3 o4
    if [[ ! "${ip}" =~ ^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$ ]]; then
        return 1
    fi
    o1="${BASH_REMATCH[1]}"
    o2="${BASH_REMATCH[2]}"
    o3="${BASH_REMATCH[3]}"
    o4="${BASH_REMATCH[4]}"
    (( 10#${o1} <= 255 && 10#${o2} <= 255 && 10#${o3} <= 255 && 10#${o4} <= 255 ))
}

detect_public_ipv4() {
    local providers=(
        "https://api.ipify.org"
        "https://ipv4.icanhazip.com"
        "https://ifconfig.me/ip"
        "https://checkip.amazonaws.com"
    )
    local url candidate
    for url in "${providers[@]}"; do
        candidate="$(curl -4 -fsSL --connect-timeout 5 --max-time 8 "${url}" 2>/dev/null | tr -d '[:space:]' || true)"
        if is_valid_ipv4 "${candidate}"; then
            printf '%s\n' "${candidate}"
            return 0
        fi
    done
    return 1
}

run_root() {
    if (( EUID == 0 )); then
        "$@"
    else
        sudo "$@"
    fi
}

run_as_service_user() {
    if (( EUID == 0 )) && [[ "${RUN_USER}" != "root" ]]; then
        runuser -u "${RUN_USER}" -- "$@"
    else
        "$@"
    fi
}

resolve_runtime_identity() {
    if (( EUID == 0 )); then
        if [[ -n "${SERVICE_USER:-}" ]]; then
            RUN_USER="${SERVICE_USER}"
        elif [[ -n "${SUDO_USER:-}" && "${SUDO_USER}" != "root" ]]; then
            RUN_USER="${SUDO_USER}"
        else
            RUN_USER="root"
        fi
    else
        if ! command -v sudo >/dev/null 2>&1; then
            die "Must run as root or have 'sudo' installed."
        fi
        sudo -v || die "Failed to acquire sudo privileges."
        RUN_USER="${SERVICE_USER:-$(id -un)}"
    fi

    if ! id "${RUN_USER}" >/dev/null 2>&1; then
        die "Target service user '${RUN_USER}' does not exist."
    fi

    RUN_GROUP="$(id -gn "${RUN_USER}")"
    RUN_HOME="$(getent passwd "${RUN_USER}" | cut -d: -f6)"
    if [[ -z "${RUN_HOME}" ]]; then
        RUN_HOME="${HOME:-/root}"
    fi

    if [[ "${RUN_USER}" == "root" ]]; then
        DATA_DIR="${DATA_DIR:-/root/simcity-data}"
    else
        DATA_DIR="${DATA_DIR:-${RUN_HOME}/simcity-data}"
    fi
}

check_prerequisites() {
    if [[ ! -f "${BRAIN_DIR}/pyproject.toml" ]]; then
        die "Could not find ${BRAIN_DIR}/pyproject.toml. Set REPO_DIR to the repository root."
    fi
    if ! command -v apt-get >/dev/null 2>&1; then
        die "apt-get is required (this script targets Debian 12+ VPS environments)."
    fi
    validate_port "APP_PORT" "${APP_PORT}"
    validate_port "HTTPS_PORT" "${HTTPS_PORT}"
}

install_system_packages() {
    log "Installing system dependencies via apt-get..."
    run_root env DEBIAN_FRONTEND=noninteractive apt-get update -y
    run_root env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        git \
        python3 \
        python3-venv \
        python3-pip \
        libglib2.0-0 \
        caddy \
        curl \
        openssl
}

resolve_domain() {
    if [[ -n "${DOMAIN}" ]]; then
        DOMAIN="${DOMAIN#https://}"
        DOMAIN="${DOMAIN#http://}"
        DOMAIN="${DOMAIN%%/*}"
        DOMAIN="${DOMAIN%%:*}"
        if [[ -z "${DOMAIN}" ]]; then
            die "Provided DOMAIN is empty after normalization."
        fi
        log "Using configured DOMAIN=${DOMAIN}"
        return 0
    fi

    log "DOMAIN not set; detecting public IPv4 for sslip.io..."
    local public_ip
    if ! public_ip="$(detect_public_ipv4)"; then
        die "Failed to detect public IPv4 from all fallback providers. Re-run with DOMAIN=your-domain.example.com"
    fi
    DOMAIN="${public_ip//./-}.sslip.io"
    log "Auto-configured DOMAIN=${DOMAIN}"
}

setup_python_venv() {
    log "Setting up Python virtual environment in ${VENV_DIR}..."
    if [[ ! -x "${VENV_DIR}/bin/python" ]]; then
        run_as_service_user python3 -m venv "${VENV_DIR}"
    fi
    run_as_service_user "${VENV_DIR}/bin/python" -m pip install --upgrade pip
    run_as_service_user "${VENV_DIR}/bin/pip" install -e "${BRAIN_DIR}"

    log "Running FastAPI + OpenCV smoke import check..."
    run_as_service_user "${VENV_DIR}/bin/python" -c \
        "import fastapi, cv2; print('Smoke OK: fastapi=' + fastapi.__version__ + ', cv2=' + cv2.__version__)"
}

setup_data_and_env() {
    log "Preparing external data directory ${DATA_DIR}..."
    run_root mkdir -p "${DATA_DIR}"
    run_root chown -R "${RUN_USER}:${RUN_GROUP}" "${DATA_DIR}"
    run_root chmod 750 "${DATA_DIR}"

    local db_file_path="${DB_PATH:-${DATA_DIR}/state.db}"

    if [[ -f "${ENV_FILE}" ]]; then
        log "Existing ${ENV_FILE} detected; preserving current configuration (no overwrite)."
        if [[ -n "${PROVIDED_API_TOKEN}" ]]; then
            log "NOTE: API_TOKEN env override ignored because ${ENV_FILE} already exists. Remove/backup ${ENV_FILE} to regenerate."
        fi
    else
        local token_value="${PROVIDED_API_TOKEN}"
        if [[ -z "${token_value}" ]]; then
            token_value="$(openssl rand -hex 32)"
            log "Generated a fresh 256-bit API_TOKEN for ${ENV_FILE}."
        else
            log "Writing caller-supplied API_TOKEN into new ${ENV_FILE}."
        fi

        # Env var names strictly match python-brain/.env.example and python-brain/app/config.py.
        local tmp_env
        tmp_env="$(mktemp)"
        chmod 600 "${tmp_env}"
        cat >"${tmp_env}" <<EOF
# Managed by python-brain/scripts/deploy_vps.sh (never commit this file).
API_TOKEN=${token_value}
DB_PATH=${db_file_path}
TEMPLATES_DIR=${BRAIN_DIR}/assets/templates
HOST=127.0.0.1
PORT=${APP_PORT}
LOG_LEVEL=INFO

# Optional OpenAI-compatible VLM deadlock fallback (leave VLM_API_KEY empty for safe Noop stub)
VLM_API_BASE_URL=
VLM_API_KEY=
VLM_MODEL=gpt-4o-mini
VLM_TIMEOUT_SEC=10.0
VLM_MIN_INTERVAL_SEC=60.0

# Optional debug frame capture for UI template cropping (leave dir empty to disable)
DEBUG_SAVE_FRAMES_DIR=
DEBUG_SAVE_FRAMES_MAX=50
EOF
        run_root install -m 600 -o "${RUN_USER}" -g "${RUN_GROUP}" "${tmp_env}" "${ENV_FILE}"
        rm -f "${tmp_env}"
    fi

    run_root chown "${RUN_USER}:${RUN_GROUP}" "${ENV_FILE}"
    run_root chmod 600 "${ENV_FILE}"
}

configure_systemd_service() {
    log "Writing systemd service unit ${SERVICE_UNIT}..."
    local tmp_unit
    tmp_unit="$(mktemp)"
    cat >"${tmp_unit}" <<EOF
[Unit]
Description=SimCity Auto Python Brain (FastAPI)
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=${RUN_USER}
Group=${RUN_GROUP}
WorkingDirectory=${BRAIN_DIR}
EnvironmentFile=${ENV_FILE}
ExecStart=${VENV_DIR}/bin/uvicorn app.main:app --host 127.0.0.1 --port ${APP_PORT} --workers 1
Restart=always
RestartSec=3
NoNewPrivileges=true

[Install]
WantedBy=multi-user.target
EOF

    run_root install -m 644 "${tmp_unit}" "${SERVICE_UNIT}"
    rm -f "${tmp_unit}"

    run_root systemctl daemon-reload
    run_root systemctl enable --now "${SERVICE_NAME}.service"
    run_root systemctl restart "${SERVICE_NAME}.service"

    local _
    for _ in 1 2 3 4 5 6 7 8 9 10; do
        if curl -fsS --max-time 2 "http://127.0.0.1:${APP_PORT}/health" >/dev/null 2>&1; then
            log "${SERVICE_NAME}.service is healthy on 127.0.0.1:${APP_PORT}."
            return 0
        fi
        sleep 1
    done
    die "${SERVICE_NAME}.service failed local health check on 127.0.0.1:${APP_PORT}. Inspect: journalctl -u ${SERVICE_NAME} -n 50 --no-pager"
}

configure_caddy() {
    log "Configuring Caddy reverse proxy with strict path whitelist..."
    run_root mkdir -p /etc/caddy

    if run_root test -s "${CADDYFILE}"; then
        local backup_path
        backup_path="${CADDYFILE}.$(date +%Y%m%d%H%M%S).bak"
        run_root cp -a "${CADDYFILE}" "${backup_path}"
        log "Backed up existing ${CADDYFILE} to ${backup_path}"
    fi

    local site_address="${DOMAIN}"
    if [[ "${HTTPS_PORT}" != "443" ]]; then
        site_address="${DOMAIN}:${HTTPS_PORT}"
    fi

    local tmp_caddy
    tmp_caddy="$(mktemp)"
    cat >"${tmp_caddy}" <<EOF
{
    https_port ${HTTPS_PORT}
}

${site_address} {
    @health {
        method GET HEAD
        path /health
    }
    @status {
        method GET HEAD
        path /v1/status
    }
    @tick {
        method POST
        path /v1/agent/tick
    }
    # Reserved for Task #3 mobile Web console (/console UI + Bearer-protected /v1/admin/* API).
    @console {
        method GET HEAD
        path /console /console/*
    }
    @admin {
        method GET POST PUT PATCH DELETE OPTIONS
        path /v1/admin/*
    }

    handle @health {
        reverse_proxy 127.0.0.1:${APP_PORT}
    }

    handle @status {
        reverse_proxy 127.0.0.1:${APP_PORT}
    }

    handle @tick {
        reverse_proxy 127.0.0.1:${APP_PORT}
    }

    handle @console {
        reverse_proxy 127.0.0.1:${APP_PORT}
    }

    handle @admin {
        reverse_proxy 127.0.0.1:${APP_PORT}
    }

    handle {
        abort
    }
}
EOF

    if ! run_root caddy validate --config "${tmp_caddy}" --adapter caddyfile; then
        rm -f "${tmp_caddy}"
        die "Generated Caddyfile failed validation; aborting before modifying ${CADDYFILE}."
    fi

    run_root install -m 644 "${tmp_caddy}" "${CADDYFILE}"
    rm -f "${tmp_caddy}"

    run_root caddy validate --config "${CADDYFILE}" --adapter caddyfile
    run_root systemctl enable --now caddy.service
    run_root systemctl restart caddy.service
    log "Caddy validated and restarted."
}

print_summary() {
    local public_url="https://${DOMAIN}"
    if [[ "${HTTPS_PORT}" != "443" ]]; then
        public_url="https://${DOMAIN}:${HTTPS_PORT}"
    fi

    cat <<EOF

====================================================================
SimCity Auto python-brain deployment complete!
====================================================================
- Repository Dir : ${REPO_DIR}
- Data Dir       : ${DATA_DIR}
- Env File       : ${ENV_FILE} (chmod 600)
- Backend Bind   : 127.0.0.1:${APP_PORT} (loopback only)
- Public HTTPS   : ${public_url}

Next verification commands:
  1) Local health check:
     curl -fsS http://127.0.0.1:${APP_PORT}/health
  2) Public HTTPS health check (ensure firewall opens TCP 80 for ACME & TCP ${HTTPS_PORT}):
     curl -fsS ${public_url}/health
  3) Android App Server URL:
     ${public_url}
  4) View API_TOKEN (keep private, never commit):
     grep '^API_TOKEN=' "${ENV_FILE}"
  5) Tail service logs:
     journalctl -u ${SERVICE_NAME} -f
     journalctl -u caddy -f
====================================================================
EOF
}

main() {
    resolve_runtime_identity
    check_prerequisites
    install_system_packages
    resolve_domain
    setup_python_venv
    setup_data_and_env
    configure_systemd_service
    configure_caddy
    print_summary
}

main "$@"
