import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

import { isValidIconName } from "metabase/ui";
import * as Errors from "metabase/utils/errors";
import type {
  ActionProvider,
  HttpActionParameter,
  IconName,
} from "metabase-types/api";

// matches the backend's limit on an HTTP action name
export const HTTP_ACTION_NAME_MAX_LENGTH = 254;

// the widths of inputs that hold a short value, the same on every tab of an action's page
export const SHORT_INPUT_WIDTH = "24rem";
export const NUMBER_INPUT_WIDTH = "12rem";

const URL_SCHEME = /^[a-z][a-z\d+.-]*:\/\//i;
// A `[[...]]` block after the host starts its path, query or fragment.
const URL_HOST_END = /[/?#]|\[\[/;

/**
 * The host part of an HTTP action's URL template, without the scheme. Placeholders stay as written, so a host that
 * comes from an env value shows as `{{env.name}}`.
 */
export function getUrlTemplateHost(url: string): string {
  const withoutScheme = getUrlWithoutScheme(url);
  const hostEnd = withoutScheme.search(URL_HOST_END);
  return hostEnd === -1 ? withoutScheme : withoutScheme.slice(0, hostEnd);
}

/** `url` without its scheme: `slack.com/api` for `https://slack.com/api`. */
export function getUrlWithoutScheme(url: string): string {
  return url.replace(URL_SCHEME, "");
}

// the icon set may not have a provider's icon
const PROVIDER_FALLBACK_ICON: IconName = "globe";

export function getProviderIconName(provider: ActionProvider): IconName {
  return isValidIconName(provider.icon)
    ? provider.icon
    : PROVIDER_FALLBACK_ICON;
}

/**
 * The provider and template that `templateRef`, `provider/template`, names among `providers`; undefined when either is
 * unknown.
 */
export function findProviderTemplate(
  providers: ActionProvider[],
  templateRef: string,
) {
  const [providerId, templateId, ...rest] = templateRef.split("/");
  if (rest.length > 0) {
    return undefined;
  }
  const provider = providers.find(({ id }) => id === providerId);
  const template = provider?.templates.find(({ id }) => id === templateId);
  return provider === undefined || template === undefined
    ? undefined
    : { provider, template };
}

/** The `provider/template` reference that [[findProviderTemplate]] reads. */
export function getTemplateRef(providerId: string, templateId: string): string {
  return `${providerId}/${templateId}`;
}

type ParsedJson = { isValid: true; content?: unknown } | { isValid: false };

/** The JSON value of a body's `text`: no content for blank text, and not valid for text that doesn't parse. */
export function parseJsonBody(text: string): ParsedJson {
  if (text.trim() === "") {
    return { isValid: true };
  }
  try {
    const content: unknown = JSON.parse(text);
    return { isValid: true, content };
  } catch {
    return { isValid: false };
  }
}

const IDENTIFIER = /^[A-Za-z][A-Za-z0-9_]*$/;
const PLACEHOLDER = /\{\{\s*([A-Za-z]+)\.([A-Za-z0-9_]+)\s*\}\}/g;
const OPEN_PLACEHOLDER = /\{\{\s*([A-Za-z0-9_.]*)$/;
const OPTIONAL_BLOCK = /\[\[[\s\S]*?\]\]/g;

const USER_FIELDS = ["id", "email", "first_name", "last_name", "groups"];

/** Whether `name` can name an HTTP action, a secret or an env value: a letter, then letters, digits and underscores. */
export function isIdentifier(name: string): boolean {
  return IDENTIFIER.test(name);
}

export const getHttpRequestNameSchema = () =>
  Yup.string()
    .required(Errors.required)
    .test(
      "is-identifier",
      () =>
        t`A name starts with a letter and holds only letters, digits and underscores.`,
      (value) => value === undefined || isIdentifier(value),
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
  env: string[];
};

/**
 * The names the `{{params.*}}`, `{{secrets.*}}` and `{{env.*}}` placeholders of `templates` use, each once, in order.
 * `outsideOptionalBlocks` leaves out those inside `[[...]]` blocks, which the request leaves out when a value is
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
    env: namesIn("env"),
  };
}

/** Every placeholder an HTTP action with `names` can use, without its braces: `params.deal_id`, `request.id`. */
export function getPlaceholderOptions(names: PlaceholderNames): string[] {
  return [
    ...names.params.map((name) => `params.${name}`),
    ...names.env.map((name) => `env.${name}`),
    ...names.secrets.map((name) => `secrets.${name}`),
    ...USER_FIELDS.map((field) => `user.${field}`),
    "request.id",
  ];
}

type PlaceholderSuggestions = {
  /** Where the `{{` of the placeholder being typed starts. */
  from: number;
  options: string[];
};

/**
 * The `options` that complete the placeholder `textBeforeCursor` ends in, or null when it doesn't end in one that's
 * open.
 */
export function getPlaceholderSuggestions(
  textBeforeCursor: string,
  options: readonly string[],
): PlaceholderSuggestions | null {
  const match = OPEN_PLACEHOLDER.exec(textBeforeCursor);
  if (match === null) {
    return null;
  }
  const typed = match[1];
  return {
    from: match.index,
    options: options.filter((option) => option.startsWith(typed)),
  };
}

/** Whether `value` is a value of a parameter of `type`. NaN, a number input's text that isn't a number yet, isn't one. */
export function isValueOfType(
  value: unknown,
  type: HttpActionParameter["type"],
): boolean {
  return match(type)
    .with("string", "date", "datetime", "enum", () => typeof value === "string")
    .with("integer", () => Number.isInteger(value))
    .with("number", () => Number.isFinite(value))
    .with("boolean", () => typeof value === "boolean")
    .exhaustive();
}
