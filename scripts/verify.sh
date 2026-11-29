#!/usr/bin/env bash
set -euo pipefail

project_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd "$project_root"

if (( $# > 1 )); then
    printf 'Expected one verification option. Run %s --help.\n' "$0" >&2
    exit 2
fi

case "${1:---full}" in
    --quick) tasks=(quickCheck --configuration-cache) ;;
    --full) tasks=(fullCheck compatibilityCheck) ;;
    --sonar) tasks=(sonarCheck) ;;
    --help)
        printf '%s\n' 'Usage: scripts/verify.sh [--quick|--full|--sonar|--help]' \
            'Full verification is the default. Use Azul Zulu 25 for Gradle.'
        exit 0
        ;;
    *)
        printf 'Unknown verification option %s.\n' "$1" >&2
        exit 2
        ;;
esac

java_command=${JAVA_HOME:+$JAVA_HOME/bin/}java
if ! command -v "$java_command" >/dev/null; then
    printf '%s\n' 'Set JAVA_HOME to an Azul Zulu 25 installation.' >&2
    exit 2
fi

if [[ ${1:---full} == --sonar && -z ${SONAR_TOKEN:-} ]]; then
    printf '%s\n' 'Set SONAR_TOKEN in the environment for local analysis.' >&2
    exit 2
fi

# Reuse the rootless Podman endpoint when no container endpoint was configured.
if [[ ${1:---full} != --quick ]]; then
    if [[ -z ${DOCKER_HOST:-} && ! -S /var/run/docker.sock ]] && command -v podman >/dev/null; then
        if podman_socket=$(podman info --format '{{.Host.RemoteSocket.Path}}'); then
            if [[ ! -S $podman_socket ]] && command -v systemctl >/dev/null; then
                systemctl --user start podman.socket
            fi
            if [[ -S $podman_socket ]]; then
                export DOCKER_HOST="unix://$podman_socket"
                if [[ $(podman info --format '{{.Host.Security.Rootless}}') == true ]]; then
                    export TESTCONTAINERS_RYUK_DISABLED=true
                fi
            fi
        fi
    fi
    if [[ -z ${DOCKER_HOST:-} && ! -S /var/run/docker.sock ]]; then
        printf '%s\n' 'Set DOCKER_HOST to a working Podman or Docker endpoint.' >&2
        exit 2
    fi
fi

exec ./gradlew "${tasks[@]}" --continue
