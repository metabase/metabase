import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import {
  PLUGIN_DATA_TESTING,
  PLUGIN_DEPENDENCIES,
  PLUGIN_TRANSFORMS_PYTHON,
} from "metabase/plugins";
import * as Urls from "metabase/urls";
import type { Transform } from "metabase-types/api";

type TransformTabsProps = {
  transform: Transform;
};

export const TransformTabs = ({ transform }: TransformTabsProps) => {
  const tabs = getTabs(transform);
  return <PillTabNavigation tabs={tabs} />;
};

function getTabs({ id, name }: Transform): PillTab[] {
  const inspectUrl = Urls.transformInspect({ id, name });
  const tabs: PillTab[] = [
    {
      label: t`Definition`,
      to: Urls.transform({ id, name }),
    },
    {
      label: t`Run`,
      to: Urls.transformRun({ id, name }),
    },
    {
      label: t`Settings`,
      to: Urls.transformSettings({ id, name }),
    },
    {
      label: t`Indexes`,
      to: Urls.transformIndexes({ id, name }),
    },
  ];

  if (PLUGIN_DATA_TESTING.isEnabled) {
    const testListUrl = Urls.transformTestList({ id, name });
    tabs.push({
      label: t`Tests`,
      to: testListUrl,
      isSelected: (pathname: string) =>
        Urls.stripSlugs(pathname).startsWith(Urls.stripSlugs(testListUrl)),
    });
  }

  if (PLUGIN_TRANSFORMS_PYTHON.shouldShowInspectTab) {
    tabs.push({
      label: t`Inspect`,
      to: inspectUrl,
      isGated: !PLUGIN_TRANSFORMS_PYTHON.isEnabled,
      isSelected: (pathname: string) =>
        Urls.stripSlugs(pathname).startsWith(Urls.stripSlugs(inspectUrl)),
    });
  }

  if (PLUGIN_DEPENDENCIES.isEnabled) {
    tabs.push({
      label: t`Dependencies`,
      to: Urls.transformDependencies({ id, name }),
    });
  }

  return tabs;
}
