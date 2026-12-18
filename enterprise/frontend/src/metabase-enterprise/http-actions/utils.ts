import { match } from "ts-pattern";
import _ from "underscore";

import type {
  HttpActionRequest,
  HttpService,
  IconName,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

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

const PLACEHOLDER = /\{\{\s*([A-Za-z]+)\.([A-Za-z0-9_]+)\s*\}\}/g;

type PlaceholderNames = {
  params: string[];
  secrets: string[];
  variables: string[];
};

/**
 * The names the `{{params.*}}`, `{{secrets.*}}` and `{{variables.*}}` placeholders of `templates` use, each once, in
 * order.
 */
export function scanPlaceholders(
  templates: readonly string[],
): PlaceholderNames {
  const placeholders = templates.flatMap((template) =>
    Array.from(template.matchAll(PLACEHOLDER), ([, namespace, name]) => ({
      namespace,
      name,
    })),
  );
  const namesIn = (namespace: string) =>
    _.uniq(
      placeholders
        .filter((placeholder) => placeholder.namespace === namespace)
        .map((placeholder) => placeholder.name),
    );

  return {
    params: namesIn("params"),
    secrets: namesIn("secrets"),
    variables: namesIn("variables"),
  };
}

/** The templates of `request` that can hold placeholders: its path, query and header values, and its body. */
export function getRequestTemplates({
  path = "",
  query = {},
  headers = {},
  body = { type: "none" },
}: HttpActionRequest): string[] {
  const bodyTemplates = match(body)
    .with({ type: "json" }, ({ content }) => getJsonStrings(content))
    .with({ type: "form" }, ({ content }) => Object.values(content))
    .with({ type: "text" }, ({ content }) => [content])
    .with({ type: "none" }, () => [])
    .exhaustive();
  return [
    path,
    ...Object.values(query),
    ...Object.values(headers),
    ...bodyTemplates,
  ];
}

/** The strings of a JSON value, which the server fills in, and not its keys, which it doesn't. */
function getJsonStrings(content: unknown): string[] {
  if (typeof content === "string") {
    return [content];
  }
  if (Array.isArray(content)) {
    return content.flatMap(getJsonStrings);
  }
  return isObject(content)
    ? Object.values(content).flatMap(getJsonStrings)
    : [];
}
