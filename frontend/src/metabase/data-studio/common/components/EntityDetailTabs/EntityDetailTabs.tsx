import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import { PLUGIN_DATA_TESTING, PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { useLocation } from "metabase/router";
import * as Urls from "metabase/urls";

export type EntityDetailTabUrls = {
  definition: string;
  revisions: string;
  dependencies: string;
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
    {
      label: t`Revision history`,
      to: urls.revisions,
      isSelected: Urls.stripSlugs(location.pathname).startsWith(
        Urls.stripSlugs(urls.revisions),
      ),
    },
  ];

  if (PLUGIN_DATA_TESTING.isEnabled && urls.tests) {
    tabs.push({
      label: t`Tests`,
      to: urls.tests,
      isSelected: Urls.stripSlugs(location.pathname).startsWith(
        Urls.stripSlugs(urls.tests),
      ),
    });
  }

  if (PLUGIN_DEPENDENCIES.isEnabled) {
    tabs.push({
      label: t`Dependencies`,
      to: urls.dependencies,
      isSelected: Urls.stripSlugs(location.pathname).startsWith(
        Urls.stripSlugs(urls.dependencies),
      ),
    });
  }

  return <PillTabNavigation tabs={tabs} />;
}
