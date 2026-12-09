# TVLink

Kotlin Multiplatform LAN client for YunOS TVs/boxes, based on reverse-engineering `com.yunos.tvhelper` v5.2.2. See [Product scope](README.md#范围与许可).

## Repository map

Five Gradle modules only (see [settings.gradle.kts](settings.gradle.kts)):

- `clients/android/` — `:androidApp` (Android host: `MainActivity`, `TvLinkHost`, platform services)
- `core/protocol/` — `:protocol` (IDC/IB wire codecs and blocking transports)
- `core/connection/` — `:connection` (DeviceLink: discovery, selection, channel lifetime)
- `core/application/` — `:application` (AppControl serial turn, snapshot, and the remote/cast/screenshot/apps/history/ASR/sysprop owners)
- `acceptance/` — `:acceptance` (scripted platform doubles + loopback TV, product-level acceptance via `createApp`/`TvLinkApp` only)

The KMP modules are single-Android-target: pure contracts in `commonMain`, platform implementations in `androidMain`, local tests in `androidHostTest` (task `:module:testAndroidHostTest`; the host uses `:androidApp:testDebugUnitTest`).

## Key references

- **Product behavior** → [normal entry points](README.md#当前产品基准). Verify behavior in the owning implementation.
- **Module changes** → [architecture index](docs/architecture.md#职责与阅读入口). Start with the owning contract, source entry point, and its check. For cross-module changes, identify the affected consumers and contracts.
- **Protocol changes** → [RE index](docs/re/README.md) for wire facts and evidence.
- **Development & checks** → [local checks, fixtures, and workflow](docs/development.md).

## Current implementation constraints

Keep one implementation behind each seam. Introduce forwarding layers or generic socket bases only for real independent variants. Use `expect`/`actual` for platform differences.

For blocking transport, use the reader/writer model and preserve the FIFO, handshake, and keepalive rules in [ADR 0001](docs/adr/0001-io-threading-model.md). Run socket work off the Android main thread.

Preserve connection serialization, source/generation guards, and callback installation order. For shutdown or handoff, use the [lifecycle contract](docs/architecture/lifecycle.md).

## Working changes

Read the complete functions and tests on the affected path. When authorized subagents edit a Gradle module, wait for all editors before running that module's Gradle tasks.

If a change needs another module's internal state, a bypass, or a coordinator, reopen the contract and state the affected consumers, migration, and runnable checks.

Review the task, relevant contracts, actual diff, execution evidence, and open issues in a fresh context before concluding.
