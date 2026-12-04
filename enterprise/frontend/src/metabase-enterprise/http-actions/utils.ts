import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

import { isValidIconName } from "metabase/ui";
import * as Errors from "metabase/utils/errors";
import type {
  ActionProvider,
  HttpActionBody,
  HttpActionFailureCondition,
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
// a run of backslashes right before a pair, read as `escape-pass` in metabase-enterprise.http-request.render reads it
const ESCAPED_PAIR = /(\\+)(\{\{|\}\}|\[\[|\]\])/g;
// a private-use character, as the backend puts in place of an escaped pair, which no placeholder or block holds
const ESCAPED_PAIR_TEXT = "\uE000";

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
 * The names the `{{params.*}}`, `{{secrets.*}}` and `{{env.*}}` placeholders of `templates` use, each once, in order.
 * An escaped placeholder, as `\{{params.x}}`, is text, so it uses none.
 */
export function getPlaceholderNames(
  templates: readonly string[],
): PlaceholderNames {
  return getUnescapedPlaceholderNames(templates.map(hideEscapedPairs));
}

/**
 * [[getPlaceholderNames]] without the placeholders inside `[[...]]` blocks, which the request leaves out when a value
 * is missing.
 */
export function getPlaceholderNamesOutsideOptionalBlocks(
  templates: readonly string[],
): PlaceholderNames {
  return getUnescapedPlaceholderNames(
    templates.map((template) =>
      hideEscapedPairs(template).replace(OPTIONAL_BLOCK, ""),
    ),
  );
}

/** Whether a placeholder of `templates` names the request, as `{{request.id}}` does; an escaped one is text. */
export function hasRequestPlaceholder(templates: readonly string[]): boolean {
  return getPlaceholders(templates.map(hideEscapedPairs)).some(
    ({ namespace }) => namespace === "request",
  );
}

/** The placeholders of `templates`, whose escaped pairs [[hideEscapedPairs]] has already hidden. */
function getPlaceholders(templates: readonly string[]) {
  return templates.flatMap((template) =>
    Array.from(template.matchAll(PLACEHOLDER), ([, namespace, name]) => ({
      namespace,
      name,
    })),
  );
}

/** [[getPlaceholderNames]] of `templates` whose escaped pairs [[hideEscapedPairs]] has already hidden. */
function getUnescapedPlaceholderNames(
  templates: readonly string[],
): PlaceholderNames {
  const placeholders = getPlaceholders(templates);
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

const GRAPHQL_WRITE_KEYWORDS = ["mutation", "subscription"];
const GRAPHQL_NAME_CHAR = /[_0-9A-Za-z]/;
const GRAPHQL_BLOCK_QUOTE = '"""';
const GRAPHQL_ESCAPED_BLOCK_QUOTE = '\\"""';

type GraphqlScanState = "code" | "comment" | "string" | "block";

/**
 * Whether the GraphQL document `query` holds a write: a name `mutation` or `subscription` outside every brace. It skips
 * `#` comments and strings, `"..."` with its `\` escapes and `"""..."""`. A field such as `mutationLog` is inside braces,
 * so the only false positive is a definition, variable or type named exactly `mutation` or `subscription`. A copy of
 * `graphql-writes?` in metabase.http-request.render, tested on the same table of cases.
 */
export function graphqlWrites(query: string): boolean {
  let index = 0;
  let depth = 0;
  let state: GraphqlScanState = "code";
  while (index < query.length) {
    const char = query[index];
    if (state === "comment") {
      state = char === "\n" || char === "\r" ? "code" : "comment";
      index += 1;
    } else if (state === "string") {
      if (char === "\\") {
        index += 2;
      } else {
        state = char === '"' ? "code" : "string";
        index += 1;
      }
    } else if (state === "block") {
      if (query.startsWith(GRAPHQL_ESCAPED_BLOCK_QUOTE, index)) {
        index += GRAPHQL_ESCAPED_BLOCK_QUOTE.length;
      } else if (query.startsWith(GRAPHQL_BLOCK_QUOTE, index)) {
        state = "code";
        index += GRAPHQL_BLOCK_QUOTE.length;
      } else {
        index += 1;
      }
    } else if (char === "#") {
      state = "comment";
      index += 1;
    } else if (query.startsWith(GRAPHQL_BLOCK_QUOTE, index)) {
      state = "block";
      index += GRAPHQL_BLOCK_QUOTE.length;
    } else if (char === '"') {
      state = "string";
      index += 1;
    } else if (GRAPHQL_NAME_CHAR.test(char)) {
      const end = getGraphqlNameEnd(query, index);
      const name = query.slice(index, end);
      if (depth <= 0 && GRAPHQL_WRITE_KEYWORDS.includes(name)) {
        return true;
      }
      index = end;
    } else {
      if (char === "{") {
        depth += 1;
      } else if (char === "}") {
        depth -= 1;
      }
      index += 1;
    }
  }
  return false;
}

function getGraphqlNameEnd(query: string, start: number): number {
  let end = start + 1;
  while (end < query.length && GRAPHQL_NAME_CHAR.test(query[end])) {
    end += 1;
  }
  return end;
}

/** The `failure_when` of an action with a `graphql` body that sets none. */
export const GRAPHQL_DEFAULT_FAILURE_WHEN: readonly HttpActionFailureCondition[] =
  [{ path: "errors" }];

/** The `error_message` of an action with a `graphql` body that sets none. */
export const GRAPHQL_DEFAULT_ERROR_MESSAGE = "errors[0].message";

/**
 * The conditions that fail a success status of an action whose body has `bodyType` and whose response has
 * `failureWhen`: its own, or the GraphQL default, as `effective-response` in metabase-enterprise.http-request.response says.
 */
export function getEffectiveFailureWhen(
  bodyType: HttpActionBody["type"] | undefined,
  failureWhen: readonly HttpActionFailureCondition[] | undefined,
): readonly HttpActionFailureCondition[] {
  if (failureWhen !== undefined) {
    return failureWhen;
  }
  return bodyType === "graphql" ? GRAPHQL_DEFAULT_FAILURE_WHEN : [];
}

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
