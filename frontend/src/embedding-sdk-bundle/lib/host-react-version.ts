import { version as reactVersion } from "react";

export function getHostReactVersion(): string {
  return reactVersion ?? "unknown";
}

// 19.2.0 prereleases, like the canary Next 15 bundles, lack what Mantine 9 needs.
export function isDeprecatedReactVersion(version: string): boolean {
  return /^(18\.|19\.([01]\.|2\.0-))/.test(version);
}
