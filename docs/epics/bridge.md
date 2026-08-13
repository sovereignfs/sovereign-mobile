# Epic: Bridge

> This shell's implementation of the shared device capability bridge — the
> mechanism that lets a plugin running inside the WebView call
> `sdk.device.*` and reach real device hardware, without ever importing
> Capacitor or branching on shell internals.

## Status

⏳ In Progress — 20.3 done (adapter + haptics.impact + notifications.native,
per [ADR 0004](../adrs/0004-shared-device-bridge-contract-with-desktop.md)'s
"v1 ships the thin slice" framing, not split across separate tasks as this
doc originally implied); 20.5 done (native push, environment-gated — real
credentials/hardware verification still pending, see that task's own note);
20.6 done (camera.photo); 20.7 done (biometric auth); 20.13 partial (secure
storage — key custody built and build-verified on both platforms, the
SQLCipher database itself not started, see that task's own note); 20.9
still 📋 Planned

## Overview

The bridge **protocol** — capability registry, negotiation, typed results —
is designed once, centrally, in the `sovereign` monorepo per sovereign RFC
0083 (`@sovereignfs/bridge` + `@sovereignfs/sdk/device-client`), and shared
with `sovereign-desktop`. This repo's job is narrower: implement the
Capacitor **transport** of that contract, and — capability by capability —
the native side of each device call. See
[ADR 0004](../adrs/0004-shared-device-bridge-contract-with-desktop.md) for
why the protocol is not designed here.

Two rules carry through every task in this epic, restated from RFC 0083 and
ADR 0004 because violating either breaks the contract for `sovereign-desktop`
too, not just this repo:

1. The shell must expose **only** the narrow bridge object to page JS —
   never raw `window.Capacitor`.
2. The advertised `capabilities` list at handshake must reflect exactly what
   this build actually implements — never aspirational.

## Tasks

#### ✅ 20.3 — Mobile SDK native environment and bridge adapter

> **Rescoped by sovereign RFC 0083.** The environment-detection half is
> covered centrally by sovereign task 3.32 (RFC 0080). What remains here is
> **the Capacitor transport of `@sovereignfs/bridge`** — tracked as leg 4 of
> sovereign workstream 0003.

**Goal:** Implement this shell's side of the shared device bridge transport
so `sdk.device.*` calls made by plugins running in this WebView reach real
Capacitor plugin calls.

**Deliverables:**

- Capacitor transport implementation consuming `@sovereignfs/bridge`.
- Handshake wiring: this shell announces its actual supported capability set
  and versions on load.
- Only the narrow bridge object injected into page JS — never
  `window.Capacitor` directly.
- Tests covering handshake, capability negotiation, and the
  available/denied/dismissed/unavailable result shape.

**Dependencies:** Task 20.1; sovereign RFC 0083 (protocol, owned centrally).

**Review checklist:**

- Plugin code calls `sdk.device.*` without importing Capacitor.
- This shell's handshake capability list matches what the build actually
  implements.
- `window.Capacitor` is not reachable from page JS.
- Unsupported capabilities return the documented typed result, not a thrown
  exception.

**Outcome (2026-08, both platforms verified empirically, not just compiled):**

- **iOS and Android needed genuinely different designs** because Capacitor's
  own bridge isolation posture differs by platform — this wasn't assumed
  going in, it came from reading each platform's actual `@capacitor/ios` /
  `@capacitor/android` 8.4.2 source before writing any native code:
  - **iOS**: `window.Capacitor` is a WebView-level `WKUserScript` with no
    origin scoping (`forMainFrameOnly: true`, no origin filter) — it runs on
    _every_ navigation, including the loaded remote instance, by default.
    Genuine isolation required actively fighting the framework:
    `MainViewController.swift` swaps the `WKUserContentController`'s
    script/handler set at the local↔remote navigation boundary, replacing
    Capacitor's own scripts and `"bridge"` `WKScriptMessageHandler` with the
    narrow `__SOVEREIGN_BRIDGE__` script and a `sovereignBridge` handler
    (`Bridge.swift`), restoring Capacitor's own on the way back.
  - **Android**: the opposite problem. `Bridge.java`'s `loadWebView()`
    already registers both `window.Capacitor` (`WebViewCompat.addDocumentStartJavaScript`)
    and the native `androidBridge` channel (`WebViewCompat.addWebMessageListener`)
    scoped to `bridge.getAllowedOriginRules()` — which, since this app never
    sets `server.url`, contains only the local origin. So `window.Capacitor`
    never reached the remote instance to begin with; nothing to remove.
    `NavigationPolicyWebViewClient.java` only needed to _add_ its own
    `sovereignBridge` registration (`BridgeMessageListener.java`), using the
    same origin-scoped APIs, scoped to the runtime-chosen active instance
    origin instead of the static local one.
- **Empirically verified end-to-end on both platforms** (iOS Simulator,
  Android Emulator via this repo's bundled `.toolchain/`): confirmed
  `window.Capacitor === undefined` on the loaded remote instance, confirmed
  `window.__SOVEREIGN_BRIDGE__.invoke('haptics.impact', ...)` and
  `invoke('notifications.native', ...)` both round-trip to `{status:'ok'}` —
  including the real OS permission prompt firing (accepted, "Allow") —
  and confirmed navigating back to local content restores normal Capacitor
  function (`@capacitor/preferences`-backed instance list still renders).
  **Only the `ok` path was exercised this way.** `denied` (permission
  refused), `dismissed`, and `unavailable` (unknown capability name) are
  each a single, low-risk code path — the same `default: unavailable(...)`
  shape already shipped on `sovereign-desktop`'s Tauri transport — but
  weren't separately clicked through on either platform; a reviewer who
  wants that specific coverage before merge should ask for it explicitly
  rather than assume it's implied by "empirically verified."
- **No automated native tests were added** — this repo has no existing
  XCTest/Espresso harness to extend, and the capability logic lives entirely
  in native code unreachable from the Vitest/jsdom-based TS test suite.
  Verification is the empirical simulator/emulator round-trip above, the
  same precedent `sovereign-desktop`'s Tauri transport (leg 3) set. A real
  gap against this task's "Tests covering..." deliverable as originally
  written, flagged rather than silently claimed as satisfied.
- `getPermission()`/`requestPermission()` (`packages/sdk/src/device-client.ts`
  in the monorepo) already report `'granted'` unconditionally on any
  native-bridge transport, per the fix that shipped with leg 3 — no further
  monorepo change was needed for this leg.

---

#### ✅ 20.5 — Native push notifications (APNs/FCM)

> **Rescoped by sovereign RFC 0087** (this task's goal/deliverables below
> are the pre-RFC-0087 sketch — kept for history, not accurate to what
> shipped). The registration API, encrypted-relay fan-out, and `apps/relay`
> service are the `sovereign` monorepo's own task 4.7, not this task's work.
> What actually shipped here is the client-side half: Capacitor push
> registration for the device token, on-device keypair generation, the iOS
> Notification Service Extension, and the Android background handler.
>
> **Deliberately entirely native — no `sdk.device.*`/`sovereignBridge`
> capability**, unlike every other bridge capability in this file. Two hard
> reasons, not an oversight: (1) this WebView has no isolation between shell
> chrome and plugin JS — anything reachable from
> `window.__SOVEREIGN_BRIDGE__` is reachable by _any_ plugin, and the push
> encryption keypair is exactly the kind of secret RFC 0083 §7 already rules
> must never be plugin-facing; (2) `AGENTS.md`'s device bridge rules require
> a `sovereign` monorepo RFC 0083 registry entry _before_ any new page-JS-
> reachable capability, and this design needs none. The opt-in/out UX is
> simply the OS's own notification permission prompt.
>
> **What's verified, and how:** the actual crypto (ECDH P-256 + HKDF-SHA256
>
> - AES-256-GCM, matching `runtime/src/push-encryption.ts`'s wire format
>   exactly) was verified with real cross-language round-trips on **both**
>   platforms — Node.js encrypting with the real server code, decrypting with
>   the real Swift (`PushCrypto.swift`) and Java (`PushCrypto.java`) code,
>   using only the recipient's own stored private key, the same thing a real
>   device does. This caught two real bugs before they shipped: iOS's
>   `P256.KeyAgreement.PublicKey.rawRepresentation` is CryptoKit's own 64-byte
>   encoding with no `0x04` prefix, not the 65-byte SEC1 point the wire format
>   needs (`.x963Representation` is correct); Java's `Cipher` AES/GCM API
>   expects `ciphertext ‖ tag` (tag last), the opposite byte order from the
>   wire format's `tag ‖ ciphertext`, so Android's decrypt silently produced
>   "Tag mismatch" until the bytes were explicitly reordered. Both platforms'
>   full projects build for real: iOS via `xcodebuild` (Simulator, automatic
>   local signing — including a genuine new Xcode target for the Notification
>   Service Extension, created with the `xcodeproj` Ruby gem rather than
>   hand-edited, not just written and assumed to link); Android via
>   `./gradlew :app:assembleDebug` with no `google-services.json` present,
>   confirming the conditional Firebase plugin application
>   (`android/app/build.gradle`, Capacitor's own scaffolded pattern) correctly
>   gates real project config without breaking the build.
>
> **What's not verified, and can't be without real credentials/hardware:**
> Keychain-group entitlement sharing between the iOS app and its extension
> at runtime (confirmed the entitlements _file content_ is correct, but
> `codesign` strips `keychain-access-groups`/`aps-environment` under
> Simulator-only ad-hoc signing with no Apple Developer Team configured — a
> tooling limit, not a code defect); real APNs/FCM delivery end-to-end
> (needs `sovereignfs`'s actual push credentials, provisioned server-side —
> see sovereign task 4.7's own leg 2); a real Firebase project's
> `google-services.json`. Revocation on sign-out is a known, documented
> gap — see `PushRegistration.swift`/`.java`'s own doc comments — a stale
> token self-heals via the relay's `invalid_token` pruning instead
> (sovereign task 4.7 leg 3, already shipped).

**Goal (pre-RFC-0087 sketch — superseded, see above):** Add native push
notification support so users receive alerts when the app is not open.

**Deliverables (as originally sketched — superseded):**

- Capacitor push notifications integration for APNs and FCM.
- Native push registration/revocation routed through `sdk.device.*` /
  notification SDK.
- Permission strings, privacy declarations, operator configuration docs.
- Tests for token registration, revocation, and permission/error states.

**Dependencies:** Task 20.3; sovereign RFC 0015 (Notification Center),
RFC 0016 (Web Push) — both owned centrally.

**Review checklist:**

- User can opt in to push on iOS and Android.
- Revoking permission or signing out removes or invalidates the device
  token.
- Push payloads do not expose sensitive content beyond documented behavior.
- Missing APNs/FCM configuration degrades to a documented no-op.

---

#### ✅ 20.6 — Native photo picker and camera capture

> **Closed.** `camera.photo(source, pluginId?)` — same additive-registry
> shape RFC 0083 §7 called out for this capability, not a new mechanism.
> Implemented on all three tiers: native (`BridgeCapabilities.cameraPhoto`
> in
> [BridgeCapabilities.java](../android/app/src/main/java/fs/sovereign/mobile/BridgeCapabilities.java)
> and
> [Bridge.swift](../ios/App/App/Bridge.swift)), the shared SDK surface
> (`camera` export, `packages/sdk/src/device-client.ts` in the monorepo),
> and a browser fallback (hidden `<input type="file">`, `capture`
> attribute hints at the device camera). No `@capacitor/camera` dependency
> — matches haptics/notifications.native's precedent of calling native OS
> APIs directly (`PickVisualMedia`/`TakePicture` on Android,
> `PHPickerViewController`/`UIImagePickerController` on iOS) rather than
> pulling in a Capacitor plugin. Unit tests cover the SDK-layer bridge/
> fallback logic (`packages/sdk/src/__tests__/device-client.test.ts`); no
> native XCTest/Espresso harness exists in this repo (same gap 20.3 noted),
> so the native halves were verified empirically on Android
> Emulator/iOS Simulator, not via an example plugin.

**Goal:** Expose native photo selection and camera capture through
`sdk.device.*` without plugins importing Capacitor directly.

**Deliverables:**

- Capacitor camera/photo picker integration.
- SDK device method for capture/select flow.
- Browser fallback using existing Web APIs where available.
- Permission strings and privacy declarations for iOS and Android.
- Example/test plugin flow proving portability across browser and this
  shell.

**Dependencies:** Task 20.3.

**Review checklist:**

- Plugin can request a photo through `sdk.device.*` in this shell.
- iOS and Android permission prompts use accurate copy.
- Browser fallback works or returns a documented unsupported state.
- Returned file/blob metadata is normalized across environments.
- Denied permissions are handled without crashing the plugin.

---

#### ✅ 20.7 — Biometric auth capability

> **Verification is partial — recorded honestly, not glossed over.**
> Verified: the monorepo SDK side (`sdk.device.biometrics.confirm()`) has 5
> unit tests covering success/unavailable/denied/dismissed/consent-grant
> paths, and this repo's iOS build (`xcodebuild` against
> `App.xcodeproj`/scheme `App` for the simulator) succeeds cleanly with
> `Bridge.swift`'s `biometricsConfirm` and `Info.plist`'s
> `NSFaceIDUsageDescription` added. Android is now also build- and
> runtime-verified: after installing JDK 21 (the `capacitor-android`
> module's minimum, unavailable at first pass — Homebrew is broken on this
> machine per [ADR 0007](../adrs/0007-navigation-policy-enforcement.md)'s
> Android section, so the JDK was installed directly from Eclipse Temurin),
> `:app:assembleDebug` succeeds, and the resulting APK installs and launches
> cleanly on the `sovereign_mobile_test` emulator (AVD, `emulator-5554`) —
> no `FATAL`/`AndroidRuntime` crash in logcat, `Displayed
fs.sovereign.mobile/.MainActivity` confirmed, and a screenshot shows the
> WebView correctly rendering a real stored instance's sign-in page. A
> pre-existing deprecation warning (`Context.VIBRATOR_SERVICE` in the
> unrelated `hapticsImpact()` method) was traced via `javap` bytecode
> inspection and confirmed unrelated to this task's `BiometricManager`/
> `BiometricPrompt` code, which introduces no new warnings. **Not verified,
> on either platform:** an actual interactive Face ID / fingerprint prompt
> triggered end-to-end — there is no real caller yet (this is new SDK
> surface; no shipped plugin calls `sdk.device.biometrics.confirm()` yet),
> so there is nothing in the app today that would trigger the prompt to
> click through.

**Goal:** Add Face ID / fingerprint capability through `sdk.device.*` for
high-trust local confirmation flows — **without** replacing Sovereign
server-side auth. See [ADR 0003](../adrs/0003-cookie-in-webview-auth.md):
this capability never grants a session by itself.

**Deliverables:**

- Capacitor biometric auth integration.
- SDK device method for local biometric confirmation.
- Clear distinction, in both code and docs, between local device
  confirmation and platform authentication/session freshness.
- Permission/privacy documentation for iOS and Android.
- Tests or simulator verification for success, failure, unavailable, and
  denied states.

**Dependencies:** Task 20.3; coordinate with auth/session freshness rules
(owned centrally) before using this for sensitive flows.

**Review checklist:**

- Biometric prompt can confirm a local action in this shell.
- Capability never grants server-side auth by itself.
- Devices without biometrics return a documented unsupported state.
- Failed or cancelled biometric prompts are handled predictably.

---

#### ✅ 20.8 — Haptics capability

> **Closed by 20.3.** This task predates RFC 0083 and sketched a richer
> four-style feedback surface (success/warning/error/light). The actual
> shipped contract is `haptics.impact('light' | 'medium' | 'heavy')`,
> matching `sovereign-desktop`'s Tauri transport and the monorepo SDK
> exactly — see [ADR 0004](../adrs/0004-shared-device-bridge-contract-with-desktop.md),
> which folds haptics into v1's thin slice alongside `notifications.native`
> rather than a separate later task. Nothing separate remains here.

**Goal:** Expose lightweight native haptics through `sdk.device.*` for
mobile interaction feedback.

**Deliverables:**

- Capacitor haptics integration.
- SDK device method or environment-routed implementation.
- No-op browser fallback.
- Usage guidance keeping haptics optional and non-essential.

**Dependencies:** Task 20.3.

**Review checklist:**

- This shell can trigger success/warning/error/light feedback.
- Browser and PWA environments no-op without throwing.
- Plugins remain fully usable when haptics are unavailable.
- Reduced-motion/accessibility preferences are respected where exposed.

---

#### 📋 20.9 — Background capability planning

**Goal:** Define whether and how native background location or background
work belongs in Sovereign, before any high-risk background permission is
added to this shell.

**Deliverables:**

- Follow-up RFC or design note for background location and background work
  (owned centrally, coordinated from here).
- Store-review and privacy analysis for iOS and Android.
- Capability gating model for plugins that request background behavior.
- Operator/user consent and revocation model.
- Decision on whether background work is handled by this shell's APIs,
  platform jobs, plugin jobs, or a combination.

**Dependencies:** Task 20.3; sovereign RFC 0046 (Plugin background jobs and
schedules).

**Review checklist:**

- No background permission is added before the design is accepted.
- The design identifies data collection, retention, and revocation
  behavior.
- Store-review risk is documented before implementation.

---

#### 🚧 20.13 — Encrypted secure-storage capability (sovereign RFC 0093 leg 4)

> **Partial — key custody done, the SQLCipher database is not.** Verified:
> both platforms build clean with the new `secureStorage` capability wired
> in (iOS `xcodebuild` against `App.xcodeproj`/scheme `App` for the
> simulator; Android `:app:assembleDebug`, JDK 21). Same honest gap as
> 20.7: **not verified**, on either platform, is an actual interactive
> biometric-or-passcode prompt triggered end-to-end — there is still no
> real caller (no `device-only` plugin exists yet that calls
> `sdk.device.secureStorage.*`), so nothing in the app today would trigger
> the prompt to click through. **Not built at all**, and explicitly out of
> this task's scope as implemented: the `@capacitor-community/sqlite` +
> SQLCipher-encrypted database itself. `secureStorage` as shipped here is a
> Keychain/Keystore-backed key-value store — its one real purpose per RFC
> 0093 §2 is to hold the Device Storage Key (a small 256-bit value), gated
> behind the OS's own biometric-or-passcode prompt. The actual encrypted
> SQLite database `device-only` plugin data would live in is a separate,
> substantial remaining piece — sovereign epic task 8.20 tracks it.
>
> **A pre-existing bug fixed along the way, unrelated to this task's own
> scope:** `biometrics.confirm` (task 20.7) was dispatched in both
> `Bridge.swift`/`BridgeMessageListener.java` but never actually advertised
> in either platform's handshake `capabilities` array — a direct violation
> of this epic's own stated rule ("the advertised list must reflect exactly
> what this build implements"). `supports('biometrics.confirm')` would have
> silently reported `false` even though the native shell already handled
> it. Fixed in the same commit as adding `secureStorage` to that same
> array, since both touch the identical two lines.

**Goal:** durable, encrypted, device-auth-gated key-value storage through
the bridge — the capability sovereign RFC 0093 §2 needs to hold the
`device-only` tier's Device Storage Key, gated by a live biometric-or-
device-passcode prompt rather than a JS-side flag an attacker with the
storage file could bypass.

**Deliverables:**

- `SecureStorage.swift` (iOS) — one `.userPresence`-access-controlled
  Keychain item per `pluginId::key` pair. `.userPresence`, not
  `.biometryCurrentSet`/`.biometryAny` — sovereign RFC 0093 §5 explicitly
  rejects biometric-only gating (locks out a user with a device passcode
  but no enrolled Face ID/Touch ID). Reads prompt; writes do not (Keychain
  item creation itself needs no authentication — only later access to its
  value does).
- `SecureStorage.java` (Android) — one Keystore-resident AES-256-GCM key
  (`setUserAuthenticationRequired(true)` +
  `AUTH_BIOMETRIC_STRONG | AUTH_DEVICE_CREDENTIAL` on API 30+, a positive
  `setUserAuthenticationValidityDurationSeconds` below that — both accept
  the lock-screen credential, never biometric alone), encrypting values
  stored in ordinary `SharedPreferences`. Unlike iOS, both reads _and_
  writes prompt here — a genuine platform difference stated in that file's
  own doc comment, not glossed over: the Keystore enforces its
  authentication window on both cipher directions, where Keychain access
  control gates reads only.
- Both platforms: no `BiometricPrompt.CryptoObject`/direct
  `LAContext`-bound cipher — Android does not allow combining
  `CryptoObject` with a device-credential-allowed prompt at all (an
  undocumented-until-you-hit-it platform restriction), so both
  implementations correlate the prompt and the key's usability window by
  time instead, fixed for now at 5 minutes (matching
  `packages/sdk/src/device-only-storage.ts`'s `DEFAULT_RE_LOCK_POLICY` in
  the `sovereign` monorepo) rather than the user's actual, adjustable
  re-lock preference — wiring that through is a stated follow-up on the
  monorepo side (epic task 1.22's re-lock-enforcement scope), not
  something this task's wire contract carries today.
- `secureStorage` added to both platforms' handshake `capabilities` array,
  alongside the `biometrics.confirm` fix noted above.

**Dependencies:** Task 20.3 (bridge adapter); the monorepo-side permission
and protocol semantics (`device:secureStorage`, `packages/sdk/src/device-client.ts`'s
`secureStorage` surface) — already shipped there, per this epic's own rule
that a new capability is a `sovereign` monorepo change first.

**Review checklist:**

- [x] Both platforms build clean with the new capability wired into
      dispatch and handshake.
- [x] Never biometric-only — both key-generation paths accept the device
      lock-screen credential as well as biometrics, on every supported API
      level.
- [ ] An actual interactive prompt verified end-to-end — blocked on a real
      caller existing; not a regression, matches 20.7's own shipped state.
- [ ] `@capacitor-community/sqlite` + SQLCipher database — not started;
      tracked under sovereign epic task 8.20.

## Beyond the current task list

[Research 0002](../research/0002-device-capability-candidates.md) tracks
capability candidates (geolocation, calendar, NFC among them) that are not
yet scoped into a task above. A candidate graduates into a numbered task
here only once the process in that doc is followed — a real plugin need
identified, the capability added to RFC 0083's registry centrally, and
permission/privacy/consent defined before implementation starts.

## Related docs

- [ADR 0004](../adrs/0004-shared-device-bridge-contract-with-desktop.md)
- [research 0002](../research/0002-device-capability-candidates.md)
