#!/usr/bin/env bash

set -Eeuo pipefail

ROOT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
CHECK_ONLY=false

usage() {
    cat <<'EOF'
Usage: bash ./install-dependencies.sh [--check-only]

Installs the system tools needed to build and test AAscreen, then downloads the
Gradle version pinned by ./gradlew. Supported package managers are apt, dnf,
pacman, zypper, apk and Homebrew.

  --check-only  Check requirements without installing anything.
EOF
}

if [[ "${1:-}" == "--check-only" ]]; then
    CHECK_ONLY=true
elif [[ $# -ne 0 ]]; then
    usage >&2
    exit 2
fi

java_major() {
    if ! command -v java >/dev/null 2>&1; then
        echo 0
        return
    fi

    local version
    version="$(java -version 2>&1 | awk -F '"' '/version/ { print $2; exit }')"
    if [[ "$version" == 1.* ]]; then
        echo "${version#1.}" | cut -d. -f1
    else
        echo "$version" | cut -d. -f1
    fi
}

as_root() {
    if [[ "$(id -u)" -eq 0 ]]; then
        "$@"
    elif command -v sudo >/dev/null 2>&1; then
        sudo "$@"
    else
        echo "Error: installing system packages requires root privileges or sudo." >&2
        exit 1
    fi
}

install_dependencies() {
    case "$(uname -s)" in
        Darwin)
            if ! command -v brew >/dev/null 2>&1; then
                echo "Error: install Homebrew first: https://brew.sh/" >&2
                exit 1
            fi
            brew install openjdk@21 git python3 curl
            ;;
        Linux)
            if command -v apt-get >/dev/null 2>&1; then
                as_root apt-get update
                as_root apt-get install -y ca-certificates curl git unzip python3

                if apt-cache show openjdk-21-jdk >/dev/null 2>&1; then
                    as_root apt-get install -y openjdk-21-jdk
                elif [[ "${ID:-}" == "raspbian" || "${ID:-}" == "debian" || "${ID:-}" == "ubuntu" ]]; then
                    echo "OpenJDK 21 is not available in the base APT repository."
                    echo "Adding the Adoptium repository for Temurin 21..."
                    as_root apt-get install -y gpg

                    if [[ -z "${VERSION_CODENAME:-}" ]]; then
                        echo "Error: cannot determine the Debian/Raspbian release codename." >&2
                        exit 1
                    fi

                    key_file="$(mktemp)"
                    signed_key_file="$(mktemp)"
                    trap 'rm -f "$key_file" "$signed_key_file"' RETURN
                    curl -fsSL https://packages.adoptium.net/artifactory/api/gpg/key/public -o "$key_file"
                    gpg --batch --yes --dearmor --output "$signed_key_file" "$key_file"

                    as_root install -d -m 0755 /etc/apt/keyrings
                    as_root install -m 0644 "$signed_key_file" /etc/apt/keyrings/adoptium.gpg
                    printf 'deb [signed-by=/etc/apt/keyrings/adoptium.gpg] https://packages.adoptium.net/artifactory/deb %s main\n' \
                        "$VERSION_CODENAME" | as_root tee /etc/apt/sources.list.d/adoptium.list >/dev/null
                    as_root apt-get update
                    as_root apt-get install -y temurin-21-jdk
                else
                    echo "Error: package openjdk-21-jdk is not available in your APT sources." >&2
                    echo "Enable a repository providing OpenJDK 21, then run this script again." >&2
                    exit 1
                fi
            elif command -v dnf >/dev/null 2>&1; then
                as_root dnf install -y java-21-openjdk-devel ca-certificates curl git unzip python3
            elif command -v zypper >/dev/null 2>&1; then
                as_root zypper --non-interactive install java-21-openjdk-devel ca-certificates curl git unzip python3
            elif command -v pacman >/dev/null 2>&1; then
                as_root pacman -Sy --needed --noconfirm jdk21-openjdk ca-certificates curl git unzip python
            elif command -v apk >/dev/null 2>&1; then
                as_root apk add --no-cache openjdk21 ca-certificates curl git unzip python3
            else
                echo "Error: no supported package manager was found." >&2
                exit 1
            fi
            ;;
        *)
            echo "Error: this installer supports Linux and macOS. On Windows, install JDK 21 and Python 3." >&2
            exit 1
            ;;
    esac
}

if [[ -r /etc/os-release ]]; then
    . /etc/os-release
fi

if [[ "${ID:-}" == "raspbian" && "$(uname -m)" != "aarch64" ]]; then
    echo "Error: 64-bit Raspberry Pi OS is required (uname -m must report aarch64)." >&2
    exit 1
fi

missing_tools=()
for tool in git curl python3 unzip; do
    command -v "$tool" >/dev/null 2>&1 || missing_tools+=("$tool")
done

major="$(java_major)"
if [[ "$CHECK_ONLY" == false && ( ${#missing_tools[@]} -ne 0 || "$major" -lt 21 ) ]]; then
    install_dependencies
fi

# brew --prefix reports a formula's expected path even when it is not installed.
if [[ "$(uname -s)" == "Darwin" ]] && command -v brew >/dev/null 2>&1; then
    brew_java_home="$(brew --prefix --installed openjdk@21 2>/dev/null || true)"
    if [[ -x "$brew_java_home/bin/java" ]]; then
        export JAVA_HOME="$brew_java_home"
        export PATH="$JAVA_HOME/bin:$PATH"
    fi
fi

major="$(java_major)"
if [[ "$major" -lt 21 ]]; then
    echo "Error: JDK 21 or newer is required; found Java major version $major." >&2
    echo "Set JAVA_HOME and PATH to a JDK 21 installation, then try again." >&2
    exit 1
fi

for tool in git curl python3 unzip; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        echo "Error: required tool '$tool' is still unavailable." >&2
        exit 1
    fi
done

echo "Java: $(java -version 2>&1 | head -n 1)"

if [[ "$CHECK_ONLY" == false ]]; then
    echo "Downloading the project Gradle distribution..."
    bash "$ROOT_DIR/gradlew" --version
else
    echo "System dependencies are available."
fi
