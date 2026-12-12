import { match } from "ts-pattern";
import { t } from "ttag";

import * as Urls from "metabase/urls";
import type {
  HttpRequestEnv,
  HttpRequestSecret,
  HttpServiceId,
} from "metabase-types/api";

export type HttpRequestValueKind = "secret" | "env";

type HttpRequestValue = HttpRequestSecret | HttpRequestEnv;

export type StoredHttpRequestValue = Extract<HttpRequestValue, { set: true }>;

export type UnsetHttpRequestValue = Extract<HttpRequestValue, { set: false }>;

/** A secret or a variable of a service, which the backend lists stored, or by a name that isn't set. */
export type HttpRequestValueRow<Stored> = {
  /** The name: a stored name never matches a name that isn't set exactly. */
  id: string;
  name: string;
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
 * The rows of `items`, stored secrets or variables and the names that the service or its actions use and that aren't
 * set. Names are unique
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

/**
 * The pages of a kind of value of the service with `serviceId`: its tab of the service's page, a stored value's page,
 * and the page that creates one, named or not.
 */
export function getHttpRequestValueUrls(
  kind: HttpRequestValueKind,
  serviceId: HttpServiceId,
) {
  return match(kind)
    .with("secret", () => ({
      list: Urls.dataStudioServiceSecrets(serviceId),
      page: (id: number, tab?: Urls.DataStudioHttpRequestValueTab) =>
        Urls.dataStudioServiceSecret(serviceId, id, tab),
      create: (name?: string) =>
        Urls.newDataStudioServiceSecret(serviceId, name),
    }))
    .with("env", () => ({
      list: Urls.dataStudioServiceVariables(serviceId),
      page: (id: number, tab?: Urls.DataStudioHttpRequestValueTab) =>
        Urls.dataStudioServiceVariable(serviceId, id, tab),
      create: (name?: string) =>
        Urls.newDataStudioServiceVariable(serviceId, name),
    }))
    .exhaustive();
}

/** What the pages of a kind of value say, its icon, and the list's test id. */
export function getHttpRequestValueCopy(kind: HttpRequestValueKind) {
  return match(kind)
    .with("secret", () => ({
      testId: "http-service-secrets",
      icon: "lock" as const,
      newLabel: t`New secret`,
      emptyMessage: t`No secrets yet`,
      notFoundMessage: t`No secrets found`,
      usage: t`Use it in a header, or in the service URL, as {{secrets.name}}.`,
      created: t`Secret created`,
      updated: t`Secret updated`,
      getCaseClashMessage: (usedName: string, storedName: string) =>
        t`A secret named ${storedName} is set, but names must match exactly, case included. Rename that secret to ${usedName}, or change the service and the actions that use ${usedName} to use ${storedName}.`,
    }))
    .with("env", () => ({
      testId: "http-service-variables",
      icon: "variable" as const,
      newLabel: t`New variable`,
      emptyMessage: t`No variables yet`,
      notFoundMessage: t`No variables found`,
      usage: t`Use it in a request as {{env.name}}.`,
      created: t`Variable created`,
      updated: t`Variable updated`,
      getCaseClashMessage: (usedName: string, storedName: string) =>
        t`A variable named ${storedName} is set, but names must match exactly, case included. Rename that variable to ${usedName}, or change the service and the actions that use ${usedName} to use ${storedName}.`,
    }))
    .exhaustive();
}
