import _ from "underscore";

import type { HttpRequestEnv } from "metabase-types/api";

/**
 * The defaults that apply to each variable while it isn't set, by name: only for one that every action using it has a
 * default for, such as its template's API root, since an action without one fails instead.
 */
export function getEnvDefaults(envs: HttpRequestEnv[]): Map<string, string[]> {
  return new Map(
    envs.flatMap((env): [string, string[]][] => {
      const defaults = env.used_by.flatMap((usage) =>
        usage.default !== undefined ? [usage.default] : [],
      );
      const hasDefaultForEveryAction =
        defaults.length > 0 && defaults.length === env.used_by.length;
      return hasDefaultForEveryAction ? [[env.name, _.uniq(defaults)]] : [];
    }),
  );
}
