import { version as reactVersion, useEffect } from "react";

// Raise these when the SDK bundle starts to need a newer React. Mantine 9 uses
// useEffectEvent and Activity, which React 19.2 added.
const MINIMUM_SUPPORTED_REACT_MAJOR_VERSION = 19;
const MINIMUM_SUPPORTED_REACT_VERSION = "19.2";

export function getHostReactMajorVersion(): number | null {
  const majorVersion = parseInt(reactVersion, 10);

  // Should be very rare: only when the host's `react` module has no usable `version`.
  return Number.isNaN(majorVersion) ? null : majorVersion;
}

// An unknown version is treated as supported: rendering is better than
// blocking on a detection gap.
export function isHostReactVersionSupported(): boolean {
  const majorVersion = getHostReactMajorVersion();

  return (
    majorVersion === null ||
    (majorVersion >= MINIMUM_SUPPORTED_REACT_MAJOR_VERSION &&
      !isDeprecatedReactVersion(getHostReactVersion()))
  );
}

export function getHostReactVersion(): string {
  return reactVersion ?? "unknown";
}

// 19.2.0 prereleases, like the canary Next 15 bundles, lack what Mantine 9 needs.
export function isDeprecatedReactVersion(version: string): boolean {
  return /^(18\.|19\.([01]\.|2\.0-))/.test(version);
}

export function getUnsupportedReactVersionMessage(): string {
  const version = getHostReactVersion();
  const nextHint = version.includes("-")
    ? " If it uses the Next.js App Router, upgrade to Next.js 16, because earlier versions bundle their own React canary."
    : "";
  // eslint-disable-next-line metabase/no-literal-metabase-strings -- only shown on an unsupported host React version
  return `The Metabase modular embedding SDK requires React ${MINIMUM_SUPPORTED_REACT_VERSION} or later, but this application is running React ${version}. Upgrade your application to React ${MINIMUM_SUPPORTED_REACT_VERSION} or later to display embedded content.${nextHint}`;
}

let hasLoggedUnsupportedReactVersion = false;

// Every unsupported React check calls this, so the console gets one message
// per page even when nothing renders the error component.
export function logUnsupportedReactVersionOnce() {
  if (hasLoggedUnsupportedReactVersion) {
    return;
  }

  console.error(getUnsupportedReactVersionMessage());
  hasLoggedUnsupportedReactVersion = true;
}

// Stands in for the SDK hooks the package calls outside ComponentProvider,
// where there is no error box to show.
export function useLogUnsupportedReactVersion() {
  useEffect(() => {
    logUnsupportedReactVersionOnce();
  }, []);
}
