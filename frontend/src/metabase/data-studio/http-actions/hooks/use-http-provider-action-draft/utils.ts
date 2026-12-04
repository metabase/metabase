import { t } from "ttag";
import _ from "underscore";

import type {
  ActionProviderTemplate,
  HttpActionProviderDefinition,
  HttpActionProviderParameter,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import type {
  HttpProviderActionEditorDraft,
  HttpProviderConfigDraftValue,
} from "./types";

type BindingKey = "secrets" | "env";

/**
 * `map` with `value` at `key`, or without `key` when `value` is undefined; undefined when that leaves it empty, so that
 * a cleared value doesn't leave an empty map behind.
 */
function setEntry<Value>(
  map: Record<string, Value> | undefined,
  key: string,
  value: Value | undefined,
): Record<string, Value> | undefined {
  const next: Record<string, Value> =
    value === undefined
      ? Object.fromEntries(
          Object.entries(map ?? {}).filter(([other]) => other !== key),
        )
      : { ...map, [key]: value };
  return Object.keys(next).length > 0 ? next : undefined;
}

/** `definition` without the parts an edit has cleared. */
function getDefinedParts(
  definition: HttpActionProviderDefinition,
): HttpActionProviderDefinition {
  return {
    ..._.omit(definition, (value) => value === undefined),
    template: definition.template,
  };
}

export function setConfigValue(
  definition: HttpActionProviderDefinition,
  slug: string,
  value: HttpProviderConfigDraftValue,
): HttpActionProviderDefinition {
  return {
    ...definition,
    config: setEntry(definition.config, slug, value === "" ? undefined : value),
  };
}

/** `definition` with the `slot` of its provider reading `name`; a slot that reads its own name needs no binding. */
export function setBinding(
  definition: HttpActionProviderDefinition,
  key: BindingKey,
  slot: string,
  name: string,
): HttpActionProviderDefinition {
  return {
    ...definition,
    [key]: setEntry(definition[key], slot, name === slot ? undefined : name),
  };
}

export function getBoundName(
  definition: HttpActionProviderDefinition,
  key: BindingKey,
  slot: string,
): string {
  return definition[key]?.[slot] ?? slot;
}

/** `definition` with the override of the parameter `slug` changed by `changes`, a field set to undefined removed. */
export function updateParameterOverride(
  definition: HttpActionProviderDefinition,
  slug: string,
  changes: Partial<HttpActionProviderParameter>,
): HttpActionProviderDefinition {
  const override = _.omit(
    { ...definition.parameters?.[slug], ...changes },
    (value) => value === undefined,
  );
  return {
    ...definition,
    parameters: setEntry(
      definition.parameters,
      slug,
      Object.keys(override).length > 0 ? override : undefined,
    ),
  };
}

/** `value` without its undefined values and its empty objects, which mean what leaving them out means. */
function getMeaning(value: unknown): unknown {
  if (Array.isArray(value) || !isObject(value)) {
    return value;
  }
  const entries = Object.entries(value).flatMap(
    ([key, entry]): [string, unknown][] => {
      const meaning = getMeaning(entry);
      return meaning === undefined ? [] : [[key, meaning]];
    },
  );
  return entries.length > 0 ? Object.fromEntries(entries) : undefined;
}

/** Whether `definition` and `other` mean the same, as an empty map means the same as none. */
export function isSameProviderDefinition(
  definition: HttpActionProviderDefinition,
  other: HttpActionProviderDefinition,
): boolean {
  return _.isEqual(getMeaning(definition), getMeaning(other));
}

/**
 * The `http_action_provider` map that `draft` saves. A part that means what the same part of `stored` means is written
 * as it's stored, because the map is exported to git as it's sent, and a save that rewrote parts it didn't change would
 * conflict with edits made there.
 */
export function getHttpProviderActionDefinition(
  draft: HttpProviderActionEditorDraft,
  stored: HttpActionProviderDefinition | undefined,
): HttpActionProviderDefinition {
  const definition = getDefinedParts(draft.definition);
  if (stored === undefined) {
    return definition;
  }
  const keep = <Key extends keyof HttpActionProviderDefinition>(key: Key) =>
    _.isEqual(getMeaning(definition[key]), getMeaning(stored[key]))
      ? stored[key]
      : definition[key];
  return getDefinedParts({
    template: definition.template,
    config: keep("config"),
    secrets: keep("secrets"),
    env: keep("env"),
    parameters: keep("parameters"),
    timeout_ms: keep("timeout_ms"),
    sign_identity: keep("sign_identity"),
  });
}

/**
 * Why `definition` can't be resolved, saved or tested yet: a required config entry of `template` that has no value
 * and no default. Undefined when none is missing.
 */
export function getMissingConfigMessage(
  definition: HttpActionProviderDefinition,
  template: ActionProviderTemplate,
): string | undefined {
  const missing = (template.config ?? []).find(
    ({ slug, required, default: defaultValue }) =>
      required === true &&
      defaultValue === undefined &&
      definition.config?.[slug] === undefined,
  );
  return missing !== undefined ? t`${missing.name} needs a value.` : undefined;
}
