# Open-Source Clean-Room Specification: Local Mobile Companion for Wyze BodyScan Core (`WL_SCLBO`)

**Version:** 1.0  
**Target Hardware:** Wyze BodyScan Core (`WL_SCLBO`, 8-electrode dual-frequency BIA smart scale)  
**Target Form Factor:** Offline-first, cloud-free mobile app (Android / cross-platform: e.g., Kotlin Multiplatform, Flutter, or React Native)  
**Implementation Style:** Language-agnostic, clean-room, interoperability-focused

This specification is self-contained. An implementing agent with **no access** to the Wyze APK, private Bluetooth captures, or proprietary binaries can build the complete application end-to-end from this document alone.

---

## 1. Project Overview, Goals, Non-Goals & Licensing Posture

### 1.1 Purpose
Build an open-source, offline-first, cloud-free mobile replacement for the Wyze app that communicates directly with the **Wyze BodyScan Core (`WL_SCLBO`)** smart scale over Bluetooth Low Energy (BLE) using the scale's encrypted **WFAP v2** transport. The architecture must isolate device-specific protocol codecs so other WFAP v2 or 8-electrode scales can be added later through device profile plugins.

### 1.2 Core Principles
- **Zero cloud / zero account:** No login, no account creation, no telemetry, no analytics, no remote config, and no Internet permission required by default.
- **Full hardware ownership:** Direct encrypted BLE communication with the scale, on-scale multi-user management (up to 8 users), live weigh-in streaming, safe stored-history sync, and portable local export/backup.
- **Clean-room open-source safety:** Implement only the interoperability wire protocol (`WFAP v2` + `0xA8xx` scale messages) and transparently documented, published clinical formulas and reference tables.
  - **MUST NOT** bundle, link, load, or redistribute any proprietary Wyze or Icomon binaries (such as `libwyze_wfap-lib.so` or `libICBodyFatAlgorithms.so`), proprietary graphics/fonts, strings, or trademarks.
  - Display clear attribution noting compatibility with `WL_SCLBO` without implying vendor endorsement.
- **Explicit provenance:** Every displayed metric MUST carry a provenance tag internally and in report metadata:
  - `scale` — measured or calculated directly by the scale firmware and received over BLE.
  - `derived_exact` — deterministic arithmetic conversion of `scale` values or manual user tape measurements (e.g., `fat_mass_kg = weight_kg * body_fat_pct / 100`, `kg ↔ lb`, manual `waist / hip`).
  - `estimated_open` — computed locally by the transparent clean-room `OpenCleanRoomEngine` from published reference equations/tables (e.g., subcutaneous fat %, body score, body type, control targets, healthy ranges, SMI cutoffs, estimated WHR, exercise calories, or fallback BIA estimation).

### 1.3 Non-Goals & Known Open Limitation
- **Non-goals:** Wyze cloud synchronization, Wyze OTA firmware flashing, Wi-Fi scale setup (the `WL_SCLBO` Core model is BLE-only for local use).
- **Open hardware limitation:** Initial provisioning/binding on a *factory-reset* `WL_SCLBO` scale without the official Wyze app has **not** been verified. On already-provisioned scales, WFAP v2 requires zero cloud credentials. If a scale refuses commands or reports an unbound state (`0xA80C`), the app must surface a clear diagnostic message and allow exporting the BLE/WFAP log for troubleshooting.

---

## 2. Modular Architecture (Language-Agnostic)

Split the application into seven cleanly decoupled modules with explicit boundaries and zero UI leakage into protocol, storage, or math layers:

```text
+-------------------------------------------------------------------+
|                            mobile-ui                              |
|  Onboarding | Home | Live Weigh-In | Report | Trends | Settings   |
+------+-------------+----------------+------------------+----------+
       |             |                |                  |
       v             v                v                  v
+--------------+ +------------+ +-----------------+ +---------------+
| report-      | | analytics- | | local-store     | | scale-        |
| renderer     | | engine     | | (SQLite +       | | protocol      |
| (PNG / PDF / | | (Report-   | |  Backup /       | | (0xA8xx TLV + |
|  ShareSheet) | |  Engine)   | |  Export)        | |  Session FSM) |
+--------------+ +------------+ +-----------------+ +-------+-------+
                                                            |
                                                            v
                                                    +---------------+
                                                    | wfap-v2       |
                                                    | (ECDH, HKDF,  |
                                                    |  AES-128-GCM, |
                                                    |  Framing)     |
                                                    +-------+-------+
                                                            |
                                                            v
                                                    +---------------+
                                                    | ble-transport |
                                                    | (Platform BLE |
                                                    |  FIFO Queue)  |
                                                    +---------------+
```

| Module | Responsibilities | Pure / Testable Without Hardware? |
|---|---|---|
| `ble-transport` | Platform BLE scanning, connecting, MTU negotiation, GATT discovery by UUID, CCCD indication subscription, FIFO write queue, reconnect/retry, permission handling. | Yes (via fake transport interface) |
| `wfap-v2` | 4-byte frame header codec, multi-frame fragmentation & reassembly, NIST P-256 ECDH handshake (`0xF4`), XOR-salt HKDF-SHA256, 16-byte-IV AES-128-GCM, monotonic replay counter. | Yes (100% pure) |
| `scale-protocol` | Little-endian TLV (`0x0016` TX / `0x0122`+`0x0016` RX), `0xA8xx` command encoders & response decoders, session state machine (`Disconnected → Connecting → Handshaking → TimeSyncing → Ready → Disconnecting`). | Yes (100% pure + loopback mock scale) |
| `local-store` | SQLite persistence (optional OS-keystore encryption), transactional writes, history deduplication, JSONL/CSV export, full portable backup & restore. | Yes (in-memory SQLite) |
| `analytics-engine` | Pluggable `ReportEngine` interface + default `OpenCleanRoomEngine` (`open-v1.0`) for full report parity, ranges, fallback BIA, scores, segments, exercise calories, and 7-day trends. | Yes (100% pure) |
| `report-renderer` | Generates zoomable/printable full-page body composition report as high-DPI PNG and PDF bytes, invoking native OS share sheet. | Yes (snapshot / layout tests) |
| `mobile-ui` | Navigation, user flows, live weigh-in animation/haptics, history sync & claim UI, multi-user CRUD, goals, settings, and BLE diagnostic console. | Yes (component / integration tests) |

---

## 3. BLE Transport & WFAP v2 Wire Protocol Specification

### 3.1 BLE Discovery
Match devices by advertised local name **or** manufacturer data (in case the OS truncates or caches the name):
- **Advertised local name:** `WL_SCLBO`
- **Manufacturer ID:** `0x0870` (little-endian `70 08` in raw AD bytes)
- **Manufacturer payload prefix (excluding 2-byte company ID, zero-based offsets):**
  - `payload[0..1] == 0x07, 0x07` (model/product ID prefix)
  - `payload[2..7]`: 6-byte device address
  - `payload[8] & 0x40 != 0`: extended capability block present
  - `payload[10] & 0x08 != 0` and `payload[10] & 0x04 == 0`: selects **WFAP v2**

### 3.2 GATT Services & Characteristics
**MUST** discover all services, characteristics, and descriptors by UUID. Never hard-code ATT handles.

| Service / Characteristic | UUID | Purpose / Operation |
|---|---|---|
| Device Information Service | `0000180a-0000-1000-8000-00805f9b34fb` | Standard device metadata |
| Model Number String | `00002a24-0000-1000-8000-00805f9b34fb` | Read (e.g., `"WL_SCLBO"`) |
| Serial Number String | `00002a25-0000-1000-8000-00805f9b34fb` | Read (optional) |
| Firmware Revision String | `00002a26-0000-1000-8000-00805f9b34fb` | Read (e.g., `"1.0.6"`) |
| Hardware Revision String | `00002a27-0000-1000-8000-00805f9b34fb` | Read (e.g., `"1.0.0"`) |
| Software Revision String | `00002a28-0000-1000-8000-00805f9b34fb` | Read |
| Manufacturer Name String | `00002a29-0000-1000-8000-00805f9b34fb` | Read (e.g., `"WYZE"`) |
| Wyze Primary Service | `0000fd7b-0000-1000-8000-00805f9b34fb` | WFAP transport service |
| Wyze Data Characteristic | `00000001-0000-1000-8000-00805f9b34fb` | Bidirectional WFAP data |
| CCCD | `00002902-0000-1000-8000-00805f9b34fb` | Write `0x02 0x00` to enable **Indications** |

- **Subscription:** MUST enable **Indications** (`02 00`), **not** notifications (`01 00`).
- **Write type:** TX sends ATT **Write Without Response** (opcode `0x52`).
- **Receive type:** RX arrives as ATT **Handle Value Indications** (opcode `0x1D`). The OS BLE stack automatically sends ATT Handle Value Confirmation (`0x1E`). That confirmation is distinct from application-level `0xA824`/`0xA825` ACKs.
- **ATT MTU:** Request `247` (yields 244-byte GATT value MTU). Compute dynamically from the actual negotiated ATT MTU:
  ```text
  gatt_value_mtu    = negotiated_att_mtu - 3
  max_frame_payload = min(gatt_value_mtu - 4, 255)
  ```
  Fail cleanly if `gatt_value_mtu <= 4`.

### 3.3 WFAP v2 4-Byte Frame Header
Every BLE write or indication payload contains one or more concatenated WFAP frames:

| Byte | Formula / Type | Meaning |
|---:|---|---|
| 0 | `(enc_type << 4) \| (msg_seq & 0x0F)` | `enc_type`: `0` = plaintext, `2` = AES-128-GCM; `msg_seq`: 4-bit rolling per-message sequence (`0..15`) |
| 1 | `u8` | `cmd_type`: `0xF4` = ECDH handshake, `0x01` = application data |
| 2 | `((total_frames - 1) << 4) \| (frame_idx & 0x0F)` | Total frame count (`1..16`) and zero-based index (`0..total_frames-1`) |
| 3 | `u8` | Length of payload bytes immediately following this 4-byte header (`0..255`) |

#### Fragmentation Rules (TX)
1. Split message payload into chunks of at most `max_frame_payload` bytes (an empty payload produces 1 frame with `payload_len = 0`).
2. Reject messages requiring more than `16` frames.
3. Assign one `msg_seq` for all frames of the message, then increment `tx_msg_seq = (tx_msg_seq + 1) & 0x0F`.
4. Emit frames sequentially `frame_idx = 0, 1, ..., total_frames - 1`.

#### Reassembly Rules (RX)
1. A single BLE indication value may contain **multiple** concatenated WFAP frames; loop while `offset < len(raw)`.
2. Reject truncated headers (`len(raw) - offset < 4`), payload overflow (`offset + payload_len > len(raw)`), or invalid indices (`frame_idx >= total_frames`).
3. If `msg_seq`, `cmd_type`, or `total_frames` differs from the active reassembly buffer:
   - Reset the buffer.
   - Require `frame_idx == 0`; otherwise reject as out-of-order.
   - Record `msg_seq`, `cmd_type`, `enc_type`, `total_frames`, `next_frame_idx = 0`.
4. Otherwise (continuing current message):
   - If `enc_type` changed mid-message, reset buffer and reject.
   - If `frame_idx != next_frame_idx`, reset buffer and reject.
5. Append `chunk` to buffer and set `next_frame_idx = frame_idx + 1`.
6. When `frame_idx == total_frames - 1`, finalize the complete message, reset the buffer, and pass `(cmd_type, enc_type, full_payload)` to handshake/decryption handling.

### 3.4 ECDH Handshake (`cmd_type = 0xF4`, `enc_type = 0`)
Each BLE connection generates a fresh ephemeral **NIST P-256 (`secp256r1`)** keypair and a fresh **16-byte CSPRNG salt**. No Wyze account, user ID, or auth token is used.

#### Wire Format (Single 89-Byte Frame at MTU ≥ 92)
```text
Header (4B):  00 f4 00 55         # enc=0, seq=0, cmd=0xF4, 1/1 frame, payload_len=85
TLV    (4B):  f2 00 51 00         # tag=0x00F2 (u16le), len=81 (u16le)
Salt  (16B):  <16 random bytes>
Pub   (65B):  0x04 || X(32B) || Y(32B)   # uncompressed SEC1 P-256 public key
```
Total: `4 + 4 + 16 + 65 = 89` bytes.

#### Peer Public Key Validation
- Reject if `tag != 0x00F2`, `length < 17`, or TLV extends past payload.
- Reject if `len(pubkey) != 65` or `pubkey[0] != 0x04`.
- Reject if the point `(X, Y)` does not validate on curve NIST P-256 (`secp256r1`).

#### Key Derivation (RFC 5869 HKDF-SHA256)
```text
combined_salt = local_salt XOR peer_salt                # 16 bytes
shared_secret = ECDH_P256_x(local_priv, peer_pub)       # 32 bytes (big-endian X coord)
PRK           = HMAC-SHA256(key=combined_salt, msg=shared_secret)
session_key   = HMAC-SHA256(key=PRK, msg=b"enc\x01")[:16]   # 16 bytes (AES-128)
```
On completion, reset `tx_gcm_counter = 0` and `rx_gcm_counter = 0`. Note: `tx_msg_seq` is **not** reset, so the first encrypted frame after a `seq=0` handshake carries `byte0 = 0x21`.

### 3.5 Encrypted Application Data (`cmd_type = 0x01`, `enc_type = 2`)
- **Cipher:** AES-128-GCM
- **Key:** `session_key` (16 bytes)
- **IV / Nonce:** **16 bytes** = `random_bytes(12) || u32be(counter)`
  - `tx_gcm_counter` starts at `1` (incremented before each encrypted message) and MUST NOT wrap past `0xFFFFFFFF` (force re-handshake if exhausted).
  - If all 16 IV bytes are zero, set `iv[0] = 0x01`.
- **AAD:** Empty (`0` bytes).
- **Authentication tag:** 16 bytes.
- **Wire payload (after 4-byte WFAP header):** `ciphertext || tag16 || iv16` (minimum 32 bytes for encrypted messages).
- **Decrypt & Replay Protection:**
  1. Reject if handshake is incomplete or `len(wire_payload) < 32`.
  2. Split `iv = wire_payload[-16:]`, `ct_and_tag = wire_payload[:-16]`.
  3. Extract `rx_seq = u32be(iv[12:16])`.
  4. If replay protection enabled (default ON): reject if `rx_seq == 0` or `rx_seq <= rx_gcm_counter`.
  5. Verify GCM tag and decrypt. Reject on authentication failure.
  6. Update `rx_gcm_counter = rx_seq` **only after** decryption and tag verification succeed.

### 3.6 Critical Mobile Crypto & BLE Implementation Pitfalls
1. **16-byte AES-GCM IV compatibility:** NIST SP 800-38D §7.1 defines GHASH-based `J0` derivation for non-12-byte IVs.
   - **Android (JCA):** `Cipher.getInstance("AES/GCM/NoPadding")` with `GCMParameterSpec(128, iv16)` supports 16-byte IVs natively.
   - **iOS (Apple CryptoKit):** `AES.GCM.Nonce` **rejects non-12-byte IVs**. iOS and cross-platform builds MUST use BoringSSL, OpenSSL, mbedTLS, Rust `aes-gcm` with `U16` nonce type, or a verified SP 800-38D `J0` implementation.
2. **Serialized Android GATT queue:** Never issue concurrent GATT reads/writes/descriptor operations. Use a strict FIFO queue waiting for each OS callback (`onMtuChanged`, `onDescriptorWrite`, `onCharacteristicWrite`, `onCharacteristicRead`) before dispatching the next operation. Request MTU 247 *before* writing CCCD `02 00`. Handle transient Android GATT status `133` with bounded reconnect backoff (e.g., 2 retries, 400–800 ms delay).
3. **Android runtime permissions:** Request `BLUETOOTH_SCAN` (with `neverForLocation` flag if applicable) and `BLUETOOTH_CONNECT` on Android 12+ (API 31+), or `ACCESS_FINE_LOCATION` on Android 11 and below (API ≤ 30). On iOS, declare `NSBluetoothAlwaysUsageDescription`.
4. **~5-second idle disconnect:** The scale terminates the BLE link ~5 seconds after connection if no valid session progresses. Immediately send `0xF4` after CCCD confirmation, and immediately send `0xA801` after receiving the scale's `0xF4` response.

---

## 4. Scale Application Protocol (`0xA8xx`) & Session State Machine

### 4.1 TLV Framing & Endianness
Inside decrypted `cmd_type = 0x01` payloads, every message is a little-endian TLV:
```text
tag:    u16le
length: u16le
value:  length bytes (starts with cmd: u16le)
```
- **TX (client → scale):** MUST use tag `0x0016` (`16 00`).
- **RX (scale → client):** MUST accept **both** `0x0122` (`22 01`, emitted live by `WL_SCLBO`) and `0x0016` (`16 00`).
- **Endianness:** ALL multibyte numeric fields inside `value` are **little-endian** (`<H`, `<I`, `<i`).

### 4.2 Mandatory Session State Machine
```text
[Disconnected]
    │ connect + discover UUIDs + request MTU 247 + write CCCD 0x0200
    ▼
[Handshaking]  ── TX 0xF4 ──►  RX 0xF4 (derive session_key)
    ▼
[TimeSyncing]  ── TX 0xA801 ──► RX 0xA801 (status == 0)
    │ (optional: if rsp.need_timezone == 1, TX 0xA840 ──► RX 0xA840)
    ▼
[Ready]  ◄── Supports: 0xA81B, 0xA81F, 0xA80C, 0xA823, 0xA826,
                       0xA80B, 0xA804, 0xA822 (triggers 0xA825),
                       and incoming 0xA824 live frames.
```
**Critical invariant:** The scale silently ignores commands like `0xA81B`, `0xA81F`, and `0xA823` if sent before `0xA801` completes.

### 4.3 Command Reference Summary

| Command | Decimal | Direction | Request Value (after TLV hdr) | Response Value (after TLV hdr) |
|---|---:|---|---|---|
| `0xA801` | 43009 | Req/Rsp | `<HIB`: cmd, `unix_ts:u32le`, `os_marker:u8=1` | `<HB[BBB]`: cmd, `status:u8`, optional `device_type`, `algorithm_version`, `need_timezone` |
| `0xA804` | 43012 | Req/Rsp | `<HB`: cmd, `unit:u8` (`0`=kg, `1`=lb, `2`=st) | `<HB`: cmd, `status:u8` |
| `0xA80B` | 43019 | Req/Rsp | `<H16s`: cmd, `user_id[16]` | `<HB`: cmd, `status:u8` |
| `0xA80C` | 43020 | Req/Rsp | `<H`: cmd | `<H[BB]`: cmd, `status:u8`, `color:u8` |
| `0xA81B` | 43035 | Req/Rsp | `<H`: cmd | `<HBBB`: cmd, `major`, `minor`, `patch` (FW version) |
| `0xA81F` | 43039 | Req/Rsp | `<H`: cmd | `<HBBB`: cmd, `major`, `minor`, `patch` (HW version) |
| `0xA822` | 43042 | Req/Rsp | User SCL encode (see §4.4) | `<HB`: cmd, `status:u8`; **triggers `0xA825` push** |
| `0xA823` | 43043 | Req/Rsp | `<H`: cmd | `<HB` + `count` User SCL records (see §4.4) |
| `0xA824` | 43044 | Push/Ack | Ack: `<HB`: `0xA824`, `0x00` ok / `0x01` fail | Live 87B value (see §4.5) |
| `0xA825` | 43045 | Push/Ack | Ack: `<HB`: `0xA825`, `0x00` ok / `0x01` fail | History batch (see §4.6) |
| `0xA826` | 43046 | Req/Rsp | User SCL encode (see §4.4) | `<HB`: cmd, `status:u8` |
| `0xA840` | 43072 | Req/Rsp | `<HII`: cmd, `unix_ts:u32le`, `tz_offset_enc:u32le` | `<HB`: cmd, `status:u8` |

- **Status convention:** `0` = success.
- **Timezone encoding (`0xA840`):** For offset in seconds `s`, if `s < 0`, encode `0x80000000 | abs(s)`; else `s`. Example: UTC−5 (`-18000`) → `0x80004650`.
- **Unit enum asymmetry:** `0xA804` uses `0=kg, 1=lb, 2=st`, whereas incoming `0xA824` `display_unit` uses `1=kg, 2=lb, 3=st` (and `0` on initial/unassigned frames). Map them carefully!

### 4.4 User Profile Format (`0xA826` Update, `0xA822` Select, `0xA823` List)
Fixed binary prefix after `cmd: u16le` is **51 bytes** (`<16sH5B10HBHHBBB`); with `cmd` included (`<H16sH5B10HBHHBBB`), the fixed header is **53 bytes**.

| Offset (from `cmd`) | Type | Field & Rules |
|---:|---|---|
| 0 | `u16le` | `cmd` (`0xA826` or `0xA822` on TX; omitted per-record in `0xA823` RX) |
| 2 | `16B` | `user_id` (16 raw bytes; lowercase 32-hex string in app; random CSPRNG for new users; zero-padded on right if shorter) |
| 18 | `u16le` | `weight_raw`: `w = floor(weight_kg * 100); if (weight_kg * 100 - w) > 0.6: w += 1`; clamped `0..65535` |
| 20 | `u8` | `sex` (**CRITICAL wire encoding:** **`1` = male, `0` = female**) |
| 21 | `u8` | `age` (years, validated `1..120`, recommended `10..99` for BIA) |
| 22 | `u8` | `height_cm` (cm, validated `50..250`, recommended `100..220` for BIA) |
| 23 | `u8` | `athlete_flag` (`0` = standard, `1` = athlete) |
| 24 | `u8` | `weight_only_flag` (`0` = full BIA, `1` = weight only) |
| 25 | `10 × u16le` | `impedance_readings`: 10 values in ohms × 10 (clamped `0..65535`) |
| 45 | `u8` | `target_type` (set to `1`) |
| 46 | `u16le` | `target_current`: `round(current_kg * 100)` |
| 48 | `u16le` | `target_value`: `round(goal_kg * 100)` |
| 50 | `u8` | `icon_type` (set to `1`) |
| 51 | `u8` | `icon` (`0..255`, avatar index) |
| 52 | `u8` | `nick_len` (`0..15`, UTF-8 byte length; validate `1..15` bytes in UI) |
| 53 | `bytes` | **TX (`0xA826`/`0xA822`):** exactly `nick_len` UTF-8 bytes (NOT padded). **RX (`0xA823`):** `nick_len` UTF-8 bytes inside a fixed **15-byte** padded slot (advance parser by `max(nick_len, 15)`). |

#### User Management Rules
- **Maximum 8 users** stored on the scale. Always query `0xA823` before creating a new user and reject adding a 9th user with a clear error.
- **Impedance preservation:** When updating an existing user via `0xA826` (or selecting via `0xA822`), read the existing `0xA823` entry first and **preserve its 10 `impedance_readings`** unless explicitly overwritten with fresh valid readings.

### 4.5 `0xA824` Live Measurement (87-Byte Value = 2B cmd + 85B body)

| Offset (from `cmd`) | Offset (body) | Type | Field & Scaling |
|---:|---:|---|---|
| 0 | — | `u16le` | `0xA824` |
| 2 | 0 | `u8` | `battery` (%) |
| 3 | 1 | `u8` | `display_unit` (`1`=kg, `2`=lb, `3`=st, `0`=initial/unassigned) |
| 4 | 2 | `16B` | `user_id` |
| 20 | 18 | `u8` | `sex` (`1`=male, `0`=female) |
| 21 | 19 | `u8` | `age` (years) |
| 22 | 20 | `u8` | `height_cm` |
| 23 | 21 | `u8` | `athlete_flag` |
| 24 | 22 | `u8` | `weight_only_flag` |
| 25 | 23 | `u8` | `measurement_state` (`0`/`1` = stabilizing/measuring, `>= 2` = final/complete) |
| 26 | 24 | `u16le` | `weight_kg` = raw ÷ `100` (10 g resolution) |
| 28 | 26 | `10 × u16le` | `impedance_readings` (ohms) = each raw ÷ `10` |
| 48 | 46 | `u16le` | `body_fat_pct` (%) = raw ÷ `10` |
| 50 | 48 | `u16le` | `muscle_mass_kg` = raw ÷ `10` |
| 52 | 50 | `u8` | `bone_mass_kg` = raw ÷ `10` |
| 53 | 51 | `u16le` | `water_pct` (%) = raw ÷ `10` |
| 55 | 53 | `u16le` | `protein_pct` (%) = raw ÷ `10` |
| 57 | 55 | `u16le` | `lean_body_mass_kg` = raw ÷ `10` |
| 59 | 57 | `u8` | `visceral_fat_level` = raw (integer) |
| 60 | 58 | `u16le` | `bmr_kcal` = raw (integer) |
| 62 | 60 | `u8` | `body_age` = raw (integer) |
| 63 | 61 | `u16le` | `bmi` = raw ÷ `10` |
| 65 | 63 | `u16le` | `skeletal_muscle_kg` (`ROSM` field) = raw ÷ `10` *(may be `0.0` when unavailable)* |
| 67 | 65 | `5 × u16le` | `segment_fat_mass_kg` = raw ÷ `10`, order: `[trunk, left_arm, right_arm, left_leg, right_leg]` |
| 77 | 75 | `5 × u16le` | `segment_muscle_mass_kg` = raw ÷ `10`, order: `[trunk, left_arm, right_arm, left_leg, right_leg]` |

- **Acknowledgement rule:** Automatically send `0xA824` ACK (`24 a8 00`) **only** when `measurement_state >= 2`. Do not ACK intermediate live weight updates.

### 4.6 `0xA825` Stored History (Total Value = `3 + 86 × count` bytes)
- Bytes `0..1`: `u16le` = `0xA825`
- Byte `2`: `u8` = `count` (number of records following; typically `1`)
- Each **86-byte** record:
  - Bytes `0..3`: `i32le` = `unix_time` (seconds since epoch)
  - Bytes `4..19`: `16B` = `user_id`
  - Bytes `20..24`: `5 × u8` = `sex`, `age`, `height_cm`, `athlete_flag`, `weight_only_flag`
  - Bytes `25..85`: **identical 61-byte measurement body** as `0xA824` starting at `weight_kg` (offset 24 in `0xA824` body). History records have no per-record battery, display unit, or measurement state.

#### History Retrieval Flow & Safety Invariant
- There is **no** separate "pull history" command. After `0xA801`, sending `0xA822` (select active user) immediately causes the scale to push queued `0xA825` batch(es).
- **DURABLE-COMMIT-BEFORE-ACK INVARIANT:** Because sending `0xA825` ACK (`25 a8 00`) advances/may erase records from the scale's internal queue:
  1. Decode the entire batch.
  2. Insert and **COMMIT** all records to SQLite (inside an explicit transaction).
  3. **Only after commit succeeds** (and only if the user's `non_destructive_history` setting is `false`), send `25 a8 00` to receive the next queued batch.
- Default `non_destructive_history` to `true` on initial setup so new users cannot accidentally lose scale history, and provide a one-tap "Drain & clear synced history" action with confirmation.

---

## 5. Local Data Model & Storage Schema (SQLite)

Use SQLite (WAL mode, `PRAGMA foreign_keys = ON`). Optional encryption at rest (e.g., SQLCipher keyed from Android Keystore / iOS Keychain) SHOULD be supported as a user setting.

```sql
CREATE TABLE devices (
    id                      TEXT PRIMARY KEY,          -- UUID or normalized BLE identifier
    ble_address             TEXT NOT NULL UNIQUE,      -- Platform address / iOS CBPeripheral UUID
    name                    TEXT NOT NULL,             -- e.g., 'WL_SCLBO'
    model                   TEXT NOT NULL,             -- e.g., 'WL_SCLBO'
    serial_number           TEXT,
    firmware_version        TEXT,
    hardware_version        TEXT,
    display_unit            TEXT NOT NULL DEFAULT 'kg' CHECK (display_unit IN ('kg','lb','st')),
    non_destructive_history INTEGER NOT NULL DEFAULT 1, -- 1 = do not ACK 0xA825
    last_seen_at            INTEGER,                   -- Unix seconds
    created_at              INTEGER NOT NULL
);

CREATE TABLE users (
    id                  TEXT PRIMARY KEY,              -- 32-char lowercase hex (matches wire 16B user_id)
    device_id           TEXT REFERENCES devices(id) ON DELETE SET NULL,
    nickname            TEXT NOT NULL,                 -- 1..15 UTF-8 bytes when synced to scale
    sex                 TEXT NOT NULL CHECK (sex IN ('male','female')),
    birthdate           TEXT NOT NULL,                 -- ISO YYYY-MM-DD
    height_cm           INTEGER NOT NULL CHECK (height_cm BETWEEN 50 AND 250),
    athlete_flag        INTEGER NOT NULL DEFAULT 0 CHECK (athlete_flag IN (0,1)),
    weight_only_flag    INTEGER NOT NULL DEFAULT 0 CHECK (weight_only_flag IN (0,1)),
    icon_id             INTEGER NOT NULL DEFAULT 0 CHECK (icon_id BETWEEN 0 AND 255),
    goal_weight_kg      REAL,
    last_weight_kg      REAL,
    last_impedances_json TEXT,                         -- JSON array of 10 floats (ohms)
    height_unit         TEXT NOT NULL DEFAULT 'cm' CHECK (height_unit IN ('cm','in')),
    weight_unit         TEXT NOT NULL DEFAULT 'kg' CHECK (weight_unit IN ('kg','lb','st')),
    is_active           INTEGER NOT NULL DEFAULT 0,
    synced_to_scale_at  INTEGER,
    created_at          INTEGER NOT NULL,
    updated_at          INTEGER NOT NULL
);

CREATE TABLE measurements (
    id                      TEXT PRIMARY KEY,          -- UUID
    device_id               TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    user_id                 TEXT REFERENCES users(id) ON DELETE SET NULL,
    source_cmd              TEXT NOT NULL CHECK (source_cmd IN ('live','history','manual')),
    measured_at_unix        INTEGER NOT NULL,          -- Unix seconds
    timezone_offset_sec     INTEGER NOT NULL DEFAULT 0,
    battery_pct             INTEGER,
    is_guest                INTEGER NOT NULL DEFAULT 0,
    is_claimed              INTEGER NOT NULL DEFAULT 1,
    -- Core raw & scale-reported metrics
    weight_kg               REAL NOT NULL,
    impedances_json         TEXT NOT NULL,             -- JSON array of 10 floats (ohms)
    bmi                     REAL,
    body_fat_pct            REAL,
    muscle_mass_kg          REAL,
    bone_mass_kg            REAL,
    water_pct               REAL,
    protein_pct             REAL,
    lean_body_mass_kg       REAL,
    visceral_fat_level      INTEGER,
    bmr_kcal                INTEGER,
    body_age                INTEGER,
    skeletal_muscle_kg      REAL,
    -- Segmental fat mass (kg)
    trunk_fat_kg            REAL,
    left_arm_fat_kg         REAL,
    right_arm_fat_kg        REAL,
    left_leg_fat_kg         REAL,
    right_leg_fat_kg        REAL,
    -- Segmental muscle mass (kg)
    trunk_muscle_kg         REAL,
    left_arm_muscle_kg      REAL,
    right_arm_muscle_kg     REAL,
    left_leg_muscle_kg      REAL,
    right_leg_muscle_kg     REAL,
    -- Optional manual tape measurements (preferred for WHR)
    waist_cm                REAL,
    hip_cm                  REAL,
    -- Provenance & audit
    raw_tlv_hex             TEXT,                      -- Optional full TLV for future re-analysis
    engine_version          TEXT,                      -- e.g., 'open-v1.0'
    created_at              INTEGER NOT NULL
);

-- Prevents duplicates when re-syncing unacknowledged 0xA825 history
CREATE UNIQUE INDEX idx_measurements_dedup
    ON measurements(device_id, COALESCE(user_id, ''), measured_at_unix, weight_kg);

CREATE INDEX idx_measurements_user_time
    ON measurements(user_id, measured_at_unix DESC);

CREATE TABLE goals (
    id              TEXT PRIMARY KEY,
    user_id         TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    metric_type     TEXT NOT NULL CHECK (metric_type IN ('weight','body_fat_pct','muscle_mass_kg','skeletal_muscle_kg')),
    start_value     REAL NOT NULL,
    target_value    REAL NOT NULL,
    start_at_unix   INTEGER NOT NULL,
    target_date_iso TEXT,
    status          TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','achieved','archived'))
);

CREATE TABLE app_settings (
    key         TEXT PRIMARY KEY,
    value_json  TEXT NOT NULL,
    updated_at  INTEGER NOT NULL
);
```

### 5.1 Required Export, Backup & Restore Formats
- **JSONL measurements export:** One JSON object per line, UTF-8, ISO-8601 timestamp with local offset (`iso_time`), all raw/scale fields, plus computed report fields tagged with `engine_version` and provenance.
- **CSV export:** Flat UTF-8 CSV with header row, suitable for spreadsheets.
- **Portable full backup / restore:** Single versioned JSON archive (`schema_version`, `devices`, `users`, `measurements`, `goals`, `app_settings`) or encrypted SQLite snapshot export, with deterministic merge-on-restore using the dedup index.
- **Optional OS health integration:** One-way export to Android Health Connect / Apple HealthKit is strictly opt-in and **OFF by default**.

---

## 6. Clean-Room Body Composition & Full Report Parity Engine (`ReportEngine`)

### 6.1 Pluggable Interface Contract
```text
interface ReportEngine {
    readonly engineVersion: string           // default: "open-v1.0"
    estimateFallbackBia(measurement, user) -> MeasurementRecord
    buildReport(
        measurement: MeasurementRecord,
        user: UserProfile,
        recentMeasurements: List<MeasurementRecord>,
        units: UnitPreferences
    ) -> BodyCompositionReport
}
```
Every numeric field returned inside `BodyCompositionReport` carries `{ value, unit, status, range, provenance }` where `provenance ∈ {"scale", "derived_exact", "estimated_open"}` and `status ∈ {"low", "normal", "high", "very_high", "unavailable"}`.

Age for report calculations is computed from `user.birthdate` on the measurement's local calendar date (falling back to the measurement packet's `age` byte if `birthdate` is unavailable). Let `height_m = height_cm / 100.0`.

### 6.2 Core Metric Selection & Fallback BIA Estimator
1. **Valid scale BIA (`body_fat_pct > 0` and `weight_only == 0`):**
   - Preserve ALL scale-reported values with `provenance = "scale"`.
   - If `skeletal_muscle_kg <= 0` (omitted by firmware):
     - If all 5 segmental muscle masses `> 0`:
       `skeletal_muscle_kg = 0.75 * (left_arm_muscle_kg + right_arm_muscle_kg + left_leg_muscle_kg + right_leg_muscle_kg) + 0.35 * trunk_muscle_kg`
     - Else if `lean_body_mass_kg > 0`:
       `skeletal_muscle_kg = 0.55 * lean_body_mass_kg`
     - Tag as `estimated_open`.
2. **Partial / unassigned claiming (`body_fat_pct == 0` AND valid 50 kHz impedance `R50 > 0`):**
   - Select `R50` as `impedances[4]` if in `[200, 1500]` Ω, else the first impedance in `[200, 1500]` Ω.
   - Compute FFM via published **Sun et al. (2003)** (*Am J Clin Nutr* 77:331–340) regression equations:
     - **Male:** `FFM_kg = -10.678 + 0.262 * weight_kg + 0.652 * (height_cm^2 / R50) + 0.015 * R50`
     - **Female:** `FFM_kg = -9.529 + 0.168 * weight_kg + 0.696 * (height_cm^2 / R50) + 0.016 * R50`
     - Clamp `FFM_kg` to `[0.35 * weight_kg, 0.96 * weight_kg]`.
   - Derive core fallback fields (all tagged `estimated_open`):
     - `body_fat_pct = clamp(((weight_kg - FFM_kg) / weight_kg) * 100.0, 4.0, 65.0)`
     - `lean_body_mass_kg = FFM_kg`
     - `water_pct = ((0.732 * FFM_kg) / weight_kg) * 100.0`
     - `bone_mass_kg = 0.062 * FFM_kg`
     - `protein_pct = ((0.206 * FFM_kg) / weight_kg) * 100.0`
     - `muscle_mass_kg = FFM_kg - bone_mass_kg`
     - `skeletal_muscle_kg = 0.55 * FFM_kg`
     - `bmi = weight_kg / (height_m^2)`
     - `bmr_kcal = round(10 * weight_kg + 6.25 * height_cm - 5 * age + (5 if male else -161))` (Mifflin-St Jeor)
     - `visceral_fat_level = clamp(round(1 + 0.16 * max(0, body_fat_pct - (10 if male else 18)) + 0.18 * max(0, bmi - 21) + 0.04 * max(0, age - 25)), 1, 59)`
     - `body_age = clamp(round(age + 0.6 * (bmi - ideal_bmi) + 0.35 * (body_fat_pct - ideal_bf_pct)), max(12, age - 10), min(99, age + 15))`
3. **Weight-only reading (`body_fat_pct <= 0` AND no impedance in `[200, 1500]` Ω):**
   - Set `has_bia_data = false`.
   - Populate `weight`, `bmi`, standard weight range, obesity degree, and trends only.
   - Omit or display `"—"` for all BIA-dependent metrics, scores, body type, segments, and control targets. Never display `0`, `NaN`, or `Infinity`.

### 6.3 Exact Derived Conversions (`derived_exact`)
- `fat_mass_kg = weight_kg * (body_fat_pct / 100.0)`
- `water_mass_kg = weight_kg * (water_pct / 100.0)`
- `protein_mass_kg = weight_kg * (protein_pct / 100.0)`
- `muscle_mass_pct = (muscle_mass_kg / weight_kg) * 100.0`
- `skeletal_muscle_pct = (skeletal_muscle_kg / weight_kg) * 100.0`
- **Unit conversions:**
  - `1 kg = 2.20462262185 lb`
  - `1 st = 14 lb`
  - `1 in = 2.54 cm`
- **Impedance Display Ordering** (10-channel dual-frequency scan):
  - Map raw array `raw[0..9]` to display order `[raw[2], raw[1], raw[0], raw[4], raw[3], raw[7], raw[6], raw[5], raw[9], raw[8]]`, rounded to 1 decimal place.
  - Label channels consistently across two frequency bands (`50 kHz`, `250 kHz`) and five segments (`Trunk`, `Left Arm`, `Right Arm`, `Left Leg`, `Right Leg`).

### 6.4 Clean-Room Open Formulas for Full Wyze Report Parity (`estimated_open`)

Let `round1(x)` round half-away-from-zero to 1 decimal, `round2(x)` to 2 decimals, and `clamp(x, lo, hi) = min(max(x, lo), hi)`.

#### (1) Standard Weight & BMI Reference
- `bmi = weight_kg / (height_m^2)` (use scale's `bmi` when `> 0`)
- BMI cutoffs: Underweight `< 18.5`, Normal `18.5–24.9`, Overweight `25.0–29.9`, Obese `>= 30.0`
- `ideal_bmi = 22.0` (male) | `21.0` (female)
- `weight_standard = ideal_bmi * height_m^2`
- `weight_min = 18.5 * height_m^2`
- `weight_max = 24.9 * height_m^2`

#### (2) Sex- & Age-Stratified Healthy Reference Ranges

**Body Fat % (Gallagher / WHO-aligned bands):**

| Sex | Age | Low | Normal (`bf_min`–`bf_max`) | High | Very High | `ideal_bf_pct` |
|---|---|---|---|---|---|---:|
| Male | ≤ 39 | `< 8.0` | `8.0 – 20.0` | `20.1 – 25.0` | `> 25.0` | `14.0` |
| Male | 40 – 59 | `< 11.0` | `11.0 – 22.0` | `22.1 – 28.0` | `> 28.0` | `16.5` |
| Male | ≥ 60 | `< 13.0` | `13.0 – 25.0` | `25.1 – 30.0` | `> 30.0` | `19.0` |
| Female | ≤ 39 | `< 21.0` | `21.0 – 33.0` | `33.1 – 39.0` | `> 39.0` | `27.0` |
| Female | 40 – 59 | `< 23.0` | `23.0 – 34.0` | `34.1 – 40.0` | `> 40.0` | `28.5` |
| Female | ≥ 60 | `< 24.0` | `24.0 – 36.0` | `36.1 – 42.0` | `> 42.0` | `30.0` |

**Other Composition Reference Ranges:**

| Metric | Male Range | Female Range | Standard / Basis |
|---|---|---|---|
| Fat Mass (kg) | `[W_std * bf_min/100, W_std * bf_max/100]` | same | `ideal_fat_mass = W_std * ideal_bf_pct/100` |
| Skeletal Muscle Mass (kg) | `0.45 * W_std * [0.90, 1.10]` | `0.36 * W_std * [0.90, 1.10]` | `smm_std = 0.45 * W_std` (M) / `0.36 * W_std` (F) |
| Muscle Mass (kg) | `[0.72 * W_std, 0.85 * W_std]` | `[0.62 * W_std, 0.75 * W_std]` | Midpoint |
| Body Water (%) | `50.0 – 65.0` | `45.0 – 60.0` | Mass range = `W_std * water_pct/100` |
| Protein (%) | `16.0 – 20.0` | `14.0 – 18.0` | Mass range = `W_std * protein_pct/100` |
| Bone Mass (kg) | `<65 kg`: `2.6`; `65–95 kg`: `3.1`; `>95 kg`: `3.6` (±12%) | `<50 kg`: `1.9`; `50–75 kg`: `2.4`; `>75 kg`: `2.9` (±12%) | Tiered by current `weight_kg` |
| Visceral Fat Level | Normal `1–9`, High `10–14`, Very High `>= 15` | same | Integer level |
| BMR (kcal/day) | Mifflin-St Jeor at `W_std` (±10%) | same | `10*W_std + 6.25*H_cm - 5*age + (+5 M / -161 F)` |
| Subcutaneous Fat (%) | `8.6 – 16.7` | `18.5 – 26.7` | See (3) below |

*(Where `W_std = weight_standard`.)*

#### (3) Subcutaneous Fat %
```text
visceral_fraction = clamp(0.08 + 0.014 * visceral_fat_level, 0.08, 0.35)   // male
                  | clamp(0.06 + 0.012 * visceral_fat_level, 0.06, 0.30)   // female
subcutaneous_fat_pct = round1(clamp(body_fat_pct * (1.0 - visceral_fraction), 2.0, body_fat_pct))
```

#### (4) Weight, Fat & Muscle Control Targets
```text
ideal_fat_mass      = weight_standard * (ideal_bf_pct / 100.0)
ideal_ffm           = weight_standard - ideal_fat_mass
fat_mass_control    = round1(ideal_fat_mass - fat_mass_kg)                 // negative = lose fat
muscle_mass_control = round1(max(0.0, ideal_ffm - lean_body_mass_kg))      // never advise losing lean mass
target_weight       = round1(lean_body_mass_kg + muscle_mass_control + ideal_fat_mass)
weight_control      = round1(target_weight - weight_kg)
```

#### (5) Obesity Degree (%)
```text
obesity_degree = round1((weight_kg / weight_standard) * 100.0)             // normal band: 90.0–110.0%
```

#### (6) SMI — Skeletal Muscle Index (kg/m²)
```text
asm_kg = left_arm_muscle_kg + right_arm_muscle_kg + left_leg_muscle_kg + right_leg_muscle_kg
smi    = round2(asm_kg / (height_m^2))
```
Clinical low-muscle cutoffs (AWGS / EWGSOP2-aligned): **Low `< 7.0`** (male), **`< 5.7`** (female). Mark `unavailable` if all four limb muscle masses are `0`.

#### (7) WHR — Waist-to-Hip Ratio
- **Manual mode (`waist_cm > 0` and `hip_cm > 0`):**
  `whr = round2(waist_cm / hip_cm)` (`provenance = "derived_exact"`).
- **Estimated mode (no tape entry):**
  ```text
  base_whr     = 0.80 (male) | 0.73 (female)
  trunk_ratio  = trunk_fat_kg / max(fat_mass_kg, 0.1)
  whr          = round2(clamp(base_whr + 0.012 * max(0, visceral_fat_level - 5) + 0.20 * (trunk_ratio - 0.50), 0.65, 1.15))
  ```
  Tag `estimated_open` and display a note: *"Estimated from trunk fat & visceral fat; enter waist/hip tape measurements for accuracy."*

#### (8) Body Type (3×3 Classification Grid)
Axes:
- **Body Fat axis:** `low` (`< bf_min`), `normal` (`bf_min..bf_max`), `high` (`> bf_max`)
- **Size/Muscle axis:** `low` (`bmi < 18.5` OR `skeletal_muscle_kg < smm_min`), `high` (`bmi >= 25.0` OR `skeletal_muscle_kg > smm_max`), else `normal`

| Size/Muscle \ Body Fat | Low BF% | Normal BF% | High BF% |
|---|---|---|---|
| **Low** | `1` — Thin | `2` — Lean | `3` — Hidden Obesity |
| **Normal** | `4` — Thin-Muscular | `5` — Standard | `6` — Overweight |
| **High** | `7` — Muscular | `8` — High-Muscle | `9` — Obese |

#### (9) Body Score (0–100)
Start at `100.0` and apply clamped deductions:
1. **BMI (max −20):** `0` if `18.5 <= bmi <= 24.9`; else `min(20, 2.5 * distance_to_nearest_bound)`.
2. **Body Fat % (max −25):** `0` if `bf_min <= body_fat_pct <= bf_max`; else `min(25, 2.2 * distance_to_nearest_bound)`.
3. **Skeletal Muscle / SMI (max −25):** `0` if `skeletal_muscle_kg >= smm_min` (and SMI ≥ cutoff if available); else `min(25, 5.0 * max(0, smm_min - skeletal_muscle_kg))`.
4. **Visceral Fat (max −20):** `0` if `visceral_fat_level <= 9`; else `min(20, 3.0 * (visceral_fat_level - 9))`.
5. **Segmental L/R Symmetry (max −10):** `sym_pen = 0` if `max(arm_imbal, leg_imbal) <= 5%`; else `min(10, 0.8 * (max(arm_imbal, leg_imbal) - 5))`.
6. **Athletic bonus (`+3`):** Add `3` if `skeletal_muscle_kg > smm_std` AND `bf_min <= body_fat_pct <= bf_max` AND `visceral_fat_level <= 9`.
7. **Result:** `body_score = clamp(round(score), 40, 100)` (integer).

#### (10) Segmental Fat & Muscle Analysis (% of Standard + L/R Balance)
Regional share constants (each group sums to `1.0`):
- **Fat shares (male & female):** `trunk = 0.52`, `left_arm = 0.06`, `right_arm = 0.06`, `left_leg = 0.18`, `right_leg = 0.18`.
- **Muscle shares (male):** `trunk = 0.46`, `left_arm = 0.075`, `right_arm = 0.075`, `left_leg = 0.195`, `right_leg = 0.195`.
- **Muscle shares (female):** `trunk = 0.48`, `left_arm = 0.065`, `right_arm = 0.065`, `left_leg = 0.195`, `right_leg = 0.195`.

Calculations:
```text
segment_fat_pct_of_std    = round1((seg_fat_kg    / (ideal_fat_mass * fat_share))    * 100.0)
segment_muscle_pct_of_std = round1((seg_muscle_kg / (smm_std        * muscle_share)) * 100.0)
```
Normal evaluation bands:
- **Segmental Fat (% of std):** `80.0 – 160.0` (Low `< 80`, Normal `80–160`, High `> 160`)
- **Segmental Muscle — Arms (% of std):** `80.0 – 120.0` (male) | `80.0 – 115.0` (female)
- **Segmental Muscle — Trunk & Legs (% of std):** `90.0 – 110.0`

**L/R Symmetry Index** (for arm muscle pair and leg muscle pair; guard against `L + R == 0`):
```text
imbalance_pct = round1(abs(L - R) / ((L + R) / 2.0) * 100.0)
```
Status: `< 5.0%` = Balanced, `5.0–10.0%` = Slight Imbalance, `> 10.0%` = Imbalanced.

#### (11) 30-Minute Exercise Calorie Estimates (ACSM)
```text
kcal_30min = round1((weight_kg * 30.0 * MET * 3.5) / 200.0)
```
Activities (Compendium of Physical Activities METs):

| Activity | MET | Activity | MET | Activity | MET |
|---|---:|---|---:|---|---:|
| Slow Walking | `3.5` | Yoga | `3.0` | Swimming | `6.0` |
| Brisk Walking | `5.0` | Cycling | `6.0` | Stair Climbing | `4.0` |
| Jogging | `7.0` | Basketball | `6.5` | Hiking | `6.0` |

#### (12) 7-Day Trend Series
Given measurements sorted newest-first ending at (and including) the report measurement:
1. Group by local calendar day (`YYYY-MM-DD`).
2. Take at most the **7 most recent distinct calendar days**.
3. For each day, produce three series points:
   - **Weight:** latest record that day.
   - **Body Fat %:** latest record that day with `body_fat_pct > 0` (omit/null if none).
   - **Muscle Mass:** latest record that day with `muscle_mass_kg > 0` (omit/null if none).

---

## 7. Mobile App Screens, User Flows & Report Layout

### 7.1 Onboarding & Pairing
1. Zero-account welcome screen explaining local-only storage & privacy guarantee.
2. OS Bluetooth permission prompt (with clear rationale).
3. Scan list displaying nearby `WL_SCLBO` scales with RSSI signal indicator.
4. Connect → `0xF4` handshake → `0xA801` time sync (+ `0xA840` if requested) → read `0xA81B`, `0xA81F`, `0xA823`.
5. Offer to **Import existing profiles** discovered on the scale or **Create first local profile** (pushed via `0xA826`).

### 7.2 Home Dashboard
- Top bar: Active user switcher dropdown + BLE connection status pill (`Disconnected` / `Scanning` / `Connected` / battery %) + one-tap **Sync** action.
- Latest weigh-in hero card: Weight (in preferred unit), delta vs previous, BMI, Body Fat %, Body Score badge.
- Metric grid tiles with Low / Normal / High range bar indicators.
- Mini 5-segment body preview (color-coded by segmental balance/status).
- Primary CTAs: **Full Body Report** and **Start Weigh-In** (plus Guest Mode shortcut).

### 7.3 Live Weigh-In & Guest Mode
- Real-time animated weight display while `measurement_state < 2`.
- Step-by-step progress cue when impedance scan begins (reminding user to hold handle and stay still).
- Completion haptic + optional chime when `measurement_state >= 2`; auto-send `0xA824` ACK, save to SQLite, and open summary/report card.
- **Guest Mode:** Prompts for temporary sex/age/height, performs live weigh-in, generates full report (view/share PNG/PDF), and **does not** pollute saved user profiles or scale memory.

### 7.4 History Sync & Unassigned Claim Flow
- Selecting the active user sends `0xA822`, automatically triggering `0xA825` history push.
- Enforces the **DB-commit-before-ACK** rule (§4.6) and respects `non_destructive_history`.
- Shows a non-intrusive banner when unassigned/unknown-user measurements exist, allowing the user to **Claim** (assign to a profile and run `estimateFallbackBia` if BIA fields are missing) or **Discard**.

### 7.5 Full Body Composition Report Screen & Shareable Export
Zoomable full-page visual report (plus expandable interactive cards) matching full Wyze report parity:
1. **Header:** User nickname, date/time, age, sex, height, Body Score (`0–100`).
2. **Body Composition Analysis:** Weight, Fat Mass, Bone Mass, Protein Mass, Body Water Mass, Muscle Mass, Skeletal Muscle Mass with visual Low/Normal/High range bars.
3. **Weight Control Targets:** Target Weight, Weight Control, Fat Mass Control, Muscle Mass Control.
4. **Obesity & Metabolic Evaluation:** BMI, Body Fat %, Obesity Degree %, Body Type 3×3 highlighted grid, Visceral Fat Level, BMR, Fat-Free Body Weight (LBM), Subcutaneous Fat %, SMI, Body Age, WHR (with manual tape edit shortcut).
5. **Segmental Fat & Muscle Maps:** Front/silhouette 5-segment diagrams showing both mass (kg/lb) and `% of standard`, plus Arm/Leg L/R symmetry badges.
6. **10-Channel Bioimpedance Table:** Reordered readings across 50 kHz / 250 kHz × 5 segments (Ω).
7. **30-Minute Exercise Burn Cards:** 9 activity kcal estimates.
8. **7-Day Trend Mini-Charts:** Weight, Body Fat %, Muscle Mass.
9. **Provenance Legend:** Small footer explaining `Scale`, `Derived`, and `Open Estimate` badges + engine version (`open-v1.0`).
- **Export:** Render off-screen to high-DPI PNG (≥ 2× scale) and multi-page or tall single-page PDF, sharing via native OS Share Sheet.

### 7.6 Trends, History & Goals
- Interactive charts with range tabs (`7D` / `30D` / `90D` / `1Y` / `All`) across weight, BF%, muscle mass, SMM, visceral fat, BMI, and body score.
- Searchable/filterable measurement history list with swipe-to-delete, reassign user, and manual waist/hip tape entry.
- Goal tracker (`weight`, `body_fat_pct`, `muscle_mass_kg`, `skeletal_muscle_kg`); updating weight goal syncs `target_value` back to the scale via `0xA826`.
- CSV / JSONL export controls.

### 7.7 Multi-User & Scale Settings
- Manage up to 8 profiles (create / edit / delete / set active) synced with `0xA823` / `0xA826` / `0xA80B` / `0xA822`.
- Display unit selector (`kg` / `lb` / `st`) synced via `0xA804`.
- Manual **Sync Clock & Timezone** (`0xA801` / `0xA840`).
- Read-only device metadata (model, serial, FW version, HW version).
- Toggle: **Non-destructive history sync** (default ON — do not ACK `0xA825`).
- Toggle: **Database encryption** & biometric app lock.
- Toggle: **Health Connect / HealthKit export** (default OFF).
- Backup / Restore portable archive.
- Expandable **BLE & WFAP Diagnostic Console** (redacts personal IDs/weights on copy/export).

---

## 8. Test Vectors, Mock Harness & Acceptance Criteria

### 8.1 Byte-Level Protocol Test Vectors (All Synthetic / Sanitized)

#### RFC 5869 HKDF-SHA256 Vector 1
- `IKM`: `0b` repeated 22 times
- `salt`: `000102030405060708090a0b0c`
- `info`: `f0f1f2f3f4f5f6f7f8f9`
- `length`: `42`
- **Expected OKM:** `3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865`

#### WFAP v2 Handshake Frame Prefix
- Frame length: `89` bytes
- First 8 bytes: `00f40055f2005100`
- Followed by 16-byte salt + 65-byte uncompressed P-256 point (`04 || X || Y`).

#### `0xA801` Time Sync
- Request (`unix_ts=1700000000`, `os_marker=1`): `1600070001a800f1536501`
- Response (live-captured RX tag `0x0122`): `2201030001a800` → `{cmd: "0xA801", status: 0}`
- Response with optional metadata: `1600060001a800070301` → `{status: 0, device_type: 7, algorithm_version: 3, need_timezone: 1}`

#### `0xA840` Timezone Sync (Negative Offset)
- Request (`unix_ts=1735250000`, `tz_offset_sec=-18000` / EST): `16000a0040a850d06d6750460080`
- Encoded offset word: `0x80004650` (`0x80000000 | 18000`).

#### `0xA804` Display Unit
- `kg`: `1600030004a800`
- `lb`: `1600030004a801`
- `st`: `1600030004a802`

#### `0xA81B` Firmware / `0xA81F` Hardware / `0xA80C` Bind State
- `0xA81B` rsp: `160005001ba8020009` → `firmware_version = "2.0.9"`
- `0xA81F` rsp: `160005001fa8010203` → `hardware_version = "1.2.3"`
- `0xA80C` rsp: `160004000ca80102` → `status = 1`, `color = 2`

#### `0xA80B` Delete User
- Request (`user_id = 00112233445566778899aabbccddeeff`):
  `160012000ba800112233445566778899aabbccddeeff`

#### `0xA826` Add/Update User (Synthetic `"Alice"`)
- Inputs: `user_id = 00112233445566778899aabbccddeeff`, `weight_kg = 75.4`, `sex = 1`, `age = 35`, `height_cm = 180`, `athlete = 0`, `weight_only = 0`, `imps = [500.5] * 10`, `target_cur = 75.4`, `target_val = 70.0`, `icon = 3`, `nick = "Alice"`
- **Expected 62-byte TLV:**
  ```text
  16003a0026a800112233445566778899aabbccddeeff741d0123b400008d138d138d138d138d138d138d138d138d138d1301741d581b010305416c696365
  ```
- In `0xA823` response form, prepend `count = 0x01` (no per-record `cmd`) and pad `"Alice"` with 10 `0x00` bytes to 15 bytes.

#### `0xA824` Live-Captured Tag-`0x0122` Sample (Unassigned, 17.8 kg)
```text
2201570024a8640000000000000000000000000000000000000000000000f40600000000000000000000000000000000000000000000000000000000000000000000002b0100000000000000000000000000000000000000000000
```
Expected: `cmd = "0xA824"`, `kind = "live"`, `battery = 100`, `display_unit = 0`, `weight_kg = 17.8`, `body_fat_pct = 0.0`.

#### `0xA824` Full Synthetic Measurement
Inputs: `battery=88`, `unit=2 (lb)`, `user_id=0102030405060708090a0b0c0d0e0f10`, `sex=1`, `age=35`, `height_cm=180`, `athlete=0`, `weight_only=0`, `state=2`, `weight_kg=75.40`, `imps=[500.0, 501.0, ..., 509.0]`, `bfp=18.5`, `muscle=55.0`, `bone=3.2`, `water=58.0`, `protein=18.0`, `lbm=61.5`, `vfal=8`, `bmr=1650`, `body_age=33`, `bmi=23.3`, `skeletal_muscle=45.0`, `seg_fat=[61.5, 3.1, 3.2, 9.5, 9.6]`, `seg_muscle=[55.0, 2.9, 3.0, 8.8, 8.9]`.
```text
1600570024a858020102030405060708090a0b0c0d0e0f100123b4000002741d881392139c13a613b013ba13c413ce13d813e213b9002602204402b400670208720621e900c20167021f0020005f00600026021d001e0058005900
```

#### `0xA825` Full Synthetic History (`count=1`, `unix_time=1735250000`)
Same body as above, no battery/unit/state:
```text
1600590025a80150d06d670102030405060708090a0b0c0d0e0f100123b40000741d881392139c13a613b013ba13c413ce13d813e213b9002602204402b400670208720621e900c20167021f0020005f00600026021d001e0058005900
```

### 8.2 Required Automated Test Suites
1. **Crypto & Framing (`wfap-v2`):**
   - Pass RFC 5869 Vector 1.
   - Pass full ephemeral P-256 ECDH handshake + bidirectional AES-128-GCM roundtrip with **16-byte IV** (verifying `byte0 == 0x21` on first encrypted message).
   - Pass multi-frame fragmentation & reassembly with `mtu = 64` (≥ 4 frames) and concatenated multi-frame indications.
   - Reject out-of-order frames, mid-message `enc_type` change, replayed/non-increasing `rx_seq`, `rx_seq == 0`, and flipped ciphertext/tag bytes.
2. **Mock BLE Scale Loopback (`scale-protocol` + `local-store`):**
   - Enforce mandatory `0xA801` ordering before `0xA81B`/`0xA81F`/`0xA823`.
   - Accept RX TLV tags `0x0122` and `0x0016`; always emit TX tag `0x0016`.
   - Enforce the 8-user limit on `0xA826`.
   - Verify existing 10 impedances are preserved when updating a user profile.
   - Verify **SQLite transaction commit completes BEFORE sending `0xA825` ACK** (when destructive sync is explicitly enabled).
   - Verify zero `0xA825` ACKs are sent when `non_destructive_history == true`.
   - Verify re-ingesting identical unacked `0xA825` records produces zero duplicates via `idx_measurements_dedup`.
3. **Analytics Engine (`analytics-engine`):**
   - Test boundary values for every sex × age stratum.
   - Verify weight-only reading (`body_fat_pct = 0`, all impedances `0`) yields `has_bia_data = false` with no `NaN`/`Infinity`/zero-bogus scores.
   - Verify Sun et al. (2003) fallback BIA runs only when valid `R50 ∈ [200, 1500]` exists and tags output `estimated_open`.
   - Verify L/R symmetry index, manual vs estimated WHR provenance switch, unit conversions (`kg`/`lb`/`st`, `cm`/`in`), and deterministic identical output across repeated invocations.
   - Verify impedance display reordering `[2, 1, 0, 4, 3, 7, 6, 5, 9, 8]`.

### 8.3 Hardware-in-the-Loop (HIL) Acceptance Checklist
Run against a real `WL_SCLBO` scale with phone Wi-Fi and cellular disabled (airplane mode + Bluetooth ON):
- [ ] Discovers `WL_SCLBO` within 5 s via name or manufacturer ID `0x0870`.
- [ ] Connects, negotiates MTU 247, enables CCCD indications (`02 00`), completes `0xF4` ECDH handshake, and completes `0xA801` before the 5 s idle timeout.
- [ ] Reads firmware version (`0xA81B`), hardware version (`0xA81F`), and stored user list (`0xA823`).
- [ ] Live weigh-in streams intermediate `0xA824` weights, auto-ACKs `measurement_state >= 2`, persists measurement locally, and renders full report offline.
- [ ] Non-destructive history sync (`0xA822` → `0xA825`) saves records without duplicating on repeat sync and without erasing scale queue.
- [ ] Creating, updating (preserving impedances), selecting, and deleting a test user profile (`0xA826`/`0xA822`/`0xA80B`) works cleanly.
- [ ] Display unit switch (`0xA804` `kg` ↔ `lb` ↔ `st`) updates the scale screen.
- [ ] Full report exports cleanly to PNG and PDF and opens in the OS share sheet with zero network calls.
