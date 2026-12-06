import { t } from "ttag";

import { isObject } from "metabase-types/guards";

/**
 * Messages by key. The server keys a refused save or resolve by the path of the part it is about
 * (`http_action.request.url`), and a field's Formik path is that key wherever the part is edited as it's stored. A
 * client check keys its message the same way, or by the form path of a part that is edited in a shape of its own.
 */
export type FormErrors = Partial<Record<string, string>>;

/** The messages by key of the `errors` map in the body of `error`, a refused save or resolve; empty when it has none. */
export function getSaveErrors(error: unknown): FormErrors {
  const errors =
    isObject(error) && isObject(error.data) ? error.data.errors : undefined;
  if (!isObject(errors)) {
    return {};
  }
  return Object.fromEntries(
    Object.entries(errors).flatMap(([key, message]): [string, string][] =>
      typeof message === "string" ? [[key, message]] : [],
    ),
  );
}

/**
 * "Enter a number." at the path of each NaN in `value`, which is at `path`: what a number input holds while its text
 * isn't a number, such as `-`. No server sees such a value, so only the client can say it.
 */
export function getNotNumberErrors(value: unknown, path: string): FormErrors {
  if (typeof value === "number") {
    return Number.isNaN(value) ? { [path]: t`Enter a number.` } : {};
  }
  if (Array.isArray(value)) {
    return mergeErrors(
      value.map((item, index) => getNotNumberErrors(item, `${path}[${index}]`)),
    );
  }
  if (isObject(value)) {
    return mergeErrors(
      Object.entries(value).map(([key, item]) =>
        getNotNumberErrors(item, path === "" ? key : `${path}.${key}`),
      ),
    );
  }
  return {};
}

/** One map of the messages of all `errorMaps`; a key in several maps keeps the last one's message. */
export function mergeErrors(errorMaps: FormErrors[]): FormErrors {
  return errorMaps.reduce<FormErrors>(
    (merged, errors) => ({ ...merged, ...errors }),
    {},
  );
}

export function getFirstError(errors: FormErrors): string | undefined {
  return Object.values(errors).find((message) => message !== undefined);
}

/** Why an action named `name` can't be saved: a blank name. Undefined for any other name. */
export function getMissingNameMessage(name: string): string | undefined {
  return name.trim() === "" ? t`The action needs a name.` : undefined;
}
