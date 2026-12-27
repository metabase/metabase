import { t } from "ttag";

import { useHasTokenFeature } from "metabase/common/hooks";
import { getUserIsAdmin } from "metabase/current-user";
import { useSelector } from "metabase/redux";
import { useSetting } from "metabase/settings";

import type { DataStudioSetting } from "../../types";

export function useDataStudioSettings(): DataStudioSetting[] {
  const isAdmin = useSelector(getUserIsAdmin);
  const isTransformsSetupComplete = useSetting("transforms-setup-complete");
  const areTransformsEnabled = useSetting("transforms-enabled");
  const hasTransformTableRemapping = useHasTokenFeature(
    "transform-table-remapping",
  );
  const isTransformTableRemappingEnabled = useSetting(
    "transform-table-remapping-enabled",
  );

  const settings: DataStudioSetting[] = [];

  if (isAdmin && isTransformsSetupComplete) {
    settings.push({
      key: "transforms-enabled",
      value: areTransformsEnabled,
      name: t`Transforms`,
      description: t`When enabled, data analysts and admins can write, schedule and run transforms.
Disabling this feature will hide all transform features, prevent transform editing or creation, and prevent any new runs.`,
    });
  }

  if (isAdmin && hasTransformTableRemapping) {
    settings.push({
      key: "transform-table-remapping-enabled",
      value: isTransformTableRemappingEnabled ?? false,
      name: t`Transform table remapping`,
      description: t`Only for development instances and CI. On any other instance, leave this off and run transforms in a worktree, where table remapping is always on.
While this setting is on, each transform that runs writes to a replacement for its target table, and everyone's queries that read the target table read the replacement. A transform can run only if table remapping is turned on, and a schema for replacement tables is chosen, in the settings of its target database.`,
    });
  }

  return settings;
}
