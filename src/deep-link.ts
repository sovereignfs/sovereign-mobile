/**
 * Pure helper for resolving a `sovereign://` deep link against the stored
 * instance list — mirrors sovereign-desktop's `src/deep-link.ts` exactly
 * (same scheme, same host-matching contract, same return shape), no Tauri
 * equivalent here since there is none on this platform.
 *
 * Native code never resolves a deep link itself; both platforms only ever
 * force the WebView back to the local bundled page with the raw URL
 * attached as `?deeplink=`, on cold launch and while already running — see
 * AppDelegate.swift's `application(_:open:options:)` and
 * MainActivity.java's `handleDeepLinkIntent`. Matching against stored
 * instances only makes sense here in TypeScript, where the store already
 * lives (mirrors why sovereign-desktop's Rust side does the same handoff).
 */
import type { InstanceEntry } from './store';

/** The deep link's target instance is already stored — navigate straight to it. */
export interface KnownDeepLink {
  origin: string;
  path: string;
}

/** The deep link's target instance isn't stored yet — prompt to add it first. */
export interface UnknownDeepLink {
  unknownHost: string;
  path: string;
}

const SCHEME = 'sovereign://';

/**
 * Parse a `sovereign://<instance-host>/<path>` URL and match its host
 * against the stored instances by hostname (ignoring any port on the deep
 * link itself — the stored instance's own origin, port included, is what's
 * actually navigated to). Returns `null` for anything that isn't a
 * well-formed `sovereign://` URL with a host, rather than throwing.
 *
 * **Deliberately does not use `new URL(rawUrl)` to read the deep link's own
 * host/path.** Confirmed empirically on a real Android device/emulator
 * (Chromium WebView 113): for a non-special scheme like `sovereign:`, this
 * engine does not populate `.hostname` at all — `new
 * URL('sovereign://host/path').hostname` is `''`, with the entire
 * `//host/path` folded into `.pathname` instead. WebKit (iOS) parses the
 * exact same string correctly. This is a genuine engine-level interop gap
 * in non-special-scheme authority parsing, not a mistake in the input — so
 * this parses the scheme/host/path directly from the string instead of
 * trusting the URL parser's authority recognition for anything but the
 * *stored* instance URLs below, which are ordinary `https://` URLs and
 * parse identically everywhere.
 */
export function resolveDeepLink(
  rawUrl: string,
  instances: InstanceEntry[],
): KnownDeepLink | UnknownDeepLink | null {
  if (rawUrl.slice(0, SCHEME.length).toLowerCase() !== SCHEME) return null;

  const rest = rawUrl.slice(SCHEME.length);
  const slashIndex = rest.indexOf('/');
  const host = (slashIndex === -1 ? rest : rest.slice(0, slashIndex)).toLowerCase();
  if (host === '') return null;

  const path = slashIndex === -1 ? '/' : rest.slice(slashIndex);
  const match = instances.find((instance) => new URL(instance.url).hostname === host);

  return match ? { origin: match.url, path } : { unknownHost: host, path };
}
