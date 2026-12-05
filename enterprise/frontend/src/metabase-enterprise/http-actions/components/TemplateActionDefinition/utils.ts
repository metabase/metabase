import { c, t } from "ttag";
import _ from "underscore";

import { getObjectKeys } from "metabase/utils/objects";
import type {
  ActionProviderTemplate,
  HttpActionParameter,
  HttpActionProviderDefinition,
  HttpActionProviderParameter,
  HttpProviderAction,
} from "metabase-types/api";
import { isObject } from "metabase-types/guards";

import type { HttpActionTestParameter } from "../HttpActionTestPanel";
import {
  DEFAULT_MAX_LIST_ITEMS,
  DEFAULT_MAX_STRING_LENGTH,
  getParameterLimits,
} from "../HttpParameterInputs";

// the keys of the parts of a template action, which its Formik paths and the server's errors share
export const DEFINITION_KEY = "http_action_provider";
export const TEMPLATE_KEY = `${DEFINITION_KEY}.template`;
export const CONFIG_KEY = `${DEFINITION_KEY}.config`;
export const PARAMETERS_KEY = `${DEFINITION_KEY}.parameters`;
export const CACHE_KEY = `${DEFINITION_KEY}.cache`;

/** `value` without its undefined values and its empty objects, which mean what leaving them out means. */
export function compact(value: unknown): unknown {
  if (!isObject(value) || Array.isArray(value)) {
    return value;
  }
  const entries = Object.entries(value).flatMap(
    ([key, entry]): [string, unknown][] => {
      const compacted = compact(entry);
      return compacted === undefined ? [] : [[key, compacted]];
    },
  );
  return entries.length > 0 ? Object.fromEntries(entries) : undefined;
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

/** Whether the saved `action` keeps results: a template without a cache keeps none, whatever the action's `cache`. */
export function isActionCaching(
  template: ActionProviderTemplate | undefined,
  action: HttpProviderAction | undefined,
): boolean {
  return (
    template?.response.cache !== undefined &&
    action !== undefined &&
    action.http_action_provider.cache !== false
  );
}

/**
 * The typed parameter of a template as the action's override narrows it, its items too: what the override's default
 * and a test value must fit. Narrowed items keep the template's item type, as an override's items have none.
 */
export function narrowParameter(
  parameter: HttpActionParameter,
  override: HttpActionProviderParameter | undefined,
): HttpActionTestParameter {
  return parameter.type === "list"
    ? {
        ...parameter,
        ...override,
        items: { ...parameter.items, ...override?.items },
      }
    : { ...parameter, ...override };
}

type OverrideField = Exclude<keyof HttpActionProviderParameter, "items">;

/** How a switch reads on and off; a template that leaves one out has it off. */
const SWITCHES: Partial<
  Record<OverrideField, () => [on: string, off: string]>
> = {
  required: () => [t`required`, t`not required`],
  hidden: () => [t`hidden`, t`not hidden`],
};

/** The server's caps, which a limit the template leaves out has. */
const CAPS: Partial<Record<OverrideField, number>> = {
  max_length: DEFAULT_MAX_STRING_LENGTH,
  max_items: DEFAULT_MAX_LIST_ITEMS,
};

/**
 * "Template: …" for each setting of `override` that changes `template`'s, a parameter's or a list's items', since its
 * own value hides the template's.
 */
export function getTemplateHints(
  template: { type: string } & Partial<Record<OverrideField, unknown>>,
  override: HttpActionProviderParameter = {},
): Partial<Record<OverrideField, string>> {
  return Object.fromEntries(
    getObjectKeys(override).flatMap((field) => {
      if (field === "items") {
        return [];
      }
      const value = override[field];
      const templateValue =
        template[field] ?? (SWITCHES[field] !== undefined ? false : undefined);
      if (value === undefined || _.isEqual(value, templateValue)) {
        return [];
      }
      const setting = formatTemplateSetting(
        field,
        templateValue ?? CAPS[field],
      );
      return [
        [
          field,
          c("{0} is the template's value of a parameter's setting, such as 50")
            .t`Template: ${setting}`,
        ],
      ];
    }),
  );
}

function formatTemplateSetting(field: OverrideField, value: unknown): string {
  const switchLabels = SWITCHES[field]?.();
  if (switchLabels !== undefined) {
    return value ? switchLabels[0] : switchLabels[1];
  }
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

/** What an empty Default input of the action's means: the template's default. */
export function getDefaultPlaceholder(
  value: HttpActionParameter["default"],
): string {
  if (value === undefined) {
    return t`No default`;
  }
  if (!Array.isArray(value)) {
    return String(value);
  }
  return value.length > 0 ? value.join(", ") : t`Empty list`;
}

/** The template's own limits, which an empty input of the action's leaves as they are. */
export const getLimitPlaceholders = (
  template: Parameters<typeof getParameterLimits>[0],
) => _.mapObject(_.omit(getParameterLimits(template), _.isUndefined), String);
