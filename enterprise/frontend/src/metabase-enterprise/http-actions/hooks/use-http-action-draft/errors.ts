import { t } from "ttag";
import _ from "underscore";

import type {
  HttpActionParameter,
  HttpRequestMethod,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import { getListValueError, isIdentifier, parseJsonBody } from "../../utils";

import type {
  HttpActionEditorDraft,
  HttpActionEntry,
  HttpActionErrors,
  HttpFailureConditionDraft,
  HttpRequestDraft,
  HttpResultFieldDraft,
  SubmittedErrors,
} from "./types";
import {
  MAX_CACHE_TTL_SECONDS,
  getHttpActionParameterItems,
  isFailureConditionValueValid,
  parseGraphqlVariables,
  sendsRequestId,
} from "./utils";

const BODY_KEY = "http_action.request.body";
const FAILURE_WHEN_KEY = "http_action.response.failure_when";
const CACHE_KEY = "http_action.response.cache";
const WRITE_METHODS: HttpRequestMethod[] = ["PUT", "PATCH", "DELETE"];

/**
 * What keeps `draft` from being saved before anything is wrong in it: a name, URL or GraphQL query it doesn't have
 * yet. Undefined when it has them.
 */
export function getMissingRequiredMessage(
  draft: HttpActionEditorDraft,
): string | undefined {
  return getMissingNameMessage(draft.name) ?? getMissingRequestMessage(draft);
}

export function getMissingNameMessage(name: string): string | undefined {
  return name.trim() === "" ? t`The action needs a name.` : undefined;
}

/** What keeps `draft` from being sent: a URL or a GraphQL query it doesn't have yet. */
export function getMissingRequestMessage({
  request,
}: HttpActionEditorDraft): string | undefined {
  if (request.url.trim() === "") {
    return t`The request needs a URL.`;
  }
  const isQueryMissing =
    request.bodyType === "graphql" && request.graphqlQuery.trim() === "";
  return isQueryMissing ? t`The GraphQL body needs a query.` : undefined;
}

/**
 * What a save of `draft` would be refused for, or would lose, that the editor can tell without the server, keyed as the
 * server keys its errors. A row that would be lost is keyed by its index in its list: `http_action.request.query[1]`.
 * A name or URL that's missing isn't one: [[getMissingRequiredMessage]] says that.
 */
export function getHttpActionClientErrors(
  draft: HttpActionEditorDraft,
): HttpActionErrors {
  const { request, response } = draft;
  const parameters = getHttpActionParameterItems(draft).map(
    ({ parameter }) => parameter,
  );
  const isForm = request.bodyType === "form";
  return {
    ...getHttpActionNameErrors(draft.name),
    ...getBodyErrors(request),
    ...getEntryErrors(
      "http_action.request.query",
      request.query,
      t`Each query parameter needs its own name.`,
    ),
    ...getEntryErrors(
      "http_action.request.headers",
      request.headers,
      t`Each header needs its own name.`,
    ),
    ...(isForm
      ? getEntryErrors(
          "http_action.request.body",
          request.formBody,
          t`Each form field needs its own name.`,
        )
      : {}),
    ...(Number.isNaN(request.timeoutMs)
      ? { "http_action.request.timeout_ms": t`Enter a number.` }
      : {}),
    ...getParameterErrors(parameters),
    ...getDuplicateNameErrors(
      "http_action.response.result",
      response.result,
      t`Each result field needs its own name.`,
    ),
    ...getUnnamedRowErrors(
      "http_action.response.result",
      response.result,
      hasResultFieldValue,
    ),
    ...getResultFieldErrors(response.result),
    ...getFailureConditionErrors(response.failureWhen ?? []),
    ...getCacheErrors(draft),
  };
}

function getCacheErrors({
  request,
  response,
}: HttpActionEditorDraft): HttpActionErrors {
  if (response.cacheTtlSeconds === undefined) {
    return {};
  }
  const message =
    getCacheTtlMessage(response.cacheTtlSeconds, MAX_CACHE_TTL_SECONDS) ??
    getCacheRefusal(request);
  return message !== undefined ? { [CACHE_KEY]: message } : {};
}

/** Why `ttlSeconds` can't be how long a result is reused, when the most it may be is `maxTtlSeconds`. */
export function getCacheTtlMessage(
  ttlSeconds: number,
  maxTtlSeconds: number,
): string | undefined {
  const isValid =
    Number.isInteger(ttlSeconds) &&
    ttlSeconds >= 1 &&
    ttlSeconds <= maxTtlSeconds;
  return isValid
    ? undefined
    : t`Enter a whole number of seconds from 1 to ${maxTtlSeconds}.`;
}

/**
 * Why the result of `request` can't be cached, as a save would say: it sends an idempotency key, or its method writes.
 * Undefined when it can be, as far as the editor can tell: whether a GraphQL query writes is the server's to say.
 */
export function getCacheRefusal(request: HttpRequestDraft): string | undefined {
  if (sendsRequestId(request)) {
    return t`A request that sends {{request.id}}, an idempotency key, can't cache its result.`;
  }
  return WRITE_METHODS.includes(request.method)
    ? t`A ${request.method} request writes, so it can't cache its result.`
    : undefined;
}

function getBodyErrors(request: HttpRequestDraft): HttpActionErrors {
  if (request.bodyType === "json") {
    return parseJsonBody(request.jsonBody).isValid
      ? {}
      : { [BODY_KEY]: t`The body isn't valid JSON.` };
  }
  if (request.bodyType !== "graphql") {
    return {};
  }
  const variables = parseGraphqlVariables(request.graphqlVariables);
  if (variables.isValid) {
    return {};
  }
  return {
    [`${BODY_KEY}.variables`]: variables.isJson
      ? t`The variables must be a JSON object.`
      : t`The variables aren't valid JSON.`,
  };
}

function getFailureConditionErrors(
  conditions: HttpFailureConditionDraft[],
): HttpActionErrors {
  return Object.fromEntries(
    conditions.flatMap(({ path, kind, value }, index) => {
      const key = `${FAILURE_WHEN_KEY}[${index}]`;
      const pathErrors: [string, string][] =
        path.trim() === ""
          ? [[`${key}.path`, t`Each condition needs a path.`]]
          : [];
      const valueErrors: [string, string][] = isFailureConditionValueValid(
        kind,
        value,
      )
        ? []
        : [[`${key}.equals`, getConditionValueMessage(value)]];
      return [...pathErrors, ...valueErrors];
    }),
  );
}

function getConditionValueMessage(value: string): string {
  const parsed = parseJsonBody(value);
  return parsed.isValid && parsed.content === null
    ? t`A condition can't equal null. Choose is missing or null instead.`
    : t`Enter a JSON value, such as false, 0 or "failed".`;
}

export function getHttpActionNameErrors(name: string): HttpActionErrors {
  return name.trim() === "" || isIdentifier(name)
    ? {}
    : {
        name: t`The name must start with a letter and hold only letters, digits and underscores.`,
      };
}

function getEntryErrors(
  key: string,
  entries: HttpActionEntry[],
  duplicateMessage: string,
): HttpActionErrors {
  return {
    ...getDuplicateNameErrors(key, entries, duplicateMessage),
    ...getUnnamedRowErrors(key, entries, ({ value }) => value !== ""),
  };
}

function getDuplicateNameErrors(
  key: string,
  rows: { name: string }[],
  message: string,
): HttpActionErrors {
  const names = rows
    .map(({ name }) => name.trim())
    .filter((name) => name !== "");
  return _.uniq(names).length < names.length ? { [key]: message } : {};
}

/** A save leaves out a row without a name, so one that has something else would be lost. */
function getUnnamedRowErrors<Row extends { name: string }>(
  key: string,
  rows: Row[],
  hasValue: (row: Row) => boolean,
): HttpActionErrors {
  return Object.fromEntries(
    rows.flatMap((row, index): [string, string][] =>
      row.name.trim() === "" && hasValue(row)
        ? [[`${key}[${index}]`, t`This row needs a name.`]]
        : [],
    ),
  );
}

function hasResultFieldValue({ path, values }: HttpResultFieldDraft) {
  return path.trim() !== "" || values.length > 0;
}

function getParameterErrors(
  parameters: HttpActionParameter[],
): HttpActionErrors {
  return parameters.reduce<HttpActionErrors>(
    (errors, parameter, index) => ({
      ...errors,
      ...getParameterErrorsAt(parameter, `http_action.parameters[${index}]`),
    }),
    {},
  );
}

function getParameterErrorsAt(
  parameter: HttpActionParameter,
  key: string,
): HttpActionErrors {
  const isHiddenWithoutDefault =
    parameter.hidden === true && parameter.default === undefined;
  const isEnumWithoutValues =
    parameter.type === "enum" && parameter.values.length === 0;
  const items = parameter.type === "list" ? parameter.items : undefined;
  const isEnumItemsWithoutValues =
    items?.type === "enum" && items.values.length === 0;
  const listDefaultMessage =
    parameter.type === "list" && parameter.default !== undefined
      ? getListValueError(parameter.items.type, parameter.default)
      : undefined;
  return {
    ...(isHiddenWithoutDefault
      ? { [key]: t`A hidden parameter needs a default.` }
      : {}),
    ...(isEnumWithoutValues
      ? { [`${key}.values`]: t`An enum parameter needs at least one value.` }
      : {}),
    ...(isEnumItemsWithoutValues
      ? { [`${key}.items.values`]: t`Enum items need at least one value.` }
      : {}),
    ...(listDefaultMessage !== undefined
      ? { [`${key}.default`]: listDefaultMessage }
      : {}),
    ...Object.fromEntries(
      getParameterNotNumberFields(parameter, items).map(
        (field): [string, string] => [`${key}.${field}`, t`Enter a number.`],
      ),
    ),
  };
}

/** The keys of `record` whose number input holds text that isn't a number, which puts NaN in the draft. */
export function getNotNumberFields(
  record: Readonly<Record<string, unknown>>,
): string[] {
  return Object.entries(record).flatMap(([field, value]) =>
    typeof value === "number" && Number.isNaN(value) ? [field] : [],
  );
}

/** `getNotNumberFields` of a parameter, and of its list `items` as `items.<field>`. */
export function getParameterNotNumberFields(
  parameter: Readonly<Record<string, unknown>>,
  items: Readonly<Record<string, unknown>> = {},
): string[] {
  return [
    ...getNotNumberFields(parameter),
    ...getNotNumberFields(items).map((field) => `items.${field}`),
  ];
}

function getResultFieldErrors(
  fields: HttpResultFieldDraft[],
): HttpActionErrors {
  return Object.fromEntries(
    fields
      .filter(({ type, values }) => type === "enum" && values.length === 0)
      .map(({ name }): [string, string] => [
        `http_action.response.result.${name.trim()}.values`,
        t`An enum field needs at least one value.`,
      ]),
  );
}

/** The parts of a draft that the errors under each key prefix are about, in the order the editor shows them. */
const ERROR_SECTIONS: [string, (draft: HttpActionEditorDraft) => unknown][] = [
  ["name", ({ name }) => name],
  ["http_action.request.method", ({ request }) => request.method],
  ["http_action.request.url", ({ request }) => request.url],
  ["http_action.request.query", ({ request }) => request.query],
  ["http_action.request.headers", ({ request }) => request.headers],
  [
    "http_action.request.body",
    ({ request }) => [
      request.method,
      request.bodyType,
      request.jsonBody,
      request.formBody,
      request.textBody,
      request.graphqlQuery,
      request.graphqlVariables,
    ],
  ],
  ["http_action.request.timeout_ms", ({ request }) => request.timeoutMs],
  ["http_action.request.sign_identity", ({ request }) => request.signIdentity],
  // which names are declared depends on the placeholders too
  [
    "http_action.parameters",
    ({ parameters, request }) => [parameters, request],
  ],
  ["http_action.secrets", ({ secrets, request }) => [secrets, request]],
  ["http_action.env", ({ env, request }) => [env, request]],
  [
    "http_action.response.success_status",
    ({ response }) => response.successStatus,
  ],
  [
    "http_action.response.error_message",
    ({ response }) => response.errorMessage,
  ],
  ["http_action.response.failure_when", ({ response }) => response.failureWhen],
  ["http_action.response.result", ({ response }) => response.result],
  // whether the request can cache its result depends on the request too
  [CACHE_KEY, ({ response, request }) => [response.cacheTtlSeconds, request]],
];

export function isErrorKeyIn(key: string, prefix: string): boolean {
  return (
    key === prefix ||
    key.startsWith(`${prefix}.`) ||
    key.startsWith(`${prefix}[`)
  );
}

type ErrorMessagesOptions = {
  /** False to leave out those about one of its rows, `prefix[i]`, which the rows show themselves. */
  withRows?: boolean;
};

export function getErrorMessages(
  errors: HttpActionErrors,
  prefix: string,
  { withRows = true }: ErrorMessagesOptions = {},
): string[] {
  return Object.entries(errors).flatMap(([key, message]) => {
    const isShown =
      isErrorKeyIn(key, prefix) && (withRows || !key.startsWith(`${prefix}[`));
    return message !== undefined && isShown ? [message] : [];
  });
}

/** The messages of `errors` that no section of the editor shows. */
export function getUnplacedErrorMessages(errors: HttpActionErrors): string[] {
  return Object.entries(errors).flatMap(([key, message]) =>
    message !== undefined &&
    !ERROR_SECTIONS.some(([prefix]) => isErrorKeyIn(key, prefix))
      ? [message]
      : [],
  );
}

export function getFirstErrorMessage(
  errors: HttpActionErrors,
): string | undefined {
  return Object.values(errors).find((message) => message !== undefined);
}

/** The first message of `errors` that keeps a draft from being tested, as one about its name doesn't. */
export function getTestErrorMessage(
  errors: HttpActionErrors,
): string | undefined {
  return getFirstErrorMessage(
    _.omit(errors, (_message, key) => isErrorKeyIn(key, "name")),
  );
}

/** The errors the server gave for the submitted draft whose part of the draft is still as it was submitted. */
export function getVisibleServerErrors(
  { draft: submittedDraft, errors }: SubmittedErrors<HttpActionEditorDraft>,
  draft: HttpActionEditorDraft,
): HttpActionErrors {
  return Object.fromEntries(
    Object.entries(errors).filter(([key]) => {
      const getSection =
        ERROR_SECTIONS.find(([prefix]) => isErrorKeyIn(key, prefix))?.[1] ??
        _.identity;
      return _.isEqual(getSection(submittedDraft), getSection(draft));
    }),
  );
}

/** The messages by key of the `errors` map in the body of `error`, a refused save; empty when it has none. */
export function getHttpActionSaveErrors(error: unknown): HttpActionErrors {
  const errors =
    isObject(error) && isObject(error.data) ? error.data.errors : undefined;
  if (!isObject(errors)) {
    return {};
  }
  return Object.fromEntries(
    Object.entries(errors).flatMap(([key, message]): [string, string][] =>
      typeof message === "string" ? [[key, message]] : [],
    ),
  );
}
