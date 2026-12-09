import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

import * as Errors from "metabase/utils/errors";
import type {
  HttpActionDefinition,
  HttpActionFailureCondition,
  HttpActionListItemType,
  HttpActionParameter,
  HttpActionRequest,
  HttpParameterListValue,
  HttpService,
  IconName,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

export const DEFAULT_TIMEOUT_MS = 10000;
export const MAX_CACHE_TTL_SECONDS = 3600;

// the widths of inputs that hold a short value, the same on every page that has one
export const SHORT_INPUT_WIDTH = "24rem";
export const NUMBER_INPUT_WIDTH = "12rem";

const URL_SCHEME = /^[a-z][a-z\d+.-]*:\/\//i;

/** `url` without its scheme: `slack.com/api` for `https://slack.com/api`. */
export function getUrlWithoutScheme(url: string): string {
  return url.replace(URL_SCHEME, "");
}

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

const IDENTIFIER = /^[A-Za-z][A-Za-z0-9_]*$/;
const PLACEHOLDER = /\{\{\s*([A-Za-z]+)\.([A-Za-z0-9_]+)\s*\}\}/g;
const OPTIONAL_BLOCK = /\[\[[\s\S]*?\]\]/g;
// a run of backslashes right before a pair, read as `escape-pass` in metabase-enterprise.http-request.render reads it
const ESCAPED_PAIR = /(\\+)(\{\{|\}\}|\[\[|\]\])/g;
// a private-use character, as the backend puts in place of an escaped pair, which no placeholder or block holds
const ESCAPED_PAIR_TEXT = "\uE000";

/** A name of an HTTP action, a secret or a variable: a letter, then letters, digits and underscores. */
export const getHttpRequestNameSchema = () =>
  Yup.string()
    .required(Errors.required)
    .test(
      "is-identifier",
      () =>
        t`A name starts with a letter and holds only letters, digits and underscores.`,
      (value) => value === undefined || IDENTIFIER.test(value),
    );

/** The origins in `text`, one per line, trimmed, without blank lines. */
export function parseOrigins(text: string): string[] {
  return text
    .split("\n")
    .map((origin) => origin.trim())
    .filter((origin) => origin !== "");
}

type PlaceholderNames = {
  params: string[];
  secrets: string[];
  variables: string[];
};

/**
 * `template` as the backend's `escape-pass` reads it, with each pair that a backslash makes text, as in `\{{`, replaced
 * by a character that is neither a pair nor part of one. In a run of backslashes right before `{{`, `}}`, `[[` or `]]`,
 * each two are one backslash, and an odd one left makes the pair text. It reads a template once: a second pass would
 * read the backslashes it leaves as another run.
 */
function hideEscapedPairs(template: string): string {
  return template.replace(
    ESCAPED_PAIR,
    (_text, run: string, pair: string) =>
      run.slice(0, Math.floor(run.length / 2)) +
      (run.length % 2 === 1 ? ESCAPED_PAIR_TEXT : pair),
  );
}

/**
 * The names the `{{params.*}}`, `{{secrets.*}}` and `{{variables.*}}` placeholders of `templates` use, each once, in
 * order. An escaped placeholder, as `\{{params.x}}`, is text, so it uses none. `outsideOptionalBlocks` leaves out those
 * inside `[[...]]` blocks, which the request leaves out when a value is missing.
 */
export function scanPlaceholders(
  templates: readonly string[],
  { outsideOptionalBlocks = false } = {},
): PlaceholderNames {
  const placeholders = templates.flatMap((template) => {
    const text = hideEscapedPairs(template);
    const scanned = outsideOptionalBlocks
      ? text.replace(OPTIONAL_BLOCK, "")
      : text;
    return Array.from(scanned.matchAll(PLACEHOLDER), ([, namespace, name]) => ({
      namespace,
      name,
    }));
  });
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

/**
 * The templates of `request` that can hold placeholders: its path, query and header values, and its body, which for a
 * GraphQL body is its variables, as its query is sent as written.
 */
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
    .with({ type: "graphql" }, ({ variables }) => getJsonStrings(variables))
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

export type ParameterItem = {
  parameter: HttpActionParameter;
  /** Whether a `{{params.x}}` placeholder uses the parameter. */
  isUsed: boolean;
};

/**
 * The parameters of `definition`, then a string one for each `{{params.x}}` placeholder that names none of them,
 * required unless only `[[...]]` blocks use it.
 */
export function getParameterItems({
  parameters = [],
  request,
}: HttpActionDefinition): ParameterItem[] {
  const templates = getRequestTemplates(request);
  const usedSlugs = scanPlaceholders(templates).params;
  const requiredSlugs = scanPlaceholders(templates, {
    outsideOptionalBlocks: true,
  }).params;
  const addedParameters = usedSlugs
    .filter((slug) => parameters.every((parameter) => parameter.slug !== slug))
    .map(
      (slug): HttpActionParameter =>
        requiredSlugs.includes(slug)
          ? { slug, type: "string", required: true }
          : { slug, type: "string" },
    );
  return [...parameters, ...addedParameters].map((parameter) => ({
    parameter,
    isUsed: usedSlugs.includes(parameter.slug),
  }));
}

export type HttpParameterType = HttpActionParameter["type"];

/** A value as its input reports it: a number item of a list that isn't one stays as its text, so it can be shown. */
export type HttpParameterValue =
  | string
  | number
  | boolean
  | HttpParameterListValue;

/** The fields a parameter of some type can have, each optional. */
type HttpParameterOptionalFields = {
  name?: string;
  description?: string | null;
  required?: boolean;
  hidden?: boolean;
  default?: HttpParameterValue;
  min?: number;
  max?: number;
  max_length?: number;
  values?: string[];
  min_items?: number;
  max_items?: number;
};

/** The limits of a list's items, each optional. */
type HttpParameterListItemFields = Pick<
  HttpParameterOptionalFields,
  "max_length" | "min" | "max" | "values"
>;

/** Every field a parameter of any type can have. */
export type HttpActionParameterFields = HttpParameterOptionalFields & {
  slug: string;
  type: HttpParameterType;
  /** A list's items. */
  items?: HttpParameterListItemFields & { type?: HttpActionListItemType };
};

/** The `failure_when` of an action with a `graphql` body that sets none. */
export const GRAPHQL_DEFAULT_FAILURE_WHEN: readonly HttpActionFailureCondition[] =
  [{ path: "errors" }];

/** The `error_message` of an action with a `graphql` body that sets none. */
export const GRAPHQL_DEFAULT_ERROR_MESSAGE = "errors[0].message";

/** `condition` in words: `ok equals false`. */
export function getFailureConditionLabel(
  condition: HttpActionFailureCondition,
): string {
  const { path } = condition;
  if ("absent" in condition) {
    return t`${path} is missing or null`;
  }
  if ("equals" in condition) {
    const value = JSON.stringify(condition.equals);
    return t`${path} equals ${value}`;
  }
  return t`${path} has a value`;
}

/**
 * Whether `value` is a value of a parameter, or of a list item, of `type`. NaN, a number input's text that isn't a
 * number yet, isn't one. An enum's values and a list's items are the server's to check.
 */
export function isValueOfType(
  value: unknown,
  type: HttpParameterType,
): boolean {
  return match(type)
    .with("string", "date", "datetime", "enum", () => typeof value === "string")
    .with("integer", () => Number.isInteger(value))
    .with("number", () => Number.isFinite(value))
    .with("boolean", () => typeof value === "boolean")
    .with("list", () => Array.isArray(value))
    .exhaustive();
}
