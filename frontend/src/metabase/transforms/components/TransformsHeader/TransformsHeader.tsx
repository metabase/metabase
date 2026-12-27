import { memo } from "react";
import { t } from "ttag";

import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { PLUGIN_TABLE_REMAPPING } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import * as Urls from "metabase/urls";

import {
  isTransformsJobsRoute,
  isTransformsMainRoute,
  isTransformsRunsRoute,
  isTransformsTableRemappingsRoute,
} from "./utils";

type TransformsHeaderProps = {
  showTabs?: boolean;
};

export const TransformsHeader = memo(function TransformsHeader({
  showTabs = true,
}: TransformsHeaderProps) {
  const canAccessTableRemappings = useSelector(
    PLUGIN_TABLE_REMAPPING.canAccessTableRemappings,
  );
  const tabs: PillTab[] = [
    {
      label: t`Transforms`,
      to: Urls.transformList(),
      icon: "transform",
      isSelected: isTransformsMainRoute,
    },
    {
      label: t`Jobs`,
      to: Urls.transformJobList(),
      icon: "clock",
      isSelected: isTransformsJobsRoute,
    },
    {
      label: t`Runs`,
      to: Urls.transformGraphRunList(),
      icon: "play_outlined",
      isSelected: isTransformsRunsRoute,
    },
    ...(canAccessTableRemappings
      ? [
          {
            label: t`Table remapping`,
            to: Urls.tableRemappingList(),
            icon: "table2" as const,
            isSelected: isTransformsTableRemappingsRoute,
          },
        ]
      : []),
  ];

  return (
    <PaneHeader
      data-testid="transforms-section-header"
      breadcrumbs={
        <DataStudioBreadcrumbs>{t`Data transformation`}</DataStudioBreadcrumbs>
      }
      tabs={showTabs ? <PillTabNavigation tabs={tabs} /> : undefined}
      py={0}
      mb="lg"
    />
  );
});
