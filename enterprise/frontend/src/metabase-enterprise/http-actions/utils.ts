import type { HttpService, IconName } from "metabase-types/api";

export const DEFAULT_TIMEOUT_MS = 10000;

export function toIndentedJson(value: unknown): string {
  return JSON.stringify(value, null, 2);
}

/**
 * The tab of `tabs` that the optional `:tab` segment of a page's URL names: Definition without a segment, and undefined
 * for a segment that names none of them.
 */
export function getTabOfSegment<Tab extends string>(
  segment: string | undefined,
  tabs: readonly Tab[],
): Tab | undefined {
  return tabs.find((tab) =>
    segment === undefined
      ? tab === "definition"
      : tab !== "definition" && tab === segment,
  );
}

export const HTTP_ACTION_ICON_NAME = "network" satisfies IconName;

export const HTTP_SERVICE_ICON_NAME = "globe" satisfies IconName;

/** The default that `service` lists for each of its variables that has one, by name. */
export function getVariableDefaults(
  service: HttpService,
): ReadonlyMap<string, string> {
  return new Map(
    (service.variables ?? []).flatMap(
      ({ name, default: value }): [string, string][] =>
        value !== undefined ? [[name, value]] : [],
    ),
  );
}
