# zano-kit-android

An Android SDK for Zano cryptocurrency integration. Two-module Gradle project:
- **`zanokit/`** — the library module
- **`app/`** — demo app (Jetpack Compose, 3 screens: Balance, Transactions, Send)

**Language:** Pure Kotlin. No Java.

---

## Native Library Stack

Zano's C++ engine is cross-compiled into static `.a` libraries and statically linked into a single JNI shared library `libzanokit.so` at build time.

```
Kotlin (ZanoNative.kt)
    ↓  JNI calls
zanokit/src/main/cpp/zano_jni.cpp       ← JNI bridge (Java_io_horizontalsystems_zanokit_ZanoNative_*)
zanokit/src/main/cpp/wallet2_api_c.cpp  ← C wrapper around plain_wallet:: API
zanokit/src/main/cpp/helpers.cpp        ← utility functions
    ↓  links against
zanokit/external-libs/{ABI}/*.a         ← 18 prebuilt static libs per ABI
```

`wallet2_api_c.cpp` and `helpers.cpp` wrap the C++ `plain_wallet::` namespace into C-linkage `ZANO_PlainWallet_*` functions that the JNI bridge calls.

### Static Libraries Per ABI

| Library | Contents |
|---------|----------|
| `libwallet.a` | Zano wallet engine (`plain_wallet::` API) |
| `libcurrency_core.a` | Zano currency and account logic |
| `libcommon.a` | Zano common utilities |
| `libzano_crypto.a` | Zano crypto primitives (renamed from `libcrypto.a` — see below) |
| `libz.a` | zlib |
| `libboost_atomic/chrono/date_time/filesystem/program_options/regex/serialization/system/thread/timer/wserialization.a` | Boost 1.84.0 (11 libs) |
| `libssl.a` | OpenSSL 3.1.8 |
| `libcrypto.a` | OpenSSL 3.1.8 |

ABIs: `arm64-v8a`, `armeabi-v7a`, `x86_64`

**Why `libzano_crypto.a`:** Zano's build produces a `libcrypto.a` (~1.7 MB) for its own crypto primitives. OpenSSL also produces `libcrypto.a` (~10 MB). Both are needed. The copy step renames Zano's to `libzano_crypto.a` so they can coexist; `CMakeLists.txt` declares them as separate CMake targets.

---

## Cross-Compiling the Native Libraries

These steps produce the `.a` files in `zanokit/external-libs/`. Run them whenever updating the Zano source version or reapplying patches.

### Prerequisites

- macOS with Xcode command line tools
- Android Studio with:
  - NDK `27.0.12077973` (r27)
  - CMake `3.22.1`
- CMake on PATH: `export PATH="$HOME/Library/Android/sdk/cmake/3.22.1/bin:$PATH"`
- NDK env var: `export ANDROID_NDK_ROOT=$HOME/Library/Android/sdk/ndk/27.0.12077973`

### Step 1 — Clone the build system and Zano source

```bash
git clone --recursive https://github.com/hyle-team/zano_native_lib ~/zano_native_lib
cd ~/zano_native_lib

# Pin the Zano source to the release the current external-libs were built from
# (Zano 2.2.3.601 — untagged, head of the release_compact branch; Zano confirmed it as the
# build for mobile wallets. node.zano.org answers GENESIS_MISMATCH to getblocks.bin requests
# without m_return_compact, i.e. to 600 and older):
cd Zano
git fetch origin
git checkout 9adfb6b0   # 2.2.3.601 "lifted version" on release_compact
git submodule update --init contrib/miniupnp contrib/jwt-cpp contrib/bitcoin-secp256k1
cd ..
```

(The `contrib/tor-connect` submodule was removed upstream in 2.2.x; `bitcoin-secp256k1` and `jwt-cpp` are new.)

### Step 2 — Provide OpenSSL 3.1.8 and Boost 1.84.0 prebuilts

The repo ships prebuilt Boost/OpenSSL in `_libs_android/{boost,openssl}/{ABI}/` as **Git LFS pointers**. If `git-lfs` is installed, fetch them with:

```bash
git lfs pull --include="_libs_android/**"
```

Without LFS, build them locally with the thirdparty scripts and place the resulting `.a` files into the same layout (`_libs_android/boost/{ABI}/lib/`, `_libs_android/openssl/{ABI}/lib/`; Boost headers go to `_libs_android/boost/include/`):

```bash
export ANDROID_NDK_ROOT=$HOME/Library/Android/sdk/ndk/27.0.12077973
./thirdparty/openssl/android/build-all.sh
./thirdparty/boost/android/build.sh
```

The `VERSION` files in each `{ABI}` directory (`1.84.0` / `3.1.8`) are plain text shipped with the repo — `build/android/build.sh` reads them and fails if missing.

Boost libraries: atomic, chrono, date_time, filesystem, program_options, regex, serialization, system, thread, timer, wserialization.

**libbacktrace** (`_libs_android/libbacktrace/`) is a new optional Boost.Stacktrace backend. Our build has it disabled (directory renamed to `libbacktrace.disabled`) so Zano falls back to the basic backend — the LFS pointer files would otherwise be picked up as real archives and break the link. If enabling it, `libbacktrace.a` must also be linked into `libzanokit.so`.

### Step 3 — Apply patches

```bash
# Zano source patches:
cd ~/zano_native_lib/Zano
git am ~/StudioProjects/zano-kit-android/patches/0001-Add-generate_address-and-generate_address_from_deriv.patch
git am ~/StudioProjects/zano-kit-android/patches/0002-Increase-plain_wallet-RPC-timeout-to-20s-with-3-atte.patch
git am ~/StudioProjects/zano-kit-android/patches/0004-Route-daemon-connections-through-an-optional-SOCKS5-.patch
git am ~/StudioProjects/zano-kit-android/patches/0005-Name-the-daemon-call-in-a-no-connection-transfer-er.patch
git am ~/StudioProjects/zano-kit-android/patches/0006-Hand-the-transaction-to-the-caller-when-its-broadca.patch
git am ~/StudioProjects/zano-kit-android/patches/0007-Change-the-daemon-address-without-racing-a-request.patch
git am ~/StudioProjects/zano-kit-android/patches/0008-Make-the-broadcast-once.patch
git am ~/StudioProjects/zano-kit-android/patches/0009-Keep-a-wallet-watch-only-and-sign-for-it-per-call.patch

# Build-system patch (applies to zano_native_lib itself, not the Zano submodule):
cd ~/zano_native_lib
git am ~/StudioProjects/zano-kit-android/patches/0003-zano_native_lib-android-build-file-prefix-map.patch
```

See [Patches](#patches) below for what these change.

### Step 4 — Build the Zano libraries

```bash
cd ~/zano_native_lib
export PATH="$HOME/Library/Android/sdk/cmake/3.22.1/bin:$PATH"
export ANDROID_NDK_ROOT=$HOME/Library/Android/sdk/ndk/27.0.12077973
./build/android/build.sh arm64-v8a
./build/android/build.sh armeabi-v7a
./build/android/build.sh x86_64
```

(`./build/android/build-all.sh` builds all four ABIs including `x86`, which the kit doesn't ship.) The script runs CMake with:
```
-DCMAKE_SYSTEM_NAME=Android
-DCMAKE_SYSTEM_VERSION=26          (default; override with ANDROID_TARGET env var)
-DCMAKE_ANDROID_STL_TYPE=c++_static
-DDISABLE_TOR=TRUE
-mno-unaligned-access              (armeabi-v7a only)
```

Output: `_install_android/{ABI}/lib/{libwallet,libcurrency_core,libcommon,libcrypto,libz}.a` and shared headers in `_install_android/include/`.

### Step 5 — Copy libraries and headers into the project

```bash
for ABI in arm64-v8a armeabi-v7a x86_64; do
  DEST=~/StudioProjects/zano-kit-android/zanokit/external-libs/$ABI
  mkdir -p $DEST

  # Zano libs (rename libcrypto.a to avoid collision with OpenSSL)
  cp ~/zano_native_lib/_install_android/$ABI/lib/libwallet.a        $DEST/
  cp ~/zano_native_lib/_install_android/$ABI/lib/libcurrency_core.a $DEST/
  cp ~/zano_native_lib/_install_android/$ABI/lib/libcommon.a        $DEST/
  cp ~/zano_native_lib/_install_android/$ABI/lib/libcrypto.a        $DEST/libzano_crypto.a
  cp ~/zano_native_lib/_install_android/$ABI/lib/libz.a             $DEST/

  # Boost
  cp ~/zano_native_lib/_libs_android/boost/$ABI/lib/*.a $DEST/

  # OpenSSL
  cp ~/zano_native_lib/_libs_android/openssl/$ABI/lib/libssl.a    $DEST/
  cp ~/zano_native_lib/_libs_android/openssl/$ABI/lib/libcrypto.a $DEST/
done

# Headers — the kit only needs these two from the install (now architecture-shared):
cp ~/zano_native_lib/_install_android/include/plain_wallet_api.h \
   ~/zano_native_lib/_install_android/include/plain_wallet_api_defs.h \
   ~/StudioProjects/zano-kit-android/zanokit/external-libs/include/
```

`external-libs/include/wallet2_api_c.h` and `zano_checksum.h` are our own files — never overwrite them. `plain_wallet_api.h` may only be copied from a **patched** source tree: the patch adds the `deinit`, `get_timestamp_from_word`, `generate_address`, and `generate_address_from_derivation` declarations the kit's C wrapper requires.

### Step 6 — Sanity-check the diff

After copying, `git status` on `external-libs/` tells you whether the rebuild did what you expected.

**On a pure Zano version bump, expect exactly two libs to change per ABI: `libwallet.a` and
`libcurrency_core.a`.** They are the only archives that embed the version string, and that string
carries the git hash of the patch-stack HEAD (e.g. `2.2.1.506[3a18f65]`) — so they change on *every*
rebuild even when no source did. Everything else is content-addressed in practice: the archives carry
no timestamps, so unchanged sources compiled with unchanged flags produce byte-identical `.a` files.

Read anything else that changed as a signal, not noise:

| What changed | What it means |
|---|---|
| `libcommon.a` | `src/common/` changed upstream — or, more likely, **compile flags/toolchain moved**. A global flag rewrites every object: introducing `patches/0003` alone changed this lib (117 embedded path strings → 0) with no source change at all. |
| `libzano_crypto.a` | `src/crypto/` changed — e.g. the chacha unaligned-access fix (former `patches/0004`) changed it on `armeabi-v7a` only, since the `memcpy` helpers alter codegen solely on strict-alignment targets. |
| `libz.a` | zlib moved. It has never changed to date; treat it as suspicious. |
| Boost / OpenSSL `.a` | the `_libs_android/` prebuilts were refetched or rebuilt — not something a Zano bump should touch. |
| *only one or two ABIs* of a lib | a genuine ABI-specific codegen difference (normal for crypto/alignment work), **not** a partial copy. |

Corollary: "which libs changed" is a poor proxy for "what code changed". A commit touching only
`src/crypto/` still shows `libwallet.a` and `libcurrency_core.a` modified on all three ABIs from the
hash string alone, while the lib holding the actual fix may show up on a single ABI.

---

## Patches

All patches are in `patches/` and must be applied before building (Step 3): `0001`/`0002`/`0004`–`0009` to the Zano source, `0003` to the `zano_native_lib` build system. The Zano patches are regenerated against each new Zano release (`git format-patch` after committing the changes onto the release tag).

### `0001-Add-generate_address-and-generate_address_from_deriv.patch`

The kit's C wrapper (`wallet2_api_c.cpp`) needs four functions that Zano 2.2.x does not expose in the public `plain_wallet_api.h`:
- `generate_address` / `generate_address_from_derivation` — never existed upstream; the patch adds declaration + implementation.
- `get_timestamp_from_word` — existed in the plain_wallet API in 2.1.x, **removed upstream in 2.2.x**; the patch re-adds declaration + implementation (delegating to `currency::get_timestamp_from_word`, which still exists in `currency_format_utils`).
- `deinit` — implementation still exists in 2.2.x (used internally by the static-destroy handler) but its public declaration was removed; the patch re-adds only the declaration.

**Why the kit must keep calling `deinit()`** (in `ZanoWalletApi.closeWallet()`), even though upstream made it internal:
- `plain_wallet::init()` refuses to run when the global instance exists (`API_RETURN_CODE_ALREADY_EXISTS`). Without `deinit()` between kit stop and start, the next `init2()` is a silent no-op — the new daemon address and working dir are ignored, breaking wallet/node switching.
- `deinit()` (`quick_stop_no_save()`) is the only thing that stops the wallets_manager sync threads on Android. Upstream's replacement — a handler that runs during static object destruction — never fires on Android, because processes are killed, not exited; without our call the engine keeps polling the daemon after `stop()`.
- `closeWallet()` (which saves the wallet file) must run before `deinit()`, and both under `nativeLock`.
- Since `deinit` is now unofficial API, **re-check it on every Zano version bump** — if upstream deletes or repurposes it, move its body (release global instance + `quick_stop_no_save()`) into this patch as our own exported function.

**`src/currency_core/account.h`**
- Moves `void set_null()` from `private:` to `public:`. Required so the new `plain_wallet` functions can zero out the account object after extracting the address.

**`src/wallet/plain_wallet_api.h`**
- Re-declares `void deinit();`
- Declares the three other functions in the `plain_wallet` namespace:
  - `uint64_t get_timestamp_from_word(const std::string& word, bool& password_used)` — decodes the creation timestamp from a legacy seed word
  - `std::string generate_address(const std::string& seed, const std::string& seed_password)` — derives the wallet address from a 25-word legacy seed without opening a full wallet
  - `std::string generate_address_from_derivation(const std::string& secret_derivation_hex, bool is_auditable)` — derives the wallet address from a BIP39 secret derivation hex without opening a full wallet

**`src/wallet/plain_wallet_api.cpp`**
- Implements `get_timestamp_from_word`, `generate_address`, and `generate_address_from_derivation`.
- `generate_address`: constructs a `currency::account_base`, calls `restore_from_seed_phrase`, extracts the address string, then zeroes the account with `set_null()`.
- `generate_address_from_derivation`: hex-decodes the derivation key with `epee::string_tools::parse_hexstr_to_binbuff`, calls `restore_from_secret_derivation`, extracts the address, then zeroes the account.
- `get_timestamp_from_word`: delegates to `currency::get_timestamp_from_word`.

### `0002-Increase-plain_wallet-RPC-timeout-to-20s-with-3-atte.patch`

Fixes two send-time problems observed in production (Zano 2.2.1.502 update):

**`src/wallet/wallets_manager.cpp`**
- `HTTP_PROXY_TIMEOUT` 4000 → 20000, `HTTP_PROXY_ATTEMPTS_COUNT` 1 → 3. The `plain_wallet` engine configures every daemon RPC with these values; 4s/1-attempt made the send-time decoy fetch (`getrandom_outs4.bin`) fail with `no connection to daemon` on slow mobile networks. The retries also covered the broadcast itself (`sendrawtransaction`), which is not safe: see `0008`.

**`src/wallet/wallet_rpc_server.cpp`**
- The `not_enough_money` catch handler reports `e.to_string()` instead of `e.what()` (empty for this type), so errors include `available: X, required: Y = amount + fee` — enough to tell unsynced wallet, locked change, and fee shortfall apart remotely.

### Retired: `0004-Fix-unaligned-chacha-key-iv-access-crash-on-ARM32.patch`

**Removed at 2.2.3.600/601** — the source contains upstream commit `63d2d715` (`chacha.c` has the
`u8to32_little` memcpy helpers), and the patch no longer applies. Kept here for history.

**`src/crypto/chacha.c`**
- Replaced the `U8TO32_LITTLE`/`U32TO8_LITTLE` macros (which cast byte pointers to `uint32_t*`) with `memcpy`-based inline helpers.
- Why: `wallet2::load_keys`/`store_keys` pass `keys_file_data.iv`, which sits at offset 1 (a `uint8_t version` precedes the `#pragma pack(1)` `chacha_iv`), so the iv pointer is always misaligned. The aligned-pointer cast let the compiler emit `LDM`/`LDRD` on armeabi-v7a — instructions that fault unconditionally on unaligned addresses — crashing every wallet keys-file open/save on 32-bit ARM devices (SIGBUS in `chacha8`, Zano 2.1.x, or `chacha`/`chacha_with_counter`, Zano 2.2.x). arm64/x86 tolerate unaligned plain loads, so only ARM32 crashed.
- `memcpy` of 4 bytes compiles to the identical single load/store on arm64/x86 and to safe byte accesses on strict-alignment ARM32 — no performance change where it previously worked.
- Bug exists upstream (any strict-alignment 32-bit build). **Upstreamed and merged** as
  hyle-team/zano PR #727 (commit `63d2d715`), which is on `master`/`develop`/`release`.
- **Still required at 2.2.1.506.** The 2.2.1.506 release notes list the fix, but the tag
  (`b76fa185`, cut 2026-08-07) predates the merge — `chacha.c` at that tag still has the
  pointer-cast macros, and no release tag contains `63d2d715` yet. Keep applying this patch.
- **Drop it at the next release:** when `git am` of this patch fails with "patch does not apply",
  that means upstream now carries the fix — delete the patch instead of forcing it. Verify with
  `grep -c 'u8to32_little' src/crypto/chacha.c` on the checked-out tag (1+ = fix present).

### `0003-zano_native_lib-android-build-file-prefix-map.patch`

**`build/android/build.sh`** (in `zano_native_lib`, not the Zano submodule)
- Adds `-ffile-prefix-map=${PROJECT_ROOT}=.` to the compile flags so the builder's absolute filesystem paths don't leak into `__FILE__` strings (and thus wallet error messages) in the shipped binaries.
- Verify on the Zano libs after building: `strings libwallet.a | grep -c "$HOME"` → 0. Note the Boost
  prebuilts in `_libs_android/` are built without the flag and do retain paths (2–70 strings each);
  these do not survive into the stripped `.so`.
- The authoritative check is the shipped AAR, not the build tree — `zanokit/build/intermediates/`
  keeps stale debug `.so`s from earlier builds that still contain old absolute paths and will
  produce false positives:
  ```bash
  unzip -o zanokit/build/outputs/aar/zanokit-release.aar -d /tmp/aar >/dev/null
  for f in /tmp/aar/jni/*/libzanokit.so; do echo "$f $(strings $f | grep -c "$HOME")"; done  # all 0
  ```

### `0004-Route-daemon-connections-through-an-optional-SOCKS5-.patch`

`plain_wallet` reaches the daemon only through `epee::net_utils::http::http_universal_client`
(the `default_http_core_proxy` it syncs with and `proxy_to_daemon`), which always connected
directly. Zano's own SOCKS5 support covers only transaction and block relays, so a wallet could
not sync over Tor.

- **`contrib/epee/include/net/http_client.h`** — a process-wide SOCKS5 setting
  (`set_socks_proxy`/`get_socks_proxy`). When it is set, `http_universal_client` builds its
  client on the existing `tools::socks5::socks5_proxy_transport` with remote DNS, so hosts are
  resolved at the proxy. The setting is read on every connect, so a changed proxy applies to
  the next connection while an open one keeps its client.
- **`src/wallet/plain_wallet_api.h/.cpp`** — `plain_wallet::set_socks_proxy(host, port)`; an
  empty host connects directly again. The kit calls it through `ZanoWalletApi.setSocksProxy`
  with the JVM `socksProxyHost`/`socksProxyPort` on every `ZanoCore` start. Copy the patched
  `plain_wallet_api.h` into `external-libs/include/` (Step 5).

### `0005-Name-the-daemon-call-in-a-no-connection-transfer-er.patch`

A transfer that fails with `no_connection_to_daemon` answered with `e.what()`. That text is built
by the base class's `to_string()`, which is not virtual, so it drops the request: the kit got
`[type] wallet2.cpp:<line>` and `no connection to daemon`, the same whether the decoy request or
the broadcast itself went unanswered. Only the engine's log line named the call.

- **`src/wallet/wallet_rpc_server.cpp`** — `WALLET_RPC_CATCH_TRY_ENTRY` catches
  `no_connection_to_daemon` and answers with `e.to_string()`, which ends in
  `, request = <call>`.

`parseTransferError` in `ZanoWalletApi.kt` depends on it: a call that only reads from the daemon
is `NodeUnreachableException` (nothing was sent, sending again is safe), any other text is
`BroadcastUnconfirmedException`. Without this patch every such failure reads as unconfirmed.
That is safe, but a send that failed before the broadcast then ends in the caller's "may have
been sent" handling. After an engine update, check on a device that a refused
`getrandom_outs4.bin` still comes back as `NodeUnreachableException`.

### `0006-Hand-the-transaction-to-the-caller-when-its-broadca.patch`

When `sendrawtransaction` got no answer, the error named the call and nothing else. The daemon
may have taken the transaction, and the kit could only search the wallet's history by amount.

- **`src/wallet/wallet2.cpp`** — `send_transaction_to_network` puts the transaction into the
  error of an unanswered broadcast: `, request = sendrawtransaction, tx_id = <id>, tx_blob = <hex>`.
- **`src/wallet/wallet_rpc_server.cpp`** — `WALLET_RPC_CATCH_TRY_ENTRY` catches `tx_rejected` and
  answers with the daemon's status and the id: `..., status = <status>, tx_id = <id>`.

`parseTransferError` reads both into a `SignedTransfer`, and `ZanoCore.send` settles it with
`TransferDelivery`: the same bytes are handed to each daemon in turn and each is asked for the id
(`get_tx_details`, which looks in the chain and in the pool). One daemon that took it or has it
makes the send a success. The same bytes cannot pay twice. Without this patch the errors carry no
transaction and such a send ends as `BroadcastUnconfirmedException`, which is safe.

These calls are made by the kit over HTTP (`DaemonRpc`), not by the engine. They go through the
SOCKS proxy the engine was started with (`jvmSocksProxy`), set on the client itself, with the
daemon's name left for the proxy to resolve. `TransferDeliveryTest` checks both, and that nothing
is sent directly when the proxy does not answer.

The engine's log line for the error contains the signed transaction as hex. It is the public
transaction, not key material.

### `0007-Change-the-daemon-address-without-racing-a-request.patch`

The kit changes the wallet's daemon with the wallet open (`ZanoKit.setDaemonAddress`, through the
engine's `reset_connection_url`). `default_http_core_proxy::set_connection_addr` wrote the address
and dropped the connection without the lock every request holds, so a change while the engine's
sync thread was in a request touched the same string and connection from two threads.

- **`src/wallet/core_default_rpc_proxy.h` / `.cpp`** — `set_connection_addr` only records the new
  address under a small lock of its own. The request threads take it over with the request lock
  held (`apply_pending_connection_addr`): before every attempt in `call_request` and in
  `check_connection`. The caller does not wait for a request in flight, and the attempts left
  after a change go to the new daemon.

Checked on an arm64 emulator: 17 changes about 0.7 s apart during sync, same process, no crash.
A change still takes effect late when the engine's sync thread is waiting on a daemon that accepts
the connection and never answers: 10 to 11 s seen. The wait is in the engine.
`wallets_manager::set_remote_node_url` reaches each open wallet through its `locked_object`, so it
takes the wallet lock, which the sync thread holds for the whole request (two attempts of 5 s
here). The kit's `nativeLock` is not the cause: taking `resetConnectionUrl` out of it was tried and
changed nothing. A daemon that refuses, errors or cannot be reached fails fast and shows no such
wait. Closing it would need a patch that updates a wallet's connection without the wallet lock.

### `0008-Make-the-broadcast-once.patch`

`0002` made the engine try every daemon call three times while it gets no answer, the broadcast
included. A broadcast that got no answer may have been taken. The second try can then be answered
`BUSY`, `DISCONNECTED` or with a refusal of a transaction the daemon already has, and each of those
reads as a transaction that was never sent: the kit would build the transfer again on another
daemon and pay twice.

- **`src/wallet/core_default_rpc_proxy.h`** — `call_request` takes the number of attempts; 0 keeps
  the configured count.
- **`src/wallet/core_default_rpc_proxy.cpp`** — `call_COMMAND_RPC_SEND_RAW_TX` makes one attempt.

A broadcast without an answer now comes straight back with the transaction (`0006`), and the kit
settles it with the same bytes on the other daemons. A `BUSY` or `DISCONNECTED` answer is then the
answer to the only attempt, so "nothing was sent" holds. Every other call keeps its three attempts.

`parseTransferError` relies on this for `DAEMON_IS_BUSY` and `Transfer attempt while daemon
offline`. **Do not drop this patch on an engine update** without changing those two to unconfirmed.
A refused transaction is still looked up (`TransferDelivery.lookUp`), which holds without the patch:
the wallet's own daemon is asked whether it has it, and when it does not say, the send ends as
`SendResult.Unknown`, not as `NotSent`.

### `0009-Keep-a-wallet-watch-only-and-sign-for-it-per-call.patch`

For `ZanoWallet.WatchOnly`: a wallet file without the spend key, whose sends are signed with a
secret key the caller brings for one call. The engine's wallet (`wallet2`) can do all of it
(cold signing: `transfer` on a watch-only wallet gives `tx_unsigned_hex`, `sign_transfer`,
`submit_transfer`), but the mobile API around it could not.

- **`src/wallet/wallets_manager.cpp`** — `open_wallet` no longer answers
  `WALLET_WATCH_ONLY_NOT_SUPPORTED` for a watch-only wallet that is not auditable. Without this
  such a wallet could be made and never opened again.
- **`src/currency_core/currency_format_utils.{h,cpp}`, `account.{h,cpp}`** — `parse_tracking_seed`
  and `restore_from_tracking_seed` take `allow_non_auditable` (default `false`, upstream
  behaviour). A tracking seed (`address:view secret key[:timestamp]`) was accepted for auditable
  addresses only.
- **`src/wallet/wallet2.cpp`**
  - `restore` passes `allow_non_auditable` and opens the key-image file (`wallet.outkey2ki`) of a
    watch-only wallet before the first store, as `generate` and `load` do.
  - `prepare_file_names` cuts the extension off the wallet file's name only. It cut it off the
    whole path, so for a file without one (`…/wallets/wallet`) the key-image file landed at the
    last dot of a directory above: `/data/user/0/io.horizontalsystems` + `.outkey2ki`, outside
    the app's directory, and the wallet did not open.
  - `submit_transfer` keeps the transfer's key images **before** it broadcasts. Upstream kept
    them after, so a broadcast whose answer was lost left the wallet without them: the transfer
    could be in the network while the wallet still counted its inputs and never saw its change.
- **`src/wallet/plain_wallet_api.{h,cpp}`** — three calls that hold the spend key in a `wallet2`
  made in memory (no file, no daemon, not in the wallets manager), from the secret derivation:
  - `get_tracking_seed_from_derivation`
  - `sign_transfer`: `tx_unsigned_hex` in, `tx_signed_hex` out.
  - `restore_key_images`: `wallet2::restore_key_images_in_wo_wallet` on a closed watch-only
    wallet file. It clears the file's history, so the wallet syncs again from its start.
  Each answers `ERROR:` and the reason on failure.

The kit side is `ZanoKit.watchOnly`, `send(…, secretKey)` and `importKeyImages`. `SignedSend`
builds and signs a transfer once and submits the same signed transfer again after a daemon that
did not answer before the broadcast. `readCallUnansweredPattern` names the key-image check
`submit_transfer` makes before it broadcasts (`call_COMMAND_RPC_COMMAND_RPC_CHECK_KEYIMAGES`):
**if an engine update renames that call, an unanswered check reads as an unconfirmed broadcast**
(`SendResult.Unknown`), which is safe but wrong.

What a watch-only wallet does not do: it does not decrypt the comment of a transfer it sent, and
after it is built anew (`builtAnewFlow`) it counts spent outputs until `importKeyImages`.

---

## CMakeLists.txt (`zanokit/CMakeLists.txt`)

- Compiles three C++ sources into `libzanokit.so`: `zano_jni.cpp`, `wallet2_api_c.cpp`, `helpers.cpp`
- All 18 `.a` libs declared as `STATIC IMPORTED` targets with paths `${EXTERNAL_LIBS_DIR}/${ANDROID_ABI}/lib*.a`
- Link order: Zano libs → Boost → OpenSSL → system `log`
- `target_compile_definitions(zanokit PRIVATE ZANO_LIBS_AVAILABLE=1)` — enables the real JNI implementation (vs. stub mode)
- Linker flag: `-Wl,-z,max-page-size=16384` — required for Android 15+ 16 KB page size

## build.gradle (`zanokit/build.gradle`)

```groovy
ndkVersion '27.0.12077973'
cppFlags "-std=c++17"
arguments '-DANDROID_STL=c++_static'  // must match how Zano libs were compiled
abiFilters "armeabi-v7a", "arm64-v8a", "x86_64"
```

`c++_static` STL must match Zano's compilation. Mixing `c++_static` and `c++_shared` causes crashes at runtime.

---

## Kotlin SDK

```
zanokit/src/main/java/io/horizontalsystems/zanokit/
├── ZanoNative.kt          external fun declarations + System.loadLibrary("zanokit")
├── ZanoWalletApi.kt       JSON-RPC wrapper over ZanoNative (invoke, getBalances, transfer, etc.)
├── ZanoWallet.kt          sealed class: Bip39 / Legacy — restoreHeight computed property, clear()
├── Models.kt              data classes + sealed classes (SyncState, AssetInfo, BalanceInfo, etc.)
├── ZanoCore.kt            wallet lifecycle: start/stop/refresh, fetchBalances, fetchTransactions
├── SyncStateManager.kt    5s polling loop, network reachability guard, evaluateState() → SyncState
├── KitManager.kt          ReentrantLock singleton — enforces one active kit at a time
├── ZanoKit.kt             public API facade; address(wallet) for offline address derivation
├── util/
│   ├── RestoreHeight.kt   date → block height lookup (checkpoint table May 2019–Apr 2026)
│   └── Bip39Derivation.kt deriveZanoSecretKey — BIP39 mnemonic → 64-char hex via BouncyCastle secp256k1
└── storage/
    ├── ZanoDatabase.kt    Room database (version 1)
    ├── ZanoStorage.kt     storage abstraction
    ├── dao/               AssetDao, BalanceDao, TransactionDao, SentTransferDao, WalletInfoDao
    └── entities/          AssetEntity, BalanceEntity, TransactionEntity (PK: hash+assetId),
                           SentTransferEntity, WalletInfoEntity
```

### Wallet Types

`ZanoWallet` is a sealed class with two subtypes:

- **`ZanoWallet.Legacy`** — 25-word Electrum-style seed. Restored via `ZanoNative.restoreWallet(seed, path, password, seedPassword)`. `restoreHeight` is decoded from word 24 of the seed using `get_timestamp_from_word`.
- **`ZanoWallet.Bip39`** — 12 or 24-word BIP39 mnemonic with optional passphrase. The mnemonic is derived to a 64-char hex key via `deriveZanoSecretKey` (secp256k1 HMAC-SHA512, BouncyCastle). Restored via `ZanoNative.syncCall("restore_from_derivations", ...)`. `restoreHeight` comes from `creationTimestamp` passed at construction.

Both subtypes have a `clear()` method that zeroes the mnemonic list and passphrase string after the native wallet opens successfully.

### Offline Address Derivation

`ZanoKit.address(wallet: ZanoWallet): String?` derives the wallet's public address without opening a full wallet file. It calls:
- `ZanoNative.generateAddress(seed, seedPassword)` for Legacy wallets
- `ZanoNative.generateAddressFromDerivation(hex, false)` for BIP39 wallets (hex from `deriveZanoSecretKey`)

These map to the patched `plain_wallet::generate_address` and `plain_wallet::generate_address_from_derivation` compiled into `libwallet.a`.

### JSON-RPC Flow

All `ZanoNative.*` calls return JSON strings. Format:
```json
{"result": {...}, "error": {"code": 0, "message": ""}}
```
`ZanoWalletApi.parseResponse()` parses these — non-zero `error.code` throws `ZanoException`.

`ZanoNative.invoke(walletId, jsonRequest)` is the main method for wallet operations:
- `getbalance` → `balances[].{asset_info, total, unlocked, awaiting_in, awaiting_out}`
- `get_recent_txs_and_info3` → `transfers[].{tx_hash, subtransfers_by_pid[].subtransfers[], employed_entries, ...}`
  (must be the v3 call: the legacy v1 returns only native-coin `amount`/`is_income` per entry and **no
  per-asset subtransfers**, which makes confidential-asset transactions invisible; v3 entries also have
  no top-level `amount`/`is_income` — the kit derives `is_income` from the native subtransfer)
- `transfer` → `{tx_hash}` — on error throws `InsufficientFundsException`, `NodeUnreachableException` (daemon RPC failed/timed out mid-send, before broadcast — retryable), or `SendFailedException`

### Transaction Logic

Zano transactions have subtransfer entries — one per asset involved (v3 nests them under
`subtransfers_by_pid[]` grouped by payment id; the kit flattens the groups):
1. Skip the fee subtransfer: outgoing ZANO entry where `amount == fee`
2. Outgoing native ZANO: displayed amount is `amount - fee` (net of fee)
3. All other subtransfers: displayed amount is `amount` as-is
4. Self-send detection: when no subtransfers produce records for an outgoing tx, inspect `employed_entries.{receive, spent}` — if received + fee == spent for an asset, it's a `sentToSelf`

### SyncState Machine

```
NotStarted
    ↓ start()
NoNetwork ←→ Connecting(waiting=false)
                ↓ daemon connected, daemonHeight > 0
              [walletHeight + 2 >= daemonHeight] → Synced  (±2 tolerance: daemon tip is always ~1 block ahead of wallet)
              [behind]                           → Syncing(progress, remainingBlocks)
              [30s elapsed, no connection]       → StatusError
```

- Polls every 5 seconds via coroutine loop
- `onSyncedPoll` fires on each new block when `Synced`, triggering `refresh()` (fetch balances + transactions)
- `api.store()` called on every `Synced` state and every 2000 blocks during `Syncing`
- Network reachability monitored via `ConnectivityManager.NetworkCallback` — transitions to `NoNetwork` immediately on connectivity loss, resumes `Connecting` when network returns

### Lifecycle Threading

`ZanoKit` uses a single-threaded `lifecycleScope` (`Executors.newSingleThreadExecutor().asCoroutineDispatcher()`). Both `start()` and `stop()` dispatch work onto this executor:

```kotlin
fun start() { lifecycleScope.launch { _start() } }
fun stop()  { lifecycleScope.launch { _stop()  } }
```

`_start()` is `suspend` (uses `delay()` while waiting for `KitManager`). `_stop()` is a plain `fun`.

`ZanoCore.start()` and `ZanoCore.stop()` are also plain (non-suspend) functions. **This is intentional.** If they used `withContext(Dispatchers.IO)`, the lifecycleScope coroutine would suspend mid-execution, freeing the single thread to run `_stop()`. That would allow `_stop()` to call `KitManager.removeRunning()` while `doStart()` was still executing on a Dispatchers.IO thread — letting a second kit enter `doStart()` concurrently for the same wallet file. By keeping `start()`/`stop()` non-suspending, `doStart()` holds the lifecycleScope thread for its entire duration, and `_stop()` is guaranteed to run only after `_start()` fully completes.

### BIP39 Timestamp Mismatch Recovery

On BIP39 wallet open, `ZanoCore` compares the wallet's `creationTimestamp` against the value stored in the Room DB. If they differ, the wallet directory and DB are wiped and `start()` retries once. This handles the case where a wallet was previously synced from a different restore height. The exception type is `RestoreHeightDontMatchException`; `ZanoKit.start()` catches it, deletes `core.walletDirPath()`, calls `storage.clearAll()`, then calls `core.start()` again.

### Wallet File Layout on Device

```
filesDir/ZanoKit/{walletId}/network_{0|1}/
├── zano_core/
│   ├── wallets/
│   │   └── wallet      ← BIP39 wallet file (restore_from_derivations prepends wallets/)
│   └── wallet          ← Legacy wallet file
└── storage             ← Room database
```

---

## Zano Facts

| | |
|-|-|
| Zano source version | 2.2.3.601 (`9adfb6b0` on `release_compact`, untagged; HF7 + rollback to 3,833,000 + compact sync) + `patches/0001`, `0002`, `0004`, `0005`, `0006`, `0007`; built with `patches/0003` |
| Native asset ID | `d6329b5b1f7c0805b5c345f4957554002a2f557845f64d7645dae0e051a6498a` |
| Decimal places | 12 |
| Block time | ~60 seconds |
| Legacy seed | 25 words (Electrum-style) |
| BIP39 seed | 12 or 24 words + optional passphrase |
| Wallet handle | `wallet_id: Long` returned by open/restore response |
| Sync model | Polling-based, 5s interval (no push) |
| Multi-asset | Yes — each asset has independent balance and transaction records |
| Restore height | Unix timestamp |

---

## Demo App

```
app/src/main/java/io/horizontalsystems/zanokit/sample/
├── MainActivity.kt           bottom nav (3 tabs)
├── MainViewModel.kt          AndroidViewModel, creates ZanoKit, exposes StateFlows
├── WalletConfig.kt           hardcoded seed + daemon address — replace before running
└── ui/
    ├── BalanceScreen.kt      SyncState card + per-asset balance list
    ├── TransactionsScreen.kt transaction list with IN/OUT/SELF badges
    └── SendScreen.kt         address/amount/memo form, result feedback
```

`WalletConfig.DAEMON_ADDRESS = "https://zano.unstoppable.money:443"` — public Zano mainnet node.
