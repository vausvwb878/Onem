# One Tunnel (Kotlin + Rust SSH Tunnel VPN)

Klien SSH Tunnel VPN ringan untuk Android (`minSdk 24`, `targetSdk 36`, package `com.onetunnel.app`) dengan UI XML Material Components bertema Navy (`#0B1220`) & Emas (`#D4AF37`) serta engine jaringan Rust (`russh` + `rustls` + `tokio-tungstenite` + `smoltcp`).

## Struktur Folder

```text
├── build.sh                                # Skrip build Rust (cargo-ndk) + Gradle APK
├── .github/workflows/release.yml           # CI/CD GitHub Actions untuk Release Split APK
├── rust/
│   ├── Cargo.toml                          # Crate cdylib onetunnel_core (LTO, opt-level="z", strip)
│   └── src/
│       ├── lib.rs                          # Entrypoint JNI + lifecycle Tokio runtime
│       ├── config.rs                       # Deserialisasi JSON profil & pengaturan
│       ├── jni_bridge.rs                   # Callback protect(fd), log, dan statistik ke Kotlin
│       ├── transport.rs                    # 6 mode koneksi (TLS, Proxy+SNI, SNI Spoof, WS, WSS, CF)
│       ├── ssh_client.rs                   # Sesi SSH2 (russh), auth password/key, keepalive, zlib
│       ├── socks5.rs                       # Proxy SOCKS5 lokal -> SSH direct-tcpip
│       ├── udpgw.rs                        # Relay UDP via BadVPN UDPGW over SSH direct-tcpip
│       ├── dns_proxy.rs                    # Forward DNS-over-TCP lewat SSH (anti DNS leak)
│       └── tun2socks.rs                    # Stack IPv4/IPv6 smoltcp membaca/menulis TUN fd
└── app/src/main/
    ├── AndroidManifest.xml                 # ServiceVpn (BIND_VPN_SERVICE, specialUse) & QS Tile
    ├── jniLibs/{arm64-v8a,armeabi-v7a}/    # Output libonetunnel_core.so dari cargo-ndk
    ├── java/com/onetunnel/app/
    │   ├── OneTunnelApp.kt
    │   ├── model/TunnelModels.kt           # 6 TunnelMode, AuthType, PerAppMode, State models
    │   ├── data/KeystoreCrypto.kt          # Enkripsi AES-256-GCM Android Keystore
    │   ├── data/ProfileRepository.kt       # DataStore terenkripsi, CRUD, JSON import/export, Ping
    │   ├── data/TunnelStateRepository.kt   # StateFlow status, speed stats, log realtime
    │   ├── nativebridge/NativeTunnelBridge.kt
    │   ├── vpn/ServiceVpn.kt               # VpnService nyata, protect(), NetworkCallback, notif
    │   ├── vpn/OneTunnelTileService.kt     # Quick Settings Tile on/off
    │   └── ui/                             # MainActivity, Home/Profiles/Editor/Logs/Settings + ConnectOrbView
    └── res/                                # XML Views, tema Navy+Gold, dan vector drawables
```

## Langkah Build Lokal

1. Pastikan **Android NDK**, **Rust**, dan **cargo-ndk** terpasang:
   ```bash
   cargo install cargo-ndk
   rustup target add aarch64-linux-android armv7-linux-androideabi
   ```
2. Jalankan `./build.sh assembleRelease` (atau `./build.sh assembleDebug` untuk debug).
   - Skrip ini otomatis mengompilasi `rust/` ke `app/src/main/jniLibs/arm64-v8a/libonetunnel_core.so` dan `armeabi-v7a/libonetunnel_core.so`, lalu memaketkan APK melalui Gradle.

## Teknik Menekan Ukuran APK Release (Target 1–15 MB)

1. **XML Views + Material Components tanpa Jetpack Compose / Retrofit / Room / Tink**: menghindari overhead runtime & bytecode ~8–15 MB; enkripsi menggunakan `AndroidKeyStore` + `javax.crypto` bawaan SDK (0 KB tambahan).
2. **ABI Split (`arm64-v8a` & `armeabi-v7a`)** pada build release: setiap APK hanya membawa satu arsitektur `.so`, bukan fat APK dengan `x86`/`x86_64`.
3. **R8 (`isMinifyEnabled = true`) + `isShrinkResources = true` + `isCrunchPngs = true`**: menghapus kelas, method, dan resource tak terpakai serta metadata Kotlin/DebugProbes.
4. **Profil Release Rust Agresif (`Cargo.toml`)**:
   - `opt-level = "z"` (optimasi ukuran biner minimum)
   - `lto = true` & `codegen-units = 1` (dead-code elimination lintas crate)
   - `panic = "abort"` (membuang tabel stack-unwinding)
   - `strip = true` (membuang simbol debug dari `.so`)
5. **Pure-Rust TLS (`rustls` + `ring`)**: tidak membawa `libssl.so` / `libcrypto.so` OpenSSL C yang besar.
