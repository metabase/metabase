import { t } from "ttag";

import type { ActionProviderEnvSlot, HttpRequestEnv } from "metabase-types/api";

import {
  type HttpActionErrors,
  isErrorKeyIn,
} from "../../hooks/use-http-action-draft";
import {
  CONFIG_KEY,
  ENV_KEY,
  PARAMETERS_KEY,
  SECRETS_KEY,
  TEMPLATE_KEY,
} from "../../hooks/use-http-provider-action-draft";
import { getUrlWithoutScheme } from "../../utils";

const PLACED_KEYS = [
  TEMPLATE_KEY,
  CONFIG_KEY,
  SECRETS_KEY,
  ENV_KEY,
  PARAMETERS_KEY,
];

/** Whether a section of the definition shows the error under `key`; the resolved request shows the others. */
export function isPlacedErrorKey(key: string): boolean {
  return PLACED_KEYS.some((prefix) => isErrorKeyIn(key, prefix));
}

/** `errors` without the ones at `keys`, which their fields show, so that a section can list the rest. */
export function getErrorsBesides(
  errors: HttpActionErrors,
  keys: string[],
): HttpActionErrors {
  return Object.fromEntries(
    Object.entries(errors).filter(([key]) => !keys.includes(key)),
  );
}

/**
 * The value an env slot reads from `name`, the variable it's bound to, without its scheme, as an API root reads most
 * clearly: the one this instance has set, else the slot's default, which applies whatever the binding, else "Not set".
 * Undefined while the variables load.
 */
export function getEnvValueInUse(
  slot: ActionProviderEnvSlot,
  name: string,
  envs: HttpRequestEnv[] | undefined,
): string | undefined {
  if (envs === undefined) {
    return undefined;
  }
  const env = envs.find((other) => other.name === name);
  if (env?.set) {
    return getUrlWithoutScheme(env.value);
  }
  return slot.default !== undefined
    ? t`${getUrlWithoutScheme(slot.default)} (default)`
    : t`Not set`;
}
