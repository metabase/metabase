import { version as reactVersion, useEffect } from "react";

// Raise this when the SDK bundle starts to need a newer React. Mantine 9 uses
// useEffectEvent and Activity, which React 19.2 added.
const MINIMUM_SUPPORTED_REACT_VERSION = { major: 19, minor: 2 };
const MINIMUM_SUPPORTED_REACT_VERSION_LABEL = `${MINIMUM_SUPPORTED_REACT_VERSION.major}.${MINIMUM_SUPPORTED_REACT_VERSION.minor}`;

type ReactVersion = {
  major: number;
  minor: number;
  patch: number;
  isPrerelease: boolean;
};

function parseReactVersion(version: string | undefined): ReactVersion | null {
  const match = version?.match(/^(\d+)\.(\d+)\.(\d+)(-)?/);

  if (!match) {
    return null;
  }

  const [, major, minor, patch, prereleaseSeparator] = match;

  return {
    major: parseInt(major, 10),
    minor: parseInt(minor, 10),
    patch: parseInt(patch, 10),
    isPrerelease: prereleaseSeparator !== undefined,
  };
}

function isAtLeastMinimumVersion({
  major,
  minor,
  patch,
  isPrerelease,
}: ReactVersion): boolean {
  const minimum = MINIMUM_SUPPORTED_REACT_VERSION;

  if (major !== minimum.major) {
    return major > minimum.major;
  }

  if (minor !== minimum.minor) {
    return minor > minimum.minor;
  }

  // Prereleases of x.y.0, like the 19.2 canary that Next.js 15 bundles, come
  // before the release and can lack what it added.
  return patch > 0 || !isPrerelease;
}

// An unknown version is treated as supported: rendering is better than
// blocking on a detection gap.
export function isHostReactVersionSupported(): boolean {
  const version = parseReactVersion(reactVersion);

  return version === null || isAtLeastMinimumVersion(version);
}

// The Next.js App Router bundles its own React canary (19.2.0-canary in
// Next.js 15, 18.3.0-canary in Next.js 14), so upgrading React alone does not help.
const NEXT_JS_APP_ROUTER_HINT =
  " If it uses the Next.js App Router, upgrade to Next.js 16, because earlier versions bundle their own React canary.";

export function getUnsupportedReactVersionMessage(): string {
  const isPrerelease = parseReactVersion(reactVersion)?.isPrerelease ?? false;
  const nextJsHint = isPrerelease ? NEXT_JS_APP_ROUTER_HINT : "";

  // eslint-disable-next-line metabase/no-literal-metabase-strings -- only shown on an unsupported host React version
  return `The Metabase modular embedding SDK requires React ${MINIMUM_SUPPORTED_REACT_VERSION_LABEL} or later, but this application is running React ${reactVersion}. Upgrade your application to React ${MINIMUM_SUPPORTED_REACT_VERSION_LABEL} or later to display embedded content.${nextJsHint}`;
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
