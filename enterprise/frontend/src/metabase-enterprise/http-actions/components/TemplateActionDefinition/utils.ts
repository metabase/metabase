import { match } from "ts-pattern";
import { c, t } from "ttag";
import _ from "underscore";

import type {
  ActionProviderEnvSlot,
  HttpActionListItems,
  HttpActionParameter,
  HttpActionProviderParameter,
  HttpParameterListValue,
  HttpRequestEnv,
} from "metabase-types/api";

import { isErrorKeyIn } from "../../hooks/use-http-action-draft";
import {
  CONFIG_KEY,
  ENV_KEY,
  PARAMETERS_KEY,
  SECRETS_KEY,
  TEMPLATE_KEY,
} from "../../hooks/use-http-provider-action-draft";
import { getUrlWithoutScheme } from "../../utils";
import {
  DEFAULT_MAX_LIST_ITEMS,
  DEFAULT_MAX_STRING_LENGTH,
  type HttpParameterLimitField,
  type HttpParameterLimits,
  getParameterLimits,
} from "../HttpParameterInputs";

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

const OVERRIDE_FIELDS = [
  "required",
  "hidden",
  "default",
  "min",
  "max",
  "max_length",
  "values",
  "min_items",
  "max_items",
] as const;

type OverrideField = (typeof OVERRIDE_FIELDS)[number];
/** The settings that an override changes, of a parameter or of a list's items. */
type OverrideSettings = Pick<HttpActionProviderParameter, OverrideField>;
export type TemplateHints = Partial<Record<OverrideField, string>>;

export function getTemplateSettings(
  parameter: HttpActionParameter,
): OverrideSettings {
  return {
    required: parameter.required ?? false,
    hidden: parameter.hidden ?? false,
    default: parameter.default,
    ...getLimitSettings(parameter),
  };
}

export function getLimitSettings(
  parameter: HttpActionParameter | HttpActionListItems,
): OverrideSettings {
  return {
    ...getParameterLimits(parameter),
    values: parameter.type === "enum" ? parameter.values : undefined,
  };
}

/** "Template: …" for each setting of `override` that changes `template`'s, since its own value hides the template's. */
export function getTemplateHints(
  template: OverrideSettings,
  override: OverrideSettings,
): TemplateHints {
  const changedFields = OVERRIDE_FIELDS.filter(
    (field) =>
      override[field] !== undefined &&
      !_.isEqual(override[field], template[field]),
  );
  return Object.fromEntries(
    changedFields.map((field) => [
      field,
      c("{0} is the template's value of a parameter's setting, such as 50")
        .t`Template: ${formatTemplateSetting(template, field)}`,
    ]),
  );
}

function formatTemplateSetting(
  template: OverrideSettings,
  field: OverrideField,
): string {
  return match(field)
    .with("required", () => (template.required ? t`required` : t`not required`))
    .with("hidden", () => (template.hidden ? t`hidden` : t`not hidden`))
    .with("values", () => template.values?.join(", ") ?? t`none`)
    .with("max_length", () =>
      String(template.max_length ?? DEFAULT_MAX_STRING_LENGTH),
    )
    .with("max_items", () =>
      String(template.max_items ?? DEFAULT_MAX_LIST_ITEMS),
    )
    .with("default", "min", "max", "min_items", (valueField) =>
      formatTemplateValue(template[valueField]),
    )
    .exhaustive();
}

function formatTemplateValue(
  value: HttpActionProviderParameter["default"],
): string {
  if (value === undefined) {
    return t`none`;
  }
  if (typeof value === "boolean") {
    return value ? t`True` : t`False`;
  }
  if (Array.isArray(value)) {
    return value.length > 0 ? value.join(", ") : t`empty list`;
  }
  return String(value);
}

export function getTemplateListDefaultPlaceholder(
  value: Readonly<HttpParameterListValue> | undefined,
): string {
  if (value === undefined) {
    return t`No default`;
  }
  return value.length > 0 ? value.join(", ") : t`Empty list`;
}

/** The template's own limits, which an empty input of the action's leaves as they are. */
export function getLimitPlaceholders(
  limits: HttpParameterLimits,
): Partial<Record<HttpParameterLimitField, string>> {
  return Object.fromEntries(
    Object.entries(limits).flatMap(([field, limit]) =>
      limit !== undefined ? [[field, String(limit)]] : [],
    ),
  );
}
