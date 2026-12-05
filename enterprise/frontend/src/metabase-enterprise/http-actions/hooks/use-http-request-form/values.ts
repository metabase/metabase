import { match } from "ts-pattern";
import _ from "underscore";

import type {
  HttpActionBody,
  HttpActionDefinition,
  HttpActionDraft,
  HttpActionFailureCondition,
  HttpActionParameter,
  HttpActionRequestTemplate,
  HttpActionResponse,
  HttpActionResultField,
  HttpRequestMethod,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import { parseJsonBody, scanPlaceholders } from "../../utils";

import type {
  BodyType,
  BodyValues,
  FailureRow,
  HttpRequestFormValues,
  ParameterItem,
  RequestValues,
  ResponseValues,
  ResultRow,
  Row,
} from "./types";

export const DEFAULT_TIMEOUT_MS = 10000;
export const MAX_TIMEOUT_MS = 30000;
export const MAX_CACHE_TTL_SECONDS = 3600;

const NEW_REQUEST: HttpActionRequestTemplate = { method: "POST", url: "" };

function getDefaultBodyType(method: HttpRequestMethod): BodyType {
  return method === "GET" || method === "DELETE" ? "none" : "json";
}

/** The form values of the `http_action` named `name` with `definition`, or of a new one, a POST with a JSON body. */
export function toFormValues(
  name: string,
  definition?: HttpActionDefinition,
): HttpRequestFormValues {
  const {
    request,
    response = {},
    ...rest
  }: HttpActionDefinition = definition ?? { request: NEW_REQUEST };
  const { query, headers, body, ...requestRest } = request;
  const { failure_when, result = {}, ...responseRest } = response;
  return {
    name,
    http_action: {
      ...rest,
      request: {
        ...requestRest,
        query: toRows(query),
        headers: toRows(headers),
        body: toBodyValues(
          body,
          definition === undefined
            ? getDefaultBodyType(request.method)
            : (body?.type ?? "none"),
        ),
      },
      response: {
        ...responseRest,
        ...(failure_when !== undefined
          ? { failure_when: failure_when.map(toFailureRow) }
          : {}),
        result: Object.entries(result).map(([name, field]) =>
          toResultRow(name, field),
        ),
      },
    },
  };
}

function toRows(templates: Record<string, string> = {}): Row[] {
  return Object.entries(templates).map(([name, value]) => ({ name, value }));
}

function toBodyValues(
  body: HttpActionBody | undefined,
  type: BodyType,
): BodyValues {
  return {
    type,
    json: body?.type === "json" ? JSON.stringify(body.content, null, 2) : "",
    form: body?.type === "form" ? toRows(body.content) : [],
    text: body?.type === "text" ? body.content : "",
    query: body?.type === "graphql" ? body.query : "",
    variables:
      body?.type === "graphql" && body.variables !== undefined
        ? JSON.stringify(body.variables, null, 2)
        : "",
  };
}

export function toFailureRow(
  condition: HttpActionFailureCondition,
): FailureRow {
  const { path } = condition;
  if ("absent" in condition) {
    return { path, kind: "absent", value: "" };
  }
  if ("equals" in condition) {
    return { path, kind: "equals", value: JSON.stringify(condition.equals) };
  }
  return { path, kind: "has-value", value: "" };
}

function toResultRow(name: string, field: HttpActionResultField): ResultRow {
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
export function setMethod(
  request: RequestValues,
  method: HttpRequestMethod,
): RequestValues {
  const type =
    method === "GET"
      ? "none"
      : hasBodyContent(request.body)
        ? request.body.type
        : getDefaultBodyType(method);
  return { ...request, method, body: { ...request.body, type } };
}

function hasBodyContent(body: BodyValues): boolean {
  return match(body.type)
    .with("json", () => body.json.trim() !== "")
    .with("form", () => body.form.length > 0)
    .with("text", () => body.text !== "")
    .with(
      "graphql",
      () => body.query.trim() !== "" || body.variables.trim() !== "",
    )
    .with("none", () => false)
    .exhaustive();
}

/**
 * The templates of `request` that can hold placeholders: its URL, query and header values, and its body, which for a
 * GraphQL body is its variables, as its query is sent as written.
 */
function getRequestTemplates({ url, query, headers, body }: RequestValues) {
  const bodyTemplates = match(body.type)
    .with("json", () => getJsonTemplates(body.json))
    .with("form", () => body.form.map(({ value }) => value))
    .with("text", () => [body.text])
    .with("graphql", () => getJsonTemplates(body.variables))
    .with("none", () => [])
    .exhaustive();
  return [
    url,
    ...query.map(({ value }) => value),
    ...headers.map(({ value }) => value),
    ...bodyTemplates,
  ];
}

/** The strings of JSON text, which the server fills in, and not its keys, which it doesn't; the text while it doesn't parse. */
function getJsonTemplates(text: string): string[] {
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

/** The names the placeholders of `request` use, and whether one sends `{{request.id}}`, an idempotency key. */
export function scanRequestPlaceholders(request: RequestValues) {
  return scanPlaceholders(getRequestTemplates(request));
}

/**
 * The parameters the action has when it's saved: those of the values, then a string for each `{{params.x}}`
 * placeholder that names none of them, required unless only `[[...]]` blocks use it.
 */
export function getParameterItems(
  values: HttpRequestFormValues,
): ParameterItem[] {
  const templates = getRequestTemplates(values.http_action.request);
  const usedSlugs = scanPlaceholders(templates).params;
  const requiredSlugs = scanPlaceholders(templates, {
    outsideOptionalBlocks: true,
  }).params;
  const parameters = values.http_action.parameters ?? [];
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

/** The JSON value in `text` that an `equals` compares with; undefined for text that isn't JSON, or is null. */
export function parseConditionValue(
  text: string,
): { value: unknown } | undefined {
  const parsed = parseJsonBody(text);
  return parsed.isValid &&
    parsed.content !== undefined &&
    parsed.content !== null
    ? { value: parsed.content }
    : undefined;
}

/**
 * What a save, test and resolve of `values` send, with each part that means what the same part of `savedValues` means
 * written as it is in `stored`, the saved definition, which is exported to git as it's sent: a save that rewrote parts
 * it didn't change would conflict with edits made there. Undefined while the JSON body, the GraphQL variables or a
 * condition's value don't parse.
 */
export function toRequestDraft(
  values: HttpRequestFormValues,
  savedValues: HttpRequestFormValues,
  stored: HttpActionDefinition | undefined,
): Extract<HttpActionDraft, { type: "http_action" }> | undefined {
  const built = build(values);
  if (built === undefined) {
    return undefined;
  }
  const asBuilt = stored !== undefined ? build(savedValues) : undefined;
  return {
    type: "http_action",
    http_action:
      stored !== undefined && asBuilt !== undefined
        ? // each part is `built`'s, or `stored`'s at the same path where it means what `built`'s does
          (keepStored(built, asBuilt, stored) as HttpActionDefinition)
        : built,
  };
}

function build(
  values: HttpRequestFormValues,
): HttpActionDefinition | undefined {
  const {
    request,
    response,
    parameters: _parameters,
    secrets,
    env,
    ...rest
  } = values.http_action;
  const body = buildBody(request.body);
  const failureWhen = buildFailureWhen(response.failure_when);
  if (body === undefined || failureWhen === undefined) {
    return undefined;
  }
  const builtParameters = getParameterItems(values).map(({ parameter }) =>
    getParameterMeaning(parameter),
  );
  const builtResponse = buildResponse(response, failureWhen.failure_when);
  return {
    ...rest,
    ...nonEmpty({ parameters: builtParameters, secrets, env }),
    request: buildRequest(request, body.body),
    ...(builtResponse !== undefined ? { response: builtResponse } : {}),
  };
}

function buildRequest(
  { query, headers, body: _body, url, ...rest }: RequestValues,
  body: HttpActionBody | undefined,
): HttpActionRequestTemplate {
  return {
    ...rest,
    url: url.trim(),
    ...nonEmpty({ headers: toTemplates(headers), query: toTemplates(query) }),
    ...(body !== undefined ? { body } : {}),
  };
}

function buildResponse(
  {
    failure_when: _failureWhen,
    result,
    error_message = "",
    success_status,
    cache,
    ...rest
  }: ResponseValues,
  failureWhen: HttpActionFailureCondition[] | undefined,
): HttpActionResponse | undefined {
  const errorMessage = error_message.trim();
  const built: HttpActionResponse = {
    ...rest,
    ...nonEmpty({ success_status, result: buildResult(result) }),
    ...(errorMessage !== "" ? { error_message: errorMessage } : {}),
    // an empty list replaces a GraphQL body's default, so it's sent
    ...(failureWhen !== undefined ? { failure_when: failureWhen } : {}),
    ...(cache?.ttl_seconds !== undefined
      ? { cache: { ttl_seconds: cache.ttl_seconds } }
      : {}),
  };
  return _.isEmpty(built) ? undefined : built;
}

/** The body of the chosen type; undefined while it doesn't parse, and no body for one that is empty or none. */
function buildBody(body: BodyValues): { body?: HttpActionBody } | undefined {
  return match(body.type)
    .with("json", () => {
      const parsed = parseJsonBody(body.json);
      if (!parsed.isValid) {
        return undefined;
      }
      return parsed.content !== undefined
        ? { body: { type: "json" as const, content: parsed.content } }
        : {};
    })
    .with("form", () => ({
      body: { type: "form" as const, content: toTemplates(body.form) },
    }))
    .with("text", () => ({
      body: { type: "text" as const, content: body.text },
    }))
    .with("graphql", () => {
      const parsed = parseGraphqlVariables(body.variables);
      if (!parsed.isValid) {
        return undefined;
      }
      return {
        body: {
          type: "graphql" as const,
          query: body.query,
          ...(parsed.variables !== undefined
            ? { variables: parsed.variables }
            : {}),
        },
      };
    })
    .with("none", () => ({}))
    .exhaustive();
}

function toTemplates(rows: Row[]): Record<string, string> {
  return Object.fromEntries(
    rows
      .filter(({ name }) => name.trim() !== "")
      .map(({ name, value }) => [name.trim(), value]),
  );
}

/** The conditions `rows` save; undefined while one is an `equals` whose value it can't compare with. */
function buildFailureWhen(
  rows: FailureRow[] | undefined,
): { failure_when?: HttpActionFailureCondition[] } | undefined {
  if (rows === undefined) {
    return {};
  }
  const conditions = rows.map(
    ({ path, kind, value }): HttpActionFailureCondition | undefined => {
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
    },
  );
  return conditions.every((condition) => condition !== undefined)
    ? { failure_when: conditions }
    : undefined;
}

function buildResult(rows: ResultRow[]): Record<string, HttpActionResultField> {
  return Object.fromEntries(
    rows
      .filter(({ name }) => name.trim() !== "")
      .map(({ name, path, type, values }) => {
        const trimmedPath = path.trim();
        const pathEntry = trimmedPath !== "" ? { path: trimmedPath } : {};
        const field: HttpActionResultField =
          type === "enum"
            ? { type, ...pathEntry, values }
            : trimmedPath === ""
              ? type
              : { type, ...pathEntry };
        return [name.trim(), field];
      }),
  );
}

/** `parameter` without the fields that say what leaving them out says: a switch that's off, an empty label. */
function getParameterMeaning(
  parameter: HttpActionParameter,
): HttpActionParameter {
  // omitting only optional keys keeps the parameter's type, which `_.omit` with a predicate doesn't know
  return _.omit(parameter, (value, key) =>
    match(key)
      .with("required", "hidden", () => value === false)
      .with("name", "description", () => value === "" || value === null)
      .otherwise(() => false),
  ) as HttpActionParameter;
}

/** The entries of `parts` that are neither undefined nor an empty list or map. */
function nonEmpty<T extends Record<string, unknown>>(parts: T): Partial<T> {
  return _.omit(parts, (value) => value === undefined || _.isEmpty(value));
}

/**
 * `built`, with each part that equals the same part of `asBuilt` written as it is in `stored`. Maps are compared key by
 * key, so a stored key that a build leaves out, such as an empty `result`, comes back; list items are matched by
 * `slug` when they have one, as parameters do, and by place otherwise.
 */
export function keepStored(
  built: unknown,
  asBuilt: unknown,
  stored: unknown,
): unknown {
  if (_.isEqual(built, asBuilt)) {
    return stored;
  }
  if (Array.isArray(built) && Array.isArray(asBuilt) && Array.isArray(stored)) {
    return built.map((item, index) =>
      keepStored(
        item,
        findItem(asBuilt, item, index),
        findItem(stored, item, index),
      ),
    );
  }
  if (
    isMap(stored) &&
    isMap(asBuilt) &&
    (isMap(built) || built === undefined)
  ) {
    const keys = _.union(Object.keys(built ?? {}), Object.keys(stored));
    const kept = Object.fromEntries(
      keys.flatMap((key) => {
        const value = keepStored(built?.[key], asBuilt[key], stored[key]);
        return value !== undefined ? [[key, value]] : [];
      }),
    );
    // a part that's gone stays gone, unless a stored key that a build leaves out is all that's left of it
    return built === undefined && _.isEmpty(kept) ? undefined : kept;
  }
  return built;
}

function isMap(value: unknown): value is Record<string, unknown> {
  return isObject(value) && !Array.isArray(value);
}

function findItem(items: unknown[], item: unknown, index: number): unknown {
  const slug = isMap(item) ? item.slug : undefined;
  return typeof slug === "string"
    ? items.find((other) => isMap(other) && other.slug === slug)
    : items[index];
}
