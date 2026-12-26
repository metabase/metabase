import { useMemo } from "react";
import { t } from "ttag";

import { useGetMetricQuery } from "metabase/api/metric";
import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import type { MetricUrls } from "metabase/common/metrics/types";
import {
  getUserIsAdmin,
  getUserIsEntitledAnalyst,
} from "metabase/current-user";
import { useMetadataProvider } from "metabase/metadata-store";
import { isNumericMetric } from "metabase/metrics/utils/validation";
import { PLUGIN_DATA_TESTING, PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { useSelector } from "metabase/redux";
import * as Lib from "metabase-lib";
import type { Card } from "metabase-types/api";

interface MetricTabsProps {
  card: Card;
  urls: MetricUrls;
}

export function MetricTabs({ card, urls }: MetricTabsProps) {
  const metadataProvider = useMetadataProvider(card.dataset_query.database);
  const { data: metric } = useGetMetricQuery(card.id);
  const hasDimensions =
    metric?.dimensions != null && metric.dimensions.length > 0;
  const canSeeDependencies = useSelector(
    (state) => getUserIsAdmin(state) || getUserIsEntitledAnalyst(state),
  );
  const query = useMemo(
    () => Lib.fromJsQuery(metadataProvider, card.dataset_query),
    [card, metadataProvider],
  );
  const tabs = useMemo(
    () => getTabs(card, query, urls, hasDimensions, canSeeDependencies),
    [card, query, urls, hasDimensions, canSeeDependencies],
  );
  return <PillTabNavigation tabs={tabs} />;
}

function getTabs(
  card: Card,
  query: Lib.Query,
  urls: MetricUrls,
  hasDimensions: boolean,
  canSeeDependencies: boolean,
): PillTab[] {
  const aboutUrl = urls.about(card);
  const tabs: PillTab[] = [
    {
      label: t`About`,
      to: aboutUrl,
    },
  ];

  const queryInfo = Lib.queryDisplayInfo(query);

  if (queryInfo.isEditable) {
    if (isNumericMetric(card) && hasDimensions) {
      tabs.push({
        label: t`Overview`,
        to: urls.overview(card),
      });
    }

    tabs.push({
      label: t`Definition`,
      to: urls.query(card),
    });

    tabs.push({
      label: t`Dimensions`,
      to: urls.dimensions(card),
    });
  }

  if (PLUGIN_DATA_TESTING.isEnabled && urls.tests) {
    tabs.push({
      label: t`Tests`,
      to: urls.tests(card),
    });
  }

  if (PLUGIN_DEPENDENCIES.isEnabled && canSeeDependencies) {
    tabs.push({
      label: t`Dependencies`,
      to: urls.dependencies(card),
    });
  }

  tabs.push({
    label: t`History`,
    to: urls.history(card),
  });

  return tabs;
}
