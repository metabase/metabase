import { t } from "ttag";
import _ from "underscore";

import type { HttpRequestMethod } from "metabase-types/api";

import {
  type FormErrors,
  getNotNumberErrors,
} from "../../components/HttpActionForm";
import { isIdentifier, parseJsonBody } from "../../utils";

import type {
  BodyValues,
  FailureRow,
  HttpRequestFormValues,
  RequestValues,
  ResultRow,
  Row,
} from "./types";
import {
  parseConditionValue,
  parseGraphqlVariables,
  scanRequestPlaceholders,
} from "./values";

const BODY_KEY = "http_action.request.body";
export const FORM_KEY = `${BODY_KEY}.form`;
const FAILURE_WHEN_KEY = "http_action.response.failure_when";
const WRITE_METHODS: HttpRequestMethod[] = ["PUT", "PATCH", "DELETE"];

/**
 * What the values don't have yet: a name, which only a save needs, then a URL and a GraphQL query, which a test and a
 * resolve need too.
 */
export function getMissing({ name, http_action }: HttpRequestFormValues) {
  const test = getMissingRequestMessage(http_action.request);
  return { save: getMissingNameMessage(name) ?? test, test };
}

export function getMissingNameMessage(name: string): string | undefined {
  return name.trim() === "" ? t`The action needs a name.` : undefined;
}

function getMissingRequestMessage({
  url,
  body,
}: RequestValues): string | undefined {
  if (url.trim() === "") {
    return t`The request needs a URL.`;
  }
  return body.type === "graphql" && body.query.trim() === ""
    ? t`The GraphQL body needs a query.`
    : undefined;
}

type RowList = {
  key: string;
  getRows: (values: HttpRequestFormValues) => (Row | ResultRow)[];
  duplicateMessage: () => string;
};

/** The lists whose rows are a map by name, which a save leaves out a row without a name from. */
const ROW_LISTS: RowList[] = [
  {
    key: "http_action.request.query",
    getRows: (values) => values.http_action.request.query,
    duplicateMessage: () => t`Each query parameter needs its own name.`,
  },
  {
    key: "http_action.request.headers",
    getRows: (values) => values.http_action.request.headers,
    duplicateMessage: () => t`Each header needs its own name.`,
  },
  {
    key: FORM_KEY,
    getRows: ({ http_action: { request } }) =>
      request.body.type === "form" ? request.body.form : [],
    duplicateMessage: () => t`Each form field needs its own name.`,
  },
  {
    key: "http_action.response.result",
    getRows: (values) => values.http_action.response.result,
    duplicateMessage: () => t`Each result field needs its own name.`,
  },
];

/**
 * What a save of `values` would lose, or what no server sees, keyed by the form path of its part: an invalid name, a
 * JSON body, GraphQL variables or a condition's value that doesn't parse, a row that would be lost or that repeats a
 * name, and a number input's text that isn't a number. The server checks the rest when the draft is resolved.
 */
export function getRequestClientErrors(
  values: HttpRequestFormValues,
): FormErrors {
  const { request, response } = values.http_action;
  return {
    ...getHttpActionNameErrors(values.name),
    ...getBodyErrors(request.body),
    ...Object.assign(
      {},
      ...ROW_LISTS.map(({ key, getRows, duplicateMessage }) =>
        getRowErrors(key, getRows(values), duplicateMessage),
      ),
    ),
    ...getFailureConditionErrors(response.failure_when ?? []),
    ...getNotNumberErrors(values.http_action, "http_action"),
  };
}

export function getHttpActionNameErrors(name: string): FormErrors {
  return name.trim() === "" || isIdentifier(name)
    ? {}
    : {
        name: t`The name must start with a letter and hold only letters, digits and underscores.`,
      };
}

function getBodyErrors(body: BodyValues): FormErrors {
  if (body.type === "json") {
    return parseJsonBody(body.json).isValid
      ? {}
      : { [BODY_KEY]: t`The body isn't valid JSON.` };
  }
  if (body.type !== "graphql") {
    return {};
  }
  const variables = parseGraphqlVariables(body.variables);
  if (variables.isValid) {
    return {};
  }
  return {
    [`${BODY_KEY}.variables`]: variables.isJson
      ? t`The variables must be a JSON object.`
      : t`The variables aren't valid JSON.`,
  };
}

/** A repeated name, at the list, and a row without a name that has something else, which a save would lose, at the row. */
function getRowErrors(
  key: string,
  rows: (Row | ResultRow)[],
  duplicateMessage: () => string,
): FormErrors {
  const names = rows
    .map(({ name }) => name.trim())
    .filter((name) => name !== "");
  return {
    ...(_.uniq(names).length < names.length
      ? { [key]: duplicateMessage() }
      : {}),
    ...Object.fromEntries(
      rows.flatMap((row, index): [string, string][] =>
        row.name.trim() === "" && hasRowValue(row)
          ? [[`${key}[${index}]`, t`This row needs a name.`]]
          : [],
      ),
    ),
  };
}

function hasRowValue(row: Row | ResultRow): boolean {
  return "value" in row
    ? row.value !== ""
    : row.path.trim() !== "" || row.values.length > 0;
}

function getFailureConditionErrors(rows: FailureRow[]): FormErrors {
  return Object.fromEntries(
    rows.flatMap(({ kind, value }, index): [string, string][] =>
      kind === "equals" && parseConditionValue(value) === undefined
        ? [[`${FAILURE_WHEN_KEY}[${index}].equals`, getEqualsMessage(value)]]
        : [],
    ),
  );
}

function getEqualsMessage(value: string): string {
  const parsed = parseJsonBody(value);
  return parsed.isValid && parsed.content === null
    ? t`A condition can't equal null. Choose is missing or null instead.`
    : t`Enter a JSON value, such as false, 0 or "failed".`;
}

/**
 * Why the result of `request` can't be cached, as a save would say: it sends an idempotency key, or its method writes.
 * Undefined when it can be, as far as the editor can tell: whether a GraphQL query writes is the server's to say.
 */
export function getCacheRefusal(request: RequestValues): string | undefined {
  if (scanRequestPlaceholders(request).request) {
    return t`A request that sends {{request.id}}, an idempotency key, can't cache its result.`;
  }
  return WRITE_METHODS.includes(request.method)
    ? t`A ${request.method} request writes, so it can't cache its result.`
    : undefined;
}
