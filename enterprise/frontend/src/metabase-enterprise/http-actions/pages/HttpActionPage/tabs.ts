import { match } from "ts-pattern";
import { t } from "ttag";

import * as Urls from "metabase/urls";
import type { WritebackActionId } from "metabase-types/api";

import {
  type HttpActionErrors,
  isErrorKeyIn,
} from "../../hooks/use-http-action-draft";

export type HttpActionPageTab =
  | "definition"
  | "parameters"
  | "response"
  | "test"
  | "used-by";

/** The tab that the optional `:tab` segment of the URL names among `tabs`; undefined for one it doesn't have. */
export function getHttpActionPageTab(
  segment: string | undefined,
  tabs: readonly HttpActionPageTab[],
): HttpActionPageTab | undefined {
  if (segment === undefined) {
    return "definition";
  }
  return tabs.find((tab) => tab !== "definition" && tab === segment);
}

/**
 * The URL of `tab` of the action with `actionId`, or of a new action without it: one from the template `templateRef`
 * names, `provider/template`, or a blank one.
 */
export function getHttpActionPageTabUrl(
  actionId: WritebackActionId | undefined,
  tab: HttpActionPageTab,
  templateRef?: string,
): string {
  if (actionId === undefined && templateRef !== undefined) {
    return tab === "definition"
      ? Urls.newDataStudioHttpActionFromTemplate(templateRef)
      : Urls.newDataStudioHttpActionFromTemplateTab(templateRef, tab);
  }
  if (actionId === undefined) {
    return tab === "definition"
      ? Urls.newDataStudioHttpAction()
      : Urls.newDataStudioHttpActionTab(tab);
  }
  return tab === "definition"
    ? Urls.dataStudioHttpAction(actionId)
    : Urls.dataStudioHttpActionTab(actionId, tab);
}

export function getHttpActionPageTabLabel(tab: HttpActionPageTab): string {
  return match(tab)
    .with("definition", () => t`Definition`)
    .with("parameters", () => t`Parameters`)
    .with("response", () => t`Response`)
    .with("test", () => t`Test`)
    .with("used-by", () => t`Used by`)
    .exhaustive();
}

const TAB_ERROR_PREFIXES: Record<HttpActionPageTab, string[]> = {
  definition: [
    "http_action.request",
    "http_action.secrets",
    "http_action.env",
    "http_action_provider",
  ],
  parameters: ["http_action.parameters"],
  response: ["http_action.response"],
  test: [],
  "used-by": [],
};

export function hasHttpActionPageTabErrors(
  tab: HttpActionPageTab,
  errors: HttpActionErrors,
): boolean {
  return Object.keys(errors).some((key) =>
    TAB_ERROR_PREFIXES[tab].some((prefix) => isErrorKeyIn(key, prefix)),
  );
}
