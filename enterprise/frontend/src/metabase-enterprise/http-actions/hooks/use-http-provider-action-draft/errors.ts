import { t } from "ttag";

import type {
  HttpActionCache,
  HttpActionProviderDefinition,
} from "metabase-types/api";

import {
  type HttpActionErrors,
  getCacheTtlMessage,
  getHttpActionNameErrors,
  getNotNumberFields,
} from "../use-http-action-draft";

import type { HttpProviderActionEditorDraft } from "./types";

// the keys of the parts of a template action that errors are about, as the server keys them
export const TEMPLATE_KEY = "http_action_provider.template";
export const CONFIG_KEY = "http_action_provider.config";
export const SECRETS_KEY = "http_action_provider.secrets";
export const ENV_KEY = "http_action_provider.env";
export const PARAMETERS_KEY = "http_action_provider.parameters";
export const CACHE_KEY = "http_action_provider.cache";

/**
 * What a save of `draft` would be refused for that the editor can tell without the server, keyed as the server keys
 * its errors: a name that isn't one, a number field whose text isn't a number, which puts NaN in the draft, and a cache
 * that doesn't lower `templateCache`, the template's.
 */
export function getHttpProviderActionClientErrors(
  draft: HttpProviderActionEditorDraft,
  templateCache: HttpActionCache | undefined,
): HttpActionErrors {
  return {
    ...getHttpActionNameErrors(draft.name),
    ...getNotNumberErrors(draft.definition),
    ...getCacheErrors(draft.definition, templateCache),
  };
}

function getCacheErrors(
  { cache }: HttpActionProviderDefinition,
  templateCache: HttpActionCache | undefined,
): HttpActionErrors {
  // a template that doesn't cache, or isn't known, is the server's to check
  if (typeof cache !== "object" || templateCache === undefined) {
    return {};
  }
  const message = getCacheTtlMessage(
    cache.ttl_seconds,
    templateCache.ttl_seconds,
  );
  return message !== undefined ? { [CACHE_KEY]: message } : {};
}

function getNotNumberErrors({
  config = {},
  parameters = {},
}: HttpActionProviderDefinition): HttpActionErrors {
  const configKeys = getNotNumberFields(config).map(
    (slug) => `${CONFIG_KEY}.${slug}`,
  );
  const parameterKeys = Object.entries(parameters).flatMap(([slug, override]) =>
    getNotNumberFields(override).map(
      (field) => `${PARAMETERS_KEY}.${slug}.${field}`,
    ),
  );
  return Object.fromEntries(
    [...configKeys, ...parameterKeys].map((key): [string, string] => [
      key,
      t`Enter a number.`,
    ]),
  );
}
