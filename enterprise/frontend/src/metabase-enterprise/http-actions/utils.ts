import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

import * as Errors from "metabase/utils/errors";
import type {
  HttpActionDefinition,
  HttpActionParameter,
  HttpActionRequest,
  HttpService,
  IconName,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

export const DEFAULT_TIMEOUT_MS = 10000;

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
 * The names the `{{params.*}}`, `{{secrets.*}}` and `{{variables.*}}` placeholders of `templates` use, each once, in
 * order. `outsideOptionalBlocks` leaves out those inside `[[...]]` blocks, which the request leaves out when a value is
 * missing.
 */
export function scanPlaceholders(
  templates: readonly string[],
  { outsideOptionalBlocks = false } = {},
): PlaceholderNames {
  const placeholders = templates.flatMap((template) => {
    const scanned = outsideOptionalBlocks
      ? template.replace(OPTIONAL_BLOCK, "")
      : template;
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

export type HttpParameterValue = string | number | boolean;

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
};

/** Every field a parameter of any type can have. */
export type HttpActionParameterFields = HttpParameterOptionalFields & {
  slug: string;
  type: HttpParameterType;
};

/** Whether `value` is a value of a parameter of `type`. NaN, a number input's text that isn't a number yet, isn't one. */
export function isValueOfType(
  value: unknown,
  type: HttpParameterType,
): boolean {
  return match(type)
    .with("string", "date", "datetime", "enum", () => typeof value === "string")
    .with("integer", () => Number.isInteger(value))
    .with("number", () => Number.isFinite(value))
    .with("boolean", () => typeof value === "boolean")
    .exhaustive();
}
