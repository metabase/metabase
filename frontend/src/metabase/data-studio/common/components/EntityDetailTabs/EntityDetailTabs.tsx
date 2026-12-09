import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import { PLUGIN_DATA_TESTING, PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { useLocation } from "metabase/router";

/** The URL of each tab; a tab without one isn't shown, such as Dependencies before the entity is saved. */
export type EntityDetailTabUrls = {
  definition: string;
  revisions?: string;
  dependencies?: string;
  tests?: string;
};

type EntityDetailTabsProps = {
  urls: EntityDetailTabUrls;
};

export function EntityDetailTabs({ urls }: EntityDetailTabsProps) {
  const location = useLocation();

  const tabs: PillTab[] = [
    {
      label: t`Definition`,
      to: urls.definition,
    },
  ];

  if (urls.revisions) {
    tabs.push({
      label: t`Revision history`,
      to: urls.revisions,
      isSelected: location.pathname.startsWith(urls.revisions),
    });
  }

  if (PLUGIN_DATA_TESTING.isEnabled && urls.tests) {
    tabs.push({
      label: t`Tests`,
      to: urls.tests,
      isSelected: location.pathname.startsWith(urls.tests),
    });
  }

  if (PLUGIN_DEPENDENCIES.isEnabled && urls.dependencies) {
    tabs.push({
      label: t`Dependencies`,
      to: urls.dependencies,
      isSelected: location.pathname.startsWith(urls.dependencies),
    });
  }

  return <PillTabNavigation tabs={tabs} />;
}
