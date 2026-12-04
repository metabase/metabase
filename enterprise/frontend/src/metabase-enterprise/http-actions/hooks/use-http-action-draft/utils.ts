import { match } from "ts-pattern";
import _ from "underscore";

import type {
  HttpActionBody,
  HttpActionDefinition,
  HttpActionFailureCondition,
  HttpActionParameter,
  HttpActionRequestTemplate,
  HttpActionResponse,
  HttpActionResultField,
  HttpRequestMethod,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import {
  type PlaceholderNames,
  getPlaceholderNames,
  getPlaceholderNamesOutsideOptionalBlocks,
  hasRequestPlaceholder,
  parseJsonBody,
} from "../../utils";

import type {
  HttpActionBodyType,
  HttpActionEditorDraft,
  HttpActionEntry,
  HttpActionParameterItem,
  HttpFailureConditionDraft,
  HttpFailureConditionKind,
  HttpRequestDraft,
  HttpResponseDraft,
  HttpResultFieldDraft,
} from "./types";

export const DEFAULT_TIMEOUT_MS = 10000;
export const MAX_TIMEOUT_MS = 30000;
export const MAX_CACHE_TTL_SECONDS = 3600;

export function getDefaultBodyType(
  method: HttpRequestMethod,
): HttpActionBodyType {
  return method === "GET" || method === "DELETE" ? "none" : "json";
}

/** The draft of the `http_action` named `name` with `definition`, or of a new one without it. */
export function getHttpActionEditorDraft(
  name: string,
  definition?: HttpActionDefinition,
): HttpActionEditorDraft {
  return {
    name,
    request: getRequestDraft(definition?.request),
    parameters: definition?.parameters ?? [],
    secrets: definition?.secrets ?? [],
    env: definition?.env ?? [],
    response: getResponseDraft(definition?.response),
  };
}

function getRequestDraft(
  request: HttpActionRequestTemplate | undefined,
): HttpRequestDraft {
  const method = request?.method ?? "POST";
  const body = request?.body;
  return {
    method,
    url: request?.url ?? "",
    query: getEntries(request?.query),
    headers: getEntries(request?.headers),
    bodyType:
      request === undefined
        ? getDefaultBodyType(method)
        : (body?.type ?? "none"),
    jsonBody:
      body?.type === "json" ? JSON.stringify(body.content, null, 2) : "",
    formBody: body?.type === "form" ? getEntries(body.content) : [],
    textBody: body?.type === "text" ? body.content : "",
    graphqlQuery: body?.type === "graphql" ? body.query : "",
    graphqlVariables:
      body?.type === "graphql" && body.variables !== undefined
        ? JSON.stringify(body.variables, null, 2)
        : "",
    timeoutMs: request?.timeout_ms,
    signIdentity: request?.sign_identity,
  };
}

function getEntries(
  templates: Record<string, string> | undefined,
): HttpActionEntry[] {
  return Object.entries(templates ?? {}).map(([name, value]) => ({
    name,
    value,
  }));
}

function getResponseDraft(
  response: HttpActionResponse | undefined,
): HttpResponseDraft {
  return {
    successStatus: response?.success_status ?? [],
    errorMessage: response?.error_message ?? "",
    failureWhen: response?.failure_when?.map(getFailureConditionDraft),
    result: Object.entries(response?.result ?? {}).map(([name, field]) =>
      getResultFieldDraft(name, field),
    ),
    cacheTtlSeconds: response?.cache?.ttl_seconds,
  };
}

export function getFailureConditionDraft(
  condition: HttpActionFailureCondition,
): HttpFailureConditionDraft {
  const { path } = condition;
  if ("absent" in condition) {
    return { path, kind: "absent", value: "" };
  }
  if ("equals" in condition) {
    return { path, kind: "equals", value: JSON.stringify(condition.equals) };
  }
  return { path, kind: "has-value", value: "" };
}

function getResultFieldDraft(
  name: string,
  field: HttpActionResultField,
): HttpResultFieldDraft {
  if (typeof field === "string") {
    return { name, path: "", type: field, values: [] };
  }
  return {
    name,
    path: field.path ?? "",
    type: field.type,
    values: field.type === "enum" ? field.values : [],
  };
}

/**
 * `request` with `method`. A GET has no body. Another method keeps the body it has, and an empty one becomes the
 * method's default: none for a DELETE, JSON for the others.
 */
export function setRequestMethod(
  request: HttpRequestDraft,
  method: HttpRequestMethod,
): HttpRequestDraft {
  const bodyType =
    method === "GET"
      ? "none"
      : hasBodyContent(request)
        ? request.bodyType
        : getDefaultBodyType(method);
  return { ...request, method, bodyType };
}

function hasBodyContent(request: HttpRequestDraft): boolean {
  return match(request.bodyType)
    .with("json", () => request.jsonBody.trim() !== "")
    .with("form", () => request.formBody.length > 0)
    .with("text", () => request.textBody !== "")
    .with(
      "graphql",
      () =>
        request.graphqlQuery.trim() !== "" ||
        request.graphqlVariables.trim() !== "",
    )
    .with("none", () => false)
    .exhaustive();
}

/**
 * The templates of `request` that can hold placeholders: its URL, query and header values, and its body, which for a
 * GraphQL body is its variables, as its query is sent as written.
 */
function getRequestTemplates(request: HttpRequestDraft): string[] {
  const bodyTemplates = match(request.bodyType)
    .with("json", () => getJsonBodyTemplates(request.jsonBody))
    .with("form", () => request.formBody.map(({ value }) => value))
    .with("text", () => [request.textBody])
    .with("graphql", () => getJsonBodyTemplates(request.graphqlVariables))
    .with("none", () => [])
    .exhaustive();
  return [
    request.url,
    ...request.query.map(({ value }) => value),
    ...request.headers.map(({ value }) => value),
    ...bodyTemplates,
  ];
}

/**
 * The strings of a JSON body, which the server fills in, and not its keys, which it doesn't; its text while it doesn't
 * parse.
 */
function getJsonBodyTemplates(text: string): string[] {
  const parsed = parseJsonBody(text);
  return parsed.isValid ? getStrings(parsed.content) : [text];
}

function getStrings(content: unknown): string[] {
  if (typeof content === "string") {
    return [content];
  }
  if (Array.isArray(content)) {
    return content.flatMap(getStrings);
  }
  return isObject(content) ? Object.values(content).flatMap(getStrings) : [];
}

export function getRequestPlaceholderNames(
  request: HttpRequestDraft,
): PlaceholderNames {
  return getPlaceholderNames(getRequestTemplates(request));
}

/** Whether `request` sends `{{request.id}}`, an idempotency key. */
export function sendsRequestId(request: HttpRequestDraft): boolean {
  return hasRequestPlaceholder(getRequestTemplates(request));
}

/**
 * The parameters the action has when it's saved: those of the draft, then a string for each `{{params.x}}` placeholder
 * that names none of them, required unless only `[[...]]` blocks use it.
 */
export function getHttpActionParameterItems(
  draft: HttpActionEditorDraft,
): HttpActionParameterItem[] {
  const templates = getRequestTemplates(draft.request);
  const usedSlugs = getPlaceholderNames(templates).params;
  const requiredSlugs =
    getPlaceholderNamesOutsideOptionalBlocks(templates).params;
  const slugs = draft.parameters.map(({ slug }) => slug);
  const addedParameters = usedSlugs
    .filter((slug) => !slugs.includes(slug))
    .map(
      (slug): HttpActionParameter =>
        requiredSlugs.includes(slug)
          ? { slug, type: "string", required: true }
          : { slug, type: "string" },
    );
  return [...draft.parameters, ...addedParameters].map((parameter) => ({
    parameter,
    isUsed: usedSlugs.includes(parameter.slug),
  }));
}

function isRequestBodyValid(request: HttpRequestDraft): boolean {
  return match(request.bodyType)
    .with("json", () => parseJsonBody(request.jsonBody).isValid)
    .with(
      "graphql",
      () => parseGraphqlVariables(request.graphqlVariables).isValid,
    )
    .otherwise(() => true);
}

type ParsedGraphqlVariables =
  | { isValid: true; variables?: Record<string, unknown> }
  | { isValid: false; isJson: boolean };

/** The GraphQL variables in `text`: none for blank text, and not valid for text that isn't a JSON object. */
export function parseGraphqlVariables(text: string): ParsedGraphqlVariables {
  const parsed = parseJsonBody(text);
  if (!parsed.isValid) {
    return { isValid: false, isJson: false };
  }
  const { content } = parsed;
  if (content === undefined) {
    return { isValid: true };
  }
  return isObject(content) && !Array.isArray(content)
    ? { isValid: true, variables: content }
    : { isValid: false, isJson: true };
}

function getBody(request: HttpRequestDraft): HttpActionBody | undefined {
  return match(request.bodyType)
    .with("json", (): HttpActionBody | undefined => {
      const parsed = parseJsonBody(request.jsonBody);
      return parsed.isValid && parsed.content !== undefined
        ? { type: "json", content: parsed.content }
        : undefined;
    })
    .with("form", () => ({
      type: "form" as const,
      content: getTemplates(request.formBody),
    }))
    .with("text", () => ({ type: "text" as const, content: request.textBody }))
    .with("graphql", (): HttpActionBody | undefined => {
      const parsed = parseGraphqlVariables(request.graphqlVariables);
      if (!parsed.isValid) {
        return undefined;
      }
      return {
        type: "graphql",
        query: request.graphqlQuery,
        ...(parsed.variables !== undefined
          ? { variables: parsed.variables }
          : {}),
      };
    })
    .with("none", () => undefined)
    .exhaustive();
}

function getTemplates(entries: HttpActionEntry[]): Record<string, string> {
  return Object.fromEntries(
    entries
      .filter(({ name }) => name.trim() !== "")
      .map(({ name, value }) => [name.trim(), value]),
  );
}

/**
 * The `http_action` map that `draft` saves, or undefined while its JSON body or GraphQL variables don't parse or a
 * condition's value isn't one it can compare with. A part that means what the same part of `stored` means is written as
 * it's stored, because the map is exported to git as it's sent, and a save that rewrote parts it didn't change would
 * conflict with edits made there.
 */
export function getHttpActionDefinition(
  draft: HttpActionEditorDraft,
  stored?: HttpActionDefinition,
): HttpActionDefinition | undefined {
  const definition = buildHttpActionDefinition(draft);
  const storedAsBuilt =
    stored !== undefined
      ? buildHttpActionDefinition(getHttpActionEditorDraft(draft.name, stored))
      : undefined;
  return definition !== undefined &&
    stored !== undefined &&
    storedAsBuilt !== undefined
    ? keepStoredParts(definition, storedAsBuilt, stored)
    : definition;
}

function buildHttpActionDefinition(
  draft: HttpActionEditorDraft,
): HttpActionDefinition | undefined {
  const failureWhen = parseFailureWhen(draft.response.failureWhen);
  if (!isRequestBodyValid(draft.request) || !failureWhen.isValid) {
    return undefined;
  }
  const parameters = getHttpActionParameterItems(draft).map(
    ({ parameter }) => parameter,
  );
  const response = buildResponse(draft.response, failureWhen.failureWhen);
  return {
    ...(parameters.length > 0 ? { parameters } : {}),
    ...(draft.secrets.length > 0 ? { secrets: draft.secrets } : {}),
    ...(draft.env.length > 0 ? { env: draft.env } : {}),
    request: buildRequest(draft.request),
    ...(response !== undefined ? { response } : {}),
  };
}

function buildRequest(request: HttpRequestDraft): HttpActionRequestTemplate {
  const query = getTemplates(request.query);
  const headers = getTemplates(request.headers);
  const body = getBody(request);
  return {
    method: request.method,
    url: request.url.trim(),
    ...(Object.keys(headers).length > 0 ? { headers } : {}),
    ...(Object.keys(query).length > 0 ? { query } : {}),
    ...(body !== undefined ? { body } : {}),
    ...(request.timeoutMs !== undefined
      ? { timeout_ms: request.timeoutMs }
      : {}),
    ...(request.signIdentity === true ? { sign_identity: true } : {}),
  };
}

function buildResponse(
  response: HttpResponseDraft,
  failureWhen: HttpActionFailureCondition[] | undefined,
): HttpActionResponse | undefined {
  const errorMessage = response.errorMessage.trim();
  const result = Object.fromEntries(
    response.result
      .filter(({ name }) => name.trim() !== "")
      .map((field) => [field.name.trim(), buildResultField(field)]),
  );
  const definition: HttpActionResponse = {
    ...(response.successStatus.length > 0
      ? { success_status: response.successStatus }
      : {}),
    ...(errorMessage !== "" ? { error_message: errorMessage } : {}),
    ...(failureWhen !== undefined ? { failure_when: failureWhen } : {}),
    ...(Object.keys(result).length > 0 ? { result } : {}),
    ...(response.cacheTtlSeconds !== undefined
      ? { cache: { ttl_seconds: response.cacheTtlSeconds } }
      : {}),
  };
  return Object.keys(definition).length > 0 ? definition : undefined;
}

/** Whether a condition of `kind` can compare with `value`: one that isn't `equals` has none, and null equals nothing. */
export function isFailureConditionValueValid(
  kind: HttpFailureConditionKind,
  value: string,
): boolean {
  return kind !== "equals" || parseConditionValue(value) !== undefined;
}

/** The JSON value in `text` that an `equals` compares with; undefined for text that isn't JSON, or is null. */
function parseConditionValue(text: string): { value: unknown } | undefined {
  const parsed = parseJsonBody(text);
  return parsed.isValid &&
    parsed.content !== undefined &&
    parsed.content !== null
    ? { value: parsed.content }
    : undefined;
}

type ParsedFailureWhen =
  | { isValid: true; failureWhen?: HttpActionFailureCondition[] }
  | { isValid: false };

/**
 * The `failure_when` that `conditions` save: none while the action has none of its own, and not valid while one of them
 * has a value it can't compare with.
 */
function parseFailureWhen(
  conditions: HttpFailureConditionDraft[] | undefined,
): ParsedFailureWhen {
  if (conditions === undefined) {
    return { isValid: true };
  }
  const failureWhen = conditions.map(parseFailureCondition);
  return failureWhen.every(
    (condition): condition is HttpActionFailureCondition =>
      condition !== undefined,
  )
    ? { isValid: true, failureWhen }
    : { isValid: false };
}

/** The condition `draft` saves; undefined while it's an `equals` whose value it can't compare with. */
function parseFailureCondition({
  path,
  kind,
  value,
}: HttpFailureConditionDraft): HttpActionFailureCondition | undefined {
  const trimmedPath = path.trim();
  return match(kind)
    .with("has-value", () => ({ path: trimmedPath }))
    .with("equals", () => {
      const equals = parseConditionValue(value);
      return equals !== undefined
        ? { path: trimmedPath, equals: equals.value }
        : undefined;
    })
    .with("absent", () => ({ path: trimmedPath, absent: true as const }))
    .exhaustive();
}

function buildResultField({
  path,
  type,
  values,
}: HttpResultFieldDraft): HttpActionResultField {
  const trimmedPath = path.trim();
  const pathEntry = trimmedPath !== "" ? { path: trimmedPath } : {};
  if (type === "enum") {
    return { type, ...pathEntry, values };
  }
  return trimmedPath === "" ? type : { type, ...pathEntry };
}

/** `stored` when `built` is what the editor builds from it, so means the same; `built` otherwise. */
function keep<T>(built: T, storedAsBuilt: T, stored: T): T {
  return _.isEqual(built, storedAsBuilt) ? stored : built;
}

function keepStoredParts(
  definition: HttpActionDefinition,
  storedAsBuilt: HttpActionDefinition,
  stored: HttpActionDefinition,
): HttpActionDefinition {
  const parameters = keepStoredParameters(
    definition.parameters,
    storedAsBuilt.parameters,
    stored.parameters,
  );
  const secrets = keep(
    definition.secrets,
    storedAsBuilt.secrets,
    stored.secrets,
  );
  const env = keep(definition.env, storedAsBuilt.env, stored.env);
  const response = keepStoredResponse(
    definition.response,
    storedAsBuilt.response,
    stored.response,
  );
  return {
    ...(parameters !== undefined ? { parameters } : {}),
    ...(secrets !== undefined ? { secrets } : {}),
    ...(env !== undefined ? { env } : {}),
    request: keepStoredRequest(
      definition.request,
      storedAsBuilt.request,
      stored.request,
    ),
    ...(response !== undefined ? { response } : {}),
  };
}

function keepStoredRequest(
  request: HttpActionRequestTemplate,
  storedAsBuilt: HttpActionRequestTemplate,
  stored: HttpActionRequestTemplate,
): HttpActionRequestTemplate {
  const headers = keep(request.headers, storedAsBuilt.headers, stored.headers);
  const query = keep(request.query, storedAsBuilt.query, stored.query);
  const body = keep(request.body, storedAsBuilt.body, stored.body);
  const timeoutMs = keep(
    request.timeout_ms,
    storedAsBuilt.timeout_ms,
    stored.timeout_ms,
  );
  const signIdentity = keep(
    request.sign_identity,
    storedAsBuilt.sign_identity,
    stored.sign_identity,
  );
  return {
    method: keep(request.method, storedAsBuilt.method, stored.method),
    url: keep(request.url, storedAsBuilt.url, stored.url),
    ...(headers !== undefined ? { headers } : {}),
    ...(query !== undefined ? { query } : {}),
    ...(body !== undefined ? { body } : {}),
    ...(timeoutMs !== undefined ? { timeout_ms: timeoutMs } : {}),
    ...(signIdentity !== undefined ? { sign_identity: signIdentity } : {}),
  };
}

function keepStoredParameters(
  parameters: HttpActionParameter[] | undefined,
  storedAsBuilt: HttpActionParameter[] | undefined,
  stored: HttpActionParameter[] | undefined,
): HttpActionParameter[] | undefined {
  if (_.isEqual(parameters, storedAsBuilt)) {
    return stored;
  }
  return parameters?.map((parameter) => {
    const storedParameter = stored?.find(({ slug }) => slug === parameter.slug);
    const isUnchanged =
      storedParameter !== undefined &&
      _.isEqual(
        getParameterMeaning(parameter),
        getParameterMeaning(storedParameter),
      );
    return isUnchanged ? storedParameter : parameter;
  });
}

/** `parameter` without the fields that say what leaving them out says: a switch that's off, an empty label. */
function getParameterMeaning(parameter: HttpActionParameter) {
  return Object.fromEntries(
    Object.entries(parameter).filter(([key, value]) =>
      match(key)
        .with("required", "hidden", () => value !== false)
        .with("name", "description", () => value !== "" && value !== null)
        .otherwise(() => true),
    ),
  );
}

function keepStoredResponse(
  response: HttpActionResponse | undefined,
  storedAsBuilt: HttpActionResponse | undefined,
  stored: HttpActionResponse | undefined,
): HttpActionResponse | undefined {
  if (_.isEqual(response, storedAsBuilt)) {
    return stored;
  }
  const built: HttpActionResponse = response ?? {};
  const successStatus = keep(
    built.success_status,
    storedAsBuilt?.success_status,
    stored?.success_status,
  );
  const errorMessage = keep(
    built.error_message,
    storedAsBuilt?.error_message,
    stored?.error_message,
  );
  const result =
    built.result !== undefined
      ? Object.fromEntries(
          Object.entries(built.result).map(
            ([name, field]): [string, HttpActionResultField] => [
              name,
              keep(
                field,
                storedAsBuilt?.result?.[name],
                stored?.result?.[name],
              ) ?? field,
            ],
          ),
        )
      : keep(built.result, storedAsBuilt?.result, stored?.result);
  const failureWhen = _.isEqual(built.failure_when, storedAsBuilt?.failure_when)
    ? stored?.failure_when
    : built.failure_when?.map(
        (condition, index) =>
          keep(
            condition,
            storedAsBuilt?.failure_when?.[index],
            stored?.failure_when?.[index],
          ) ?? condition,
      );
  const cache = keep(built.cache, storedAsBuilt?.cache, stored?.cache);
  const kept: HttpActionResponse = {
    ...(successStatus !== undefined ? { success_status: successStatus } : {}),
    ...(errorMessage !== undefined ? { error_message: errorMessage } : {}),
    ...(failureWhen !== undefined ? { failure_when: failureWhen } : {}),
    ...(result !== undefined ? { result } : {}),
    ...(cache !== undefined ? { cache } : {}),
  };
  return Object.keys(kept).length > 0 ? kept : undefined;
}
