import { t } from "ttag";
import _ from "underscore";

import { type FormErrors, mergeErrors } from "../../components/HttpActionForm";
import { parseJsonBody } from "../../utils";

import type {
  BodyValues,
  HttpRequestFormValues,
  ResultRow,
  Row,
} from "./types";

const BODY_KEY = "http_action.request.body";
export const FORM_KEY = `${BODY_KEY}.form`;

/** What the values don't have yet that a test, a resolve and a save need: a URL. Undefined when they have one. */
export function getMissingRequestMessage({
  http_action,
}: HttpRequestFormValues): string | undefined {
  return http_action.request.url.trim() === ""
    ? t`The request needs a URL.`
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
 * What a save of `values` would lose, keyed by the form path of its part: a JSON body that doesn't parse, and a row
 * that would be lost or that repeats a name. The server checks the rest when the draft is resolved, and the name when
 * it's saved.
 */
export function getRequestClientErrors(
  values: HttpRequestFormValues,
): FormErrors {
  const { request } = values.http_action;
  return {
    ...getBodyErrors(request.body),
    ...mergeErrors(
      ROW_LISTS.map(({ key, getRows, duplicateMessage }) =>
        getRowErrors(key, getRows(values), duplicateMessage),
      ),
    ),
  };
}

function getBodyErrors(body: BodyValues): FormErrors {
  if (body.type === "json") {
    return parseJsonBody(body.json).isValid
      ? {}
      : { [BODY_KEY]: t`The body isn't valid JSON.` };
  }
  return {};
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
