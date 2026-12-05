import { t } from "ttag";

import type { ActionTestResult } from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import type { HttpResponseDraft } from "../../hooks/use-http-action-draft";
import { parseJsonBody } from "../../utils";

const ERRORS_FIELD_NAME = "errors";

export type ResponsePathKey = string | number;

export type ResponseContainer = Record<string, unknown> | unknown[];

export type PickableResponse =
  | { type: "fields"; container: ResponseContainer }
  | { type: "none"; message: string };

/** The JSON object or list of the response of `run` to pick fields from, or why there's none. */
export function getPickableResponse(
  run: ActionTestResult | undefined,
): PickableResponse {
  if (run === undefined) {
    return {
      type: "none",
      message: t`Send a test on the Test tab to pick a field of its JSON response.`,
    };
  }
  if (run.response === undefined) {
    return { type: "none", message: t`The last test got no response.` };
  }
  if (run.response.truncated) {
    return {
      type: "none",
      message: t`The last test response was cut at 1 MB, so it can't be read as JSON.`,
    };
  }
  const parsed = parseJsonBody(run.response.body);
  return parsed.isValid && isObject(parsed.content)
    ? { type: "fields", container: parsed.content }
    : {
        type: "none",
        message: t`The last test response isn't a JSON object or list.`,
      };
}

const IDENTIFIER = /^[A-Za-z_$][A-Za-z0-9_$]*$/;

/**
 * The response path of `keys` in the grammar the backend reads (`metabase-enterprise.http-request.path`): `a.b`, `a[0]`, and
 * `a['x.y']` for a key that isn't an identifier, with `\` and `'` escaped by a backslash.
 */
export function formatResponsePath(keys: readonly ResponsePathKey[]): string {
  return keys
    .map((key, index) => {
      if (typeof key === "number") {
        return `[${key}]`;
      }
      if (IDENTIFIER.test(key)) {
        return index === 0 ? key : `.${key}`;
      }
      return `['${key.replace(/[\\']/g, "\\$&")}']`;
    })
    .join("");
}

/**
 * `response` as a GraphQL action that takes partial data has it: failing only when no data came, with the response's
 * `errors` as a result field, so the app sees what failed, unless a field of that name is there already.
 */
export function acceptPartialData(
  response: HttpResponseDraft,
): HttpResponseDraft {
  const hasErrorsField = response.result.some(
    ({ name }) => name.trim() === ERRORS_FIELD_NAME,
  );
  return {
    ...response,
    failureWhen: [{ path: "data", kind: "absent", value: "" }],
    result: hasErrorsField
      ? response.result
      : [
          ...response.result,
          {
            name: ERRORS_FIELD_NAME,
            path: ERRORS_FIELD_NAME,
            type: "json",
            values: [],
          },
        ],
  };
}

const CACHE_CONTROL_HEADER = "cache-control";
const OVERRIDDEN_DIRECTIVES = ["no-store", "private"];
const MAX_AGE_DIRECTIVE = /^max-age\s*=\s*"?(\d+)"?$/i;

/**
 * The directive of the `Cache-Control` header of `run`'s response that a result cache of `ttlSeconds` overrides, as it's
 * written: `no-store`, `private`, or a `max-age` below the seconds. Undefined when the header has none.
 */
export function getOverriddenCacheDirective(
  run: ActionTestResult | undefined,
  ttlSeconds: number,
): string | undefined {
  const header = Object.entries(run?.response?.headers ?? {}).find(
    ([name]) => name.toLowerCase() === CACHE_CONTROL_HEADER,
  )?.[1];
  const values = Array.isArray(header) ? header : [header];
  const directives = values
    .flatMap((value) => (typeof value === "string" ? value.split(",") : []))
    .map((directive) => directive.trim());
  return directives.find((directive) => {
    const name = directive.split("=")[0].trim().toLowerCase();
    const maxAge = MAX_AGE_DIRECTIVE.exec(directive);
    return (
      OVERRIDDEN_DIRECTIVES.includes(name) ||
      (maxAge !== null && Number(maxAge[1]) < ttlSeconds)
    );
  });
}
