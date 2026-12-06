import type { HttpRequestAction } from "metabase-types/api";

import { useHttpActionFormState } from "../../components/HttpActionForm";

import { getMissingRequestMessage, getRequestClientErrors } from "./errors";
import type { HttpRequestFormValues } from "./types";
import { buildDefinition } from "./values";

/** The state of the form of an `http_action`, inside a `FormProvider` that starts with its [[toFormValues]]. */
export function useHttpRequestForm(action: HttpRequestAction | undefined) {
  return useHttpActionFormState<
    HttpRequestFormValues,
    HttpRequestAction["http_action"]
  >({
    action,
    getStored: (saved) =>
      saved.type === "http_action" ? saved.http_action : undefined,
    build: buildDefinition,
    toDraft: (http_action) => ({ type: "http_action", http_action }),
    getClientErrors: getRequestClientErrors,
    getMissingTest: getMissingRequestMessage,
  });
}
