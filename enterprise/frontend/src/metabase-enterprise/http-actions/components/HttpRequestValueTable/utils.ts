import { match } from "ts-pattern";
import { t } from "ttag";

import type {
  HttpRequestEnv,
  HttpRequestSecret,
  HttpRequestUsage,
} from "metabase-types/api";

export type HttpRequestValueKind = "secret" | "env";

type HttpRequestValue = HttpRequestSecret | HttpRequestEnv;

export type StoredHttpRequestValue = Extract<HttpRequestValue, { set: true }>;

export type UnsetHttpRequestValue = Extract<HttpRequestValue, { set: false }>;

/** A secret or a variable, which the backend lists stored, or by a name that actions use and that isn't set. */
export type HttpRequestValueRow<Stored> = {
  /** The name: a stored name never matches a name that isn't set exactly. */
  id: string;
  name: string;
  usedBy: HttpRequestUsage[];
  /** Undefined for a name that isn't set. */
  stored: Stored | undefined;
  /** For a name that isn't set, a stored name that differs from it only in case. */
  caseClashName: string | undefined;
};

function isStored<Stored extends StoredHttpRequestValue>(
  item: Stored | UnsetHttpRequestValue,
): item is Stored {
  return item.set;
}

/**
 * The rows of `items`, stored secrets or variables and the names that actions use and that aren't set. Names are unique
 * ignoring case but matched exactly, so a name that isn't set can differ only in case from a stored one, which then
 * can't be created.
 */
export function getHttpRequestValueRows<Stored extends StoredHttpRequestValue>(
  items: (Stored | UnsetHttpRequestValue)[],
): HttpRequestValueRow<Stored>[] {
  const stored = items.filter(isStored);
  return items.map((item) => ({
    id: item.name,
    name: item.name,
    usedBy: item.used_by,
    stored: isStored(item) ? item : undefined,
    caseClashName: isStored(item)
      ? undefined
      : stored.find(
          (other) => other.name.toLowerCase() === item.name.toLowerCase(),
        )?.name,
  }));
}

/** The names of `items`, secrets or variables, that this instance has set; undefined while they load. */
export function getSetNames(
  items: readonly { name: string; set: boolean }[] | undefined,
): ReadonlySet<string> | undefined {
  return items === undefined
    ? undefined
    : new Set(items.filter((item) => item.set).map(({ name }) => name));
}

/** What the list page and the modals of a kind of value say, and the page's test id. */
export function getHttpRequestValueCopy(kind: HttpRequestValueKind) {
  return match(kind)
    .with("secret", () => ({
      testId: "http-action-secrets-page",
      pageTitle: t`Secrets`,
      newLabel: t`New secret`,
      emptyMessage: t`No secrets yet`,
      notFoundMessage: t`No secrets found`,
      createTitle: t`Create secret`,
      editTitle: t`Edit secret`,
      usage: t`Use it in a request as {{secrets.name}}.`,
      created: t`Secret created`,
      updated: t`Secret updated`,
      getCaseClashMessage: (usedName: string, storedName: string) =>
        t`A secret named ${storedName} is set, but names must match exactly, case included. Rename that secret to ${usedName}, or change the actions that use ${usedName} to use ${storedName}.`,
    }))
    .with("env", () => ({
      testId: "http-action-variables-page",
      pageTitle: t`Variables`,
      newLabel: t`New variable`,
      emptyMessage: t`No variables yet`,
      notFoundMessage: t`No variables found`,
      createTitle: t`Create variable`,
      editTitle: t`Edit variable`,
      usage: t`Use it in a request as {{env.name}}.`,
      created: t`Variable created`,
      updated: t`Variable updated`,
      getCaseClashMessage: (usedName: string, storedName: string) =>
        t`A variable named ${storedName} is set, but names must match exactly, case included. Rename that variable to ${usedName}, or change the actions that use ${usedName} to use ${storedName}.`,
    }))
    .exhaustive();
}
