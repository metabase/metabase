import type {
  ActionProviderTemplate,
  HttpActionProviderDefinition,
  HttpProviderAction,
} from "metabase-types/api";

import { useHttpActionFormState } from "../HttpActionForm";

import { compact, getMissingConfigMessage } from "./utils";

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
    build: buildTemplateDefinition,
    toDraft: (http_action_provider) => ({
      type: "http_action_provider",
      http_action_provider,
    }),
    getMissingTest: ({ http_action_provider }) =>
      template !== undefined
        ? getMissingConfigMessage(http_action_provider, template)
        : undefined,
    // an unchanged action resolves too, to show its request
    resolveUnchanged: template !== undefined,
  });
}

/** The definition of `values` without what an edit cleared, which means what leaving it out means. */
export function buildTemplateDefinition({
  http_action_provider,
}: TemplateActionFormValues): HttpActionProviderDefinition {
  // only what means the same as leaving it out is dropped, and the template is a string, so the shape stays
  return compact(http_action_provider) as HttpActionProviderDefinition;
}
