#!/usr/bin/env bash
# Generates a throwaway self-signed certificate for the local HTTPS dev
# servers (WebXR needs a secure context when the page is opened from a phone
# on the LAN). The files are gitignored (*.pem) and never committed — every
# developer gets their own. Safe to re-run; existing files are kept unless
# --force is given.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
KEY="$ROOT/localhost-key.pem"
CERT="$ROOT/localhost-cert.pem"

if [[ -f "$KEY" && -f "$CERT" && "${1:-}" != "--force" ]]; then
    echo "Dev certificate already present: $CERT (use --force to regenerate)"
    exit 0
fi

if ! command -v openssl >/dev/null 2>&1; then
    echo "openssl not found; install it or let the dev server fall back to HTTP." >&2
    exit 1
fi

openssl req -x509 -newkey rsa:2048 -nodes -sha256 -days 365 \
    -subj "/CN=localhost" \
    -addext "subjectAltName=DNS:localhost,IP:127.0.0.1" \
    -keyout "$KEY" -out "$CERT" >/dev/null 2>&1
chmod 600 "$KEY"
echo "Generated $CERT (valid 365 days, localhost only)"
