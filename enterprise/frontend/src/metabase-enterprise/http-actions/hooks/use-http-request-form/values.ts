import { match } from "ts-pattern";
import _ from "underscore";

import type {
  HttpActionBody,
  HttpActionDefinition,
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
  HttpRequestFormValues,
  ParameterItem,
  RequestValues,
  ResponseValues,
  ResultRow,
  Row,
} from "./types";

export const DEFAULT_TIMEOUT_MS = 10000;
export const MAX_TIMEOUT_MS = 30000;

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
  const { result = {}, ...responseRest } = response;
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
  };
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
    .with("none", () => false)
    .exhaustive();
}

/** The templates of `request` that can hold placeholders: its URL, query and header values, and its body. */
function getRequestTemplates({ url, query, headers, body }: RequestValues) {
  const bodyTemplates = match(body.type)
    .with("json", () => getJsonTemplates(body.json))
    .with("form", () => body.form.map(({ value }) => value))
    .with("text", () => [body.text])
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

/** The names the placeholders of `request` use. */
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

/** The definition a save, test and resolve of `values` send. Undefined while the JSON body doesn't parse. */
export function buildDefinition(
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
  if (body === undefined) {
    return undefined;
  }
  const builtParameters = getParameterItems(values).map(({ parameter }) =>
    getParameterMeaning(parameter),
  );
  const builtResponse = buildResponse(response);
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

function buildResponse({
  result,
  error_message = "",
  success_status,
  ...rest
}: ResponseValues): HttpActionResponse | undefined {
  const errorMessage = error_message.trim();
  const built: HttpActionResponse = {
    ...rest,
    ...nonEmpty({ success_status, result: buildResult(result) }),
    ...(errorMessage !== "" ? { error_message: errorMessage } : {}),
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
