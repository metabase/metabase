import type {
  ActionProviderTemplate,
  HttpActionDraft,
  HttpActionProviderDefinition,
  HttpProviderAction,
} from "metabase-types/api";

import {
  getHttpActionNameErrors,
  getMissingNameMessage,
  keepStored,
} from "../../hooks/use-http-request-form";
import {
  type FormErrors,
  getNotNumberErrors,
  useHttpActionFormState,
} from "../HttpActionForm";

import { DEFINITION_KEY, compact, getMissingConfigMessage } from "./utils";

/** A template action's values: its name and its definition as it's stored. */
export type TemplateActionFormValues = {
  name: string;
  http_action_provider: HttpActionProviderDefinition;
};

/**
 * The state of the form of an `http_action_provider`. `template` is undefined while it loads, and for one this instance
 * doesn't have, which has nothing to edit.
 */
export function useTemplateActionForm(
  action: HttpProviderAction | undefined,
  template: ActionProviderTemplate | undefined,
) {
  return useHttpActionFormState<
    TemplateActionFormValues,
    HttpActionProviderDefinition
  >({
    action,
    getStored: (saved) =>
      saved.type === "http_action_provider"
        ? saved.http_action_provider
        : undefined,
    toDraft: toTemplateActionDraft,
    getClientErrors,
    getMissing: ({ name, http_action_provider }) => {
      const test =
        template !== undefined
          ? getMissingConfigMessage(http_action_provider, template)
          : undefined;
      return { save: getMissingNameMessage(name) ?? test, test };
    },
    // an unchanged action resolves too, to show its request
    resolveUnchanged: template !== undefined,
  });
}

/**
 * The definition without what an edit cleared, and with each part that means what the saved one means as it's stored,
 * since the definition is exported to git as it's sent.
 */
export function toTemplateActionDraft(
  values: TemplateActionFormValues,
  savedValues: TemplateActionFormValues,
  stored: HttpActionProviderDefinition | undefined,
): HttpActionDraft {
  const built = compact(values.http_action_provider);
  const definition =
    stored !== undefined
      ? keepStored(built, compact(savedValues.http_action_provider), stored)
      : built;
  return {
    type: "http_action_provider",
    // only what means the same as leaving it out is dropped, and the template is a string, so the shape stays
    http_action_provider: definition as HttpActionProviderDefinition,
  };
}

function getClientErrors({
  name,
  http_action_provider,
}: TemplateActionFormValues): FormErrors {
  return {
    ...getHttpActionNameErrors(name),
    ...getNotNumberErrors(http_action_provider, DEFINITION_KEY),
  };
}
