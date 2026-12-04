import { t } from "ttag";

import type {
  ActionProviderTemplate,
  HttpActionCache,
  HttpActionProviderDefinition,
} from "metabase-types/api";

import { getListValueError } from "../../utils";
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
 * its errors: a name that isn't one, a number field whose text isn't a number, which puts NaN in the draft, a list
 * default with an item that isn't of `template`'s item type, and a cache that doesn't lower the template's. `template`
 * is undefined while it isn't known.
 */
export function getHttpProviderActionClientErrors(
  draft: Readonly<HttpProviderActionEditorDraft>,
  template: Readonly<ActionProviderTemplate> | undefined,
): HttpActionErrors {
  return {
    ...getHttpActionNameErrors(draft.name),
    ...getNotNumberErrors(draft.definition),
    ...getListDefaultErrors(draft.definition, template),
    ...getCacheErrors(draft.definition, template?.response.cache),
  };
}

function getListDefaultErrors(
  { parameters = {} }: Readonly<HttpActionProviderDefinition>,
  template: Readonly<ActionProviderTemplate> | undefined,
): HttpActionErrors {
  // a parameter the template lacks, or a template that isn't known, is the server's to check
  const templateParameters = template?.parameters ?? [];
  return Object.fromEntries(
    Object.entries(parameters).flatMap(
      ([slug, override]): [string, string][] => {
        const parameter = templateParameters.find(
          (other) => other.slug === slug,
        );
        const message =
          parameter?.type === "list" && Array.isArray(override.default)
            ? getListValueError(parameter.items.type, override.default)
            : undefined;
        return message !== undefined
          ? [[`${PARAMETERS_KEY}.${slug}.default`, message]]
          : [];
      },
    ),
  );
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
    [
      ...getNotNumberFields(override),
      ...getNotNumberFields(override.items ?? {}).map(
        (field) => `items.${field}`,
      ),
    ].map((field) => `${PARAMETERS_KEY}.${slug}.${field}`),
  );
  return Object.fromEntries(
    [...configKeys, ...parameterKeys].map((key): [string, string] => [
      key,
      t`Enter a number.`,
    ]),
  );
}
