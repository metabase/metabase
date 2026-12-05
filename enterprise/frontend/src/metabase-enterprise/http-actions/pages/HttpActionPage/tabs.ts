import { t } from "ttag";

import * as Urls from "metabase/urls";
import type { WritebackActionId } from "metabase-types/api";

import {
  type FormErrors,
  getErrorMessages,
  isErrorKeyIn,
} from "../../components/HttpActionForm";

export type HttpActionPageTab = "definition" | Urls.DataStudioHttpActionTab;

/** The tab that the optional `:tab` segment of the URL names among `tabs`; undefined for one it doesn't have. */
export function getHttpActionPageTab<T extends HttpActionPageTab>(
  segment: string | undefined,
  tabs: readonly T[],
): T | undefined {
  return tabs.find((tab) =>
    segment === undefined
      ? tab === "definition"
      : tab !== "definition" && tab === segment,
  );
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
  const segment = tab === "definition" ? undefined : tab;
  return actionId === undefined
    ? Urls.newDataStudioHttpAction({ templateRef, tab: segment })
    : Urls.dataStudioHttpAction(actionId, segment);
}

type TabInfo = {
  label: () => string;
  /** The keys of the errors its sections show, with those under them. */
  errorPrefixes: readonly string[];
  /** The key of the part it edits: an error about the whole part marks it too, though only the banner shows it. */
  errorRoot?: string;
};

const REQUEST_KEY = "http_action.request";
const RESPONSE_KEY = "http_action.response";

const TABS: Record<HttpActionPageTab, TabInfo> = {
  definition: {
    label: () => t`Definition`,
    errorRoot: REQUEST_KEY,
    errorPrefixes: [
      `${REQUEST_KEY}.method`,
      `${REQUEST_KEY}.url`,
      `${REQUEST_KEY}.query`,
      `${REQUEST_KEY}.headers`,
      `${REQUEST_KEY}.body`,
      `${REQUEST_KEY}.timeout_ms`,
      `${REQUEST_KEY}.sign_identity`,
      "http_action.secrets",
      "http_action.env",
      "http_action_provider",
    ],
  },
  parameters: {
    label: () => t`Parameters`,
    errorPrefixes: ["http_action.parameters"],
  },
  response: {
    label: () => t`Response`,
    errorRoot: RESPONSE_KEY,
    errorPrefixes: [
      `${RESPONSE_KEY}.success_status`,
      `${RESPONSE_KEY}.error_message`,
      `${RESPONSE_KEY}.failure_when`,
      `${RESPONSE_KEY}.result`,
      `${RESPONSE_KEY}.cache`,
    ],
  },
  test: { label: () => t`Test`, errorPrefixes: [] },
  "used-by": { label: () => t`Used by`, errorPrefixes: [] },
};

export function getHttpActionPageTabLabel(tab: HttpActionPageTab): string {
  return TABS[tab].label();
}

export function hasHttpActionPageTabErrors(
  tab: HttpActionPageTab,
  errors: FormErrors,
): boolean {
  const { errorPrefixes, errorRoot } = TABS[tab];
  const prefixes =
    errorRoot === undefined ? errorPrefixes : [errorRoot, ...errorPrefixes];
  return Object.keys(errors).some((key) =>
    prefixes.some((prefix) => isErrorKeyIn(key, prefix)),
  );
}

/** The messages of `errors` that neither the header nor a tab shows, such as one about the whole request. */
export function getUnplacedErrorMessages(errors: FormErrors): string[] {
  return getErrorMessages(errors, "", {
    except: [
      "name",
      ...Object.values(TABS).flatMap(({ errorPrefixes }) => errorPrefixes),
    ],
  });
}
