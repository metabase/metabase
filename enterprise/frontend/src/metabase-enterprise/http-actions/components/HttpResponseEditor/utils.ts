import type { ActionTestResult } from "metabase-types/api";

const OVERRIDDEN_DIRECTIVE =
  /^(?:no-store|private)\s*(?:=|$)|^max-age\s*=\s*"?(?<seconds>\d+)"?$/i;

/**
 * The directive of the `Cache-Control` header of `run`'s response that a result cache of `ttlSeconds` overrides, as it's
 * written: `no-store`, `private`, or a `max-age` below the seconds. Undefined when the header has none.
 */
export function getOverriddenCacheDirective(
  run: ActionTestResult | undefined,
  ttlSeconds: number,
): string | undefined {
  return Object.entries(run?.response?.headers ?? {})
    .filter(([name]) => name.toLowerCase() === "cache-control")
    .flatMap(([, value]) => [value].flat())
    .flatMap((value) => (typeof value === "string" ? value.split(",") : []))
    .map((directive) => directive.trim())
    .find((directive) => {
      const match = OVERRIDDEN_DIRECTIVE.exec(directive);
      const seconds = match?.groups?.seconds;
      return (
        match !== null &&
        (seconds === undefined || Number(seconds) < ttlSeconds)
      );
    });
}
