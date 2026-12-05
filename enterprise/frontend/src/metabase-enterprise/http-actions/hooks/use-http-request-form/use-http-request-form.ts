import type { HttpAction, HttpRequestAction } from "metabase-types/api";

import { useHttpActionFormState } from "../../components/HttpActionForm";

import { getMissing, getRequestClientErrors } from "./errors";
import type { HttpRequestFormValues } from "./types";
import { toRequestDraft } from "./values";

/** The state of the form of an `http_action`, inside a `FormProvider` that starts with its [[toFormValues]]. */
export function useHttpRequestForm(action: HttpRequestAction | undefined) {
  return useHttpActionFormState<
    HttpRequestFormValues,
    HttpRequestAction["http_action"]
  >({
    action,
    getStored,
    toDraft: toRequestDraft,
    getClientErrors: getRequestClientErrors,
    getMissing,
  });
}

function getStored(action: HttpAction) {
  return action.type === "http_action" ? action.http_action : undefined;
}
