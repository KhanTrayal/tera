# Security Policy

## Reporting a Vulnerability

If you discover a security vulnerability in **Tera**, please do **not** open a public GitHub issue with exploit details.

Instead, report it privately via GitHub Security Advisories (**Security → Advisories → Report a vulnerability**) on this repository. Please include:

- A clear description of the vulnerability and affected components
- Steps to reproduce or a minimal proof of concept
- Any suggested mitigation if known

## Cryptographic Scope

Tera combines several experimental and modern cryptographic primitives:

- **Hybrid PQXDH + Double Ratchet**: `secp256k1` ECDH + NIST FIPS 203 `ML-KEM-768` (BouncyCastle) with AES-256-GCM header AAD binding
- **Metadata-Resistant Transport**: NIP-59 3-layer Gift Wrap (`kind 1059`) + constant-size 4096-byte padded envelopes
- **Offline Proximity Mesh**: Signed binary framing (`secp256k1` Schnorr) over BLE (L2CAP/GATT), local Wi-Fi LAN (mDNS/TCP), and Wi-Fi Direct P2P with 15-minute rolling background beacons
- **Local At-Rest Encryption**: Hardware-backed `AndroidKeyStore` AES-256-GCM vault and RFC 9106 Argon2id encrypted `.tera` backups

> **Notice**: Tera has not undergone an independent third-party cryptographic audit. Do not rely on it in life-critical or high-risk threat models without independent verification.
