# SkynetVPN Native Core Assets

If the Xray binary is missing for the device ABI, `XrayCoreManager` fails the
connection instead of faking a connected state.

## Xray core (OneRing build)

The Xray executable is shipped as a JNI library and run as a subprocess
(`xray run -config <file>`):

```text
app/src/main/jniLibs/<abi>/libxray.so
```

It is **built from source** in CI (`.github/workflows/build-apk.yml`) from the
OneRing fork `https://github.com/zaiyin/xray-onering`, pinned at commit
`faf17b11267961673fda62a3c6ba6c1d7c3e4ee3` (Xray-core v26.11.9 + OneRing
WebSocket patch, MPL-2.0). Stock XTLS binaries do not understand the
`onering:<origin>:<cover>` serverName, so do not replace this binary with a
stock release build if OneRing support is needed.

To build it yourself (needs Go 1.27+ and the Android NDK):

```bash
git clone https://github.com/zaiyin/xray-onering.git
cd xray-onering && git checkout faf17b11267961673fda62a3c6ba6c1d7c3e4ee3
# arm64-v8a
GOOS=android GOARCH=arm64 CGO_ENABLED=1 \
  CC=<ndk>/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang \
  go build -trimpath -buildvcs=false \
    -ldflags="-s -w -buildid= -checklinkname=0 -extldflags=-Wl,--pack-dyn-relocs=android" \
    -o libxray.so ./main
# x86_64: GOARCH=amd64 and x86_64-linux-android24-clang
```

Geo data is fetched from the stock Xray release zip in CI and copied to app
storage at runtime from assets:

```text
app/src/main/assets/xray/<abi>/geoip.dat
app/src/main/assets/xray/<abi>/geosite.dat
```

### OneRing usage

Set `sni` to `onering:<origin-domain>:<cover-domain>` with transport
**WebSocket** and security **TLS** (enforced by config validation). The
generated outbound dials the cover domain, sends the origin as TLS SNI, and
carries the cover name in a private ClientHello extension (`0xff00`); the
WebSocket `Host` header uses the origin domain. Certificate verification
stays on (`allowInsecure: false`), so the origin certificate must be valid.

## tun2socks

Built in CI as a gomobile AAR (`app/libs/tun2socks.aar`) from
`xjasonlyu/tun2socks`; see `.github/workflows/build-apk.yml`.
