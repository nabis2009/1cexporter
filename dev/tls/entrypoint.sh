#!/usr/bin/env sh

set -eu

CERTS_DIR=/certs
DAYS=3650
CA_SUBJ="/CN=1cexporter-dev-ca"
SERVER_SUBJ="/CN=1cexporter-dev"

# SAN: all service names + localhost + common dev IPs
EXTRA_IP="${EXTRA_SAN_IP:-}"
SAN="subjectAltName=DNS:clickhouse,DNS:elasticsearch,DNS:opensearch,DNS:logstash,DNS:loki,DNS:alloy,DNS:victorialogs,DNS:tls-proxy,DNS:localhost,IP:127.0.0.1,IP:::1${EXTRA_IP:+,IP:${EXTRA_IP}}"

# ============================================
# 1. CA certificate
# ============================================
echo '[+] CA certificate and key'

if [ ! -f "${CERTS_DIR}/ca.key" ]; then
    openssl genrsa -out "${CERTS_DIR}/ca.key" 2048 2>/dev/null
    openssl req -new -x509 -key "${CERTS_DIR}/ca.key" -out "${CERTS_DIR}/ca.crt" \
        -days "${DAYS}" -subj "${CA_SUBJ}" 2>/dev/null

    echo '   [created]'
else
    echo '   [already present, skipping]'
fi

FINGERPRINT=$(openssl x509 -fingerprint -sha256 -noout -in "${CERTS_DIR}/ca.crt" \
    | cut -d '=' -f2 | tr -d ':' | tr '[:upper:]' '[:lower:]')
echo "   SHA256 fingerprint: ${FINGERPRINT}"

# ============================================
# 2. Server certificate with SAN
# ============================================
echo '[+] Server certificate and key'

if [ ! -f "${CERTS_DIR}/server.key" ]; then
    openssl genrsa -out "${CERTS_DIR}/server.key" 2048 2>/dev/null
    openssl req -new -key "${CERTS_DIR}/server.key" -out "${CERTS_DIR}/server.csr" \
        -subj "${SERVER_SUBJ}" 2>/dev/null

    openssl x509 -req -in "${CERTS_DIR}/server.csr" \
        -CA "${CERTS_DIR}/ca.crt" -CAkey "${CERTS_DIR}/ca.key" \
        -CAcreateserial -out "${CERTS_DIR}/server.crt" \
        -days "${DAYS}" -extfile <(echo "${SAN}") 2>/dev/null

    # Full chain: server + CA
    cat "${CERTS_DIR}/server.crt" "${CERTS_DIR}/ca.crt" > "${CERTS_DIR}/server-chain.crt"

    # Cleanup
    rm -f "${CERTS_DIR}/server.csr" "${CERTS_DIR}/ca.srl"

    echo '   [created]'
else
    echo '   [already present, skipping]'
fi

# ============================================
# 3. PKCS#8 server key (Logstash tcp input requires PKCS#8)
# ============================================
echo '[+] PKCS#8 server key'

if [ ! -f "${CERTS_DIR}/server-pkcs8.key" ]; then
    openssl pkcs8 -topk8 -nocrypt \
        -in "${CERTS_DIR}/server.key" \
        -out "${CERTS_DIR}/server-pkcs8.key" 2>/dev/null

    echo '   [created]'
else
    echo '   [already present, skipping]'
fi

# ============================================
# 4. Java truststore (PKCS12) with CA cert
# ============================================
echo '[+] Java truststore (PKCS12)'

if [ ! -f "${CERTS_DIR}/truststore.p12" ]; then
    keytool -importcert -noprompt -alias dev-ca \
        -file "${CERTS_DIR}/ca.crt" \
        -keystore "${CERTS_DIR}/truststore.p12" \
        -storetype PKCS12 \
        -storepass changeit 2>/dev/null

    echo '   [created]'
else
    echo '   [already present, skipping]'
fi

# ============================================
# 5. Set permissions
# ============================================
chmod 644 "${CERTS_DIR}"/*.crt "${CERTS_DIR}"/*.key "${CERTS_DIR}"/*.p12

echo ''
echo '[+] Done. Generated files:'
ls -la "${CERTS_DIR}/"
echo ''
echo 'Java truststore password: changeit'
