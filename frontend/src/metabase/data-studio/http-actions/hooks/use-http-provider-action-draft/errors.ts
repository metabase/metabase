import { t } from "ttag";

import type { HttpActionProviderDefinition } from "metabase-types/api";

import {
  type HttpActionErrors,
  getHttpActionNameErrors,
} from "../use-http-action-draft";

import type { HttpProviderActionEditorDraft } from "./types";

// the keys of the parts of a template action that errors are about, as the server keys them
export const TEMPLATE_KEY = "http_action_provider.template";
export const CONFIG_KEY = "http_action_provider.config";
export const SECRETS_KEY = "http_action_provider.secrets";
export const ENV_KEY = "http_action_provider.env";
export const PARAMETERS_KEY = "http_action_provider.parameters";

/**
 * What a save of `draft` would be refused for that the editor can tell without the server, keyed as the server keys
 * its errors: a name that isn't one, and a number field whose text isn't a number, which puts NaN in the draft.
 */
export function getHttpProviderActionClientErrors(
  draft: HttpProviderActionEditorDraft,
): HttpActionErrors {
  return {
    ...getHttpActionNameErrors(draft.name),
    ...getNotNumberErrors(draft.definition),
  };
}

function getNotNumberErrors({
  config = {},
  parameters = {},
}: HttpActionProviderDefinition): HttpActionErrors {
  const configKeys = Object.entries(config).flatMap(([slug, value]) =>
    isNotNumber(value) ? [`${CONFIG_KEY}.${slug}`] : [],
  );
  const parameterKeys = Object.entries(parameters).flatMap(([slug, override]) =>
    Object.entries(override).flatMap(([field, value]) =>
      isNotNumber(value) ? [`${PARAMETERS_KEY}.${slug}.${field}`] : [],
    ),
  );
  return Object.fromEntries(
    [...configKeys, ...parameterKeys].map((key): [string, string] => [
      key,
      t`Enter a number.`,
    ]),
  );
}

function isNotNumber(value: unknown): boolean {
  return typeof value === "number" && Number.isNaN(value);
}
