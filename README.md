# Tera

[![Latest Release](https://img.shields.io/github/v/release/KhanTrayal/tera?label=release)](https://github.com/KhanTrayal/tera/releases/latest)
[![Android CI](https://github.com/KhanTrayal/tera/actions/workflows/ci.yml/badge.svg)](https://github.com/KhanTrayal/tera/actions/workflows/ci.yml)
[![Android API](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84)](https://github.com/KhanTrayal/tera/releases/latest)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**Tera** is an open-source, private Android messenger that works **online** over decentralized Nostr relays and **offline** directly between nearby devices over Bluetooth Low Energy (BLE), local Wi-Fi LAN, and Wi-Fi Direct — with no central server, phone number, or email required.

---

## Download

Download the latest signed APK from [**GitHub Releases**](https://github.com/KhanTrayal/tera/releases/latest):

| Variant | Architecture | Recommended For |
| :--- | :--- | :--- |
| `tera-*-arm64-v8a-release.apk` | **64-bit ARM** | Most modern Android devices (smallest & fastest) |
| `tera-*-armeabi-v7a-release.apk` | **32-bit ARM** | Older or entry-level 32-bit Android devices |
| `tera-*-universal-release.apk` | **Universal** | Any Android device or emulator if unsure |

### Verify Authenticity

Every release includes a `SHA256SUMS.txt` file and is signed with the official Tera release key:

```text
APK Signing Certificate SHA-256:
A8:10:E2:87:61:2D:66:67:9D:90:28:7A:B0:0C:B0:14:95:40:9B:27:A2:3B:C1:DB:E9:CB:BE:04:71:7F:CA:CC
```

---

## Key Features

- **Zero Server Accounts** — Your cryptographic identity (`secp256k1` / `npub`) is generated locally on your device. Add contacts by scanning a QR code, sharing an invite link (`tera://npub1...`), or discovering nearby devices offline.
- **Hybrid Post-Quantum Encryption** — Protects conversations with a hybrid **PQXDH + Double Ratchet** combining `secp256k1` ECDH with **NIST FIPS 203 ML-KEM-768** for per-message forward secrecy and post-compromise security.
- **Metadata-Resistant Online Messaging** — Online messages are wrapped with **NIP-59 3-layer Gift Wrap** (`kind 1059`) inside fixed **4 KiB padded envelopes** and delivered over customizable Nostr WebSocket relays.
- **Offline Nearby Mesh (No Internet Needed)**:
  - **Bluetooth Low Energy (BLE L2CAP / GATT)** with 15-minute rolling anti-tracking background beacons.
  - **Local Wi-Fi LAN (mDNS + TCP)** for fast zero-internet messaging on the same router or hotspot.
  - **Wi-Fi Direct (P2P)** for extended-range offline delivery beyond Bluetooth reach.
  - **Adaptive Transport & Outbox Sync** that automatically selects the best available link and delivers queued messages upon reconnection.
- **Encrypted Local Storage & Backups** — Messages and keys are encrypted at rest via `AndroidKeyStore` AES-256-GCM, with optional Argon2id PIN lock (`FLAG_SECURE` screen shield) and zero-knowledge `.tera` encrypted backup export/restore.

---

## Security & Architecture Overview

| Component | Implementation |
| :--- | :--- |
| Key Exchange & Ratchet | Hybrid `secp256k1` ECDH + `ML-KEM-768` (FIPS 203) Double Ratchet + NIP-44 v2 |
| Online Transport | Nostr WebSocket relays with NIP-59 Gift Wrap & 4096-byte envelope padding |
| Offline Mesh Framing | Compact binary framing signed with `secp256k1` Schnorr signatures |
| Local Vault & Backups | `AndroidKeyStore` AES-256-GCM + RFC 9106 Argon2id (`.tera` encrypted backups) |
| Packaging | R8 Full Mode, 16 KB page-size aligned JNI libs, `dependenciesInfo` stripped |

> **Security Notice**: Tera has not yet undergone an independent third-party cryptographic audit. See [SECURITY.md](SECURITY.md) for vulnerability reporting and security details.

---

## Building from Source

Requires **JDK 17** and **Android SDK 35**.

```bash
# Run cryptographic and protocol unit tests
./gradlew testDebugUnitTest

# Build Debug APK
./gradlew assembleDebug

# Build Release APKs (arm64-v8a, armeabi-v7a, universal)
./gradlew assembleRelease -PenableAbiSplits=true
```

To sign local release builds with your own keystore, copy `keystore.properties.example` to `keystore.properties` and fill in your keystore path, alias, and passwords.

---

## License

Tera is open-source software licensed under the [MIT License](LICENSE).
