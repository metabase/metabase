import { useMemo } from "react";
import { t } from "ttag";

import { useGetMetricQuery } from "metabase/api/metric";
import {
  type PillTab,
  PillTabNavigation,
} from "metabase/common/components/PillTabNavigation";
import {
  isTabReworkVariant,
  isV8OnePagerVariant,
  isV8Variant,
  useDefinitionVariant,
  useDimensionVariant,
  useMainAppVariant,
} from "metabase/common/metrics/definition-prototype";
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
  // The Columns stitching prototype matches dimensions inside the Definition.
  const dimensionVariant = useDimensionVariant();
  const definitionVariant = useDefinitionVariant();
  // Prototype: V7 and V7 tab rework drop About and Overview, Definition first.
  const isTabRework =
    urls.hasDefinitionPrototypes === true &&
    isTabReworkVariant(definitionVariant);
  const showDimensions =
    definitionVariant !== "extended-mapping" ||
    dimensionVariant !== "none" ||
    !urls.hasDefinitionPrototypes;
  // Prototype: Iteration 6 in the main app, as a non-admin sees it.
  const mainAppVariant = useMainAppVariant();
  const isNonAdminPrototype =
    !urls.hasDefinitionPrototypes && mainAppVariant === "v6-non-admin";
  // Prototype: Iteration 7 in the main app: Overview (About folded into the
  // Definition) and the Metric tree, nothing else.
  const isV7NonAdmin =
    !urls.hasDefinitionPrototypes && mainAppVariant === "v7-non-admin";
  // Prototype: Iterations 8 and 9 in the main app: Definition, Overview, Metric tree.
  const isV8NonAdmin =
    !urls.hasDefinitionPrototypes &&
    (mainAppVariant === "v8-non-admin" || mainAppVariant === "v9-non-admin");
  // Prototype: V8 no sidebar is one page, with its own menu on the left.
  const isV8NoSidebar =
    !urls.hasDefinitionPrototypes && isV8OnePagerVariant(mainAppVariant);
  // Prototype: V8 revised about: About (Definition and At a glance), Overview, Metric tree.
  const isV8RevisedAbout =
    !urls.hasDefinitionPrototypes && mainAppVariant === "v8-revised-about";
  const tabUrls = useMemo(
    () =>
      isNonAdminPrototype
        ? {
            ...urls,
            metricTree: (cardId: Card["id"]) => `/metric/${cardId}/metric-tree`,
          }
        : urls,
    [urls, isNonAdminPrototype],
  );
  const query = useMemo(
    () => Lib.fromJsQuery(metadataProvider, card.dataset_query),
    [card, metadataProvider],
  );
  const tabs = useMemo(
    () =>
      isV8NonAdmin || isV8RevisedAbout
        ? getV8NonAdminTabs(
            card,
            tabUrls,
            isV8RevisedAbout ? t`About` : undefined,
          )
        : isV7NonAdmin
          ? getV7NonAdminTabs(card, tabUrls)
          : isTabRework
            ? getTabReworkTabs(
                card,
                tabUrls,
                canSeeDependencies,
                isV8Variant(definitionVariant),
              )
            : getTabs(
                card,
                query,
                tabUrls,
                hasDimensions,
                canSeeDependencies,
                showDimensions,
                !isNonAdminPrototype,
              ),
    [
      card,
      query,
      tabUrls,
      hasDimensions,
      canSeeDependencies,
      showDimensions,
      isNonAdminPrototype,
      isTabRework,
      isV7NonAdmin,
      isV8NonAdmin,
      isV8RevisedAbout,
      definitionVariant,
    ],
  );
  return isV8NoSidebar ? null : <PillTabNavigation tabs={tabs} />;
}

function getTabs(
  card: Card,
  query: Lib.Query,
  urls: MetricUrls,
  hasDimensions: boolean,
  canSeeDependencies: boolean,
  showDimensions: boolean,
  showHistory: boolean,
): PillTab[] {
  const aboutUrl = urls.about(card.id);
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
        to: urls.overview(card.id),
      });
    }

    tabs.push({
      label: t`Definition`,
      to: urls.query(card.id),
    });

    if (showDimensions) {
      tabs.push({
        label: t`Dimensions`,
        to: urls.dimensions(card.id),
      });
    }
  }

  if (PLUGIN_DATA_TESTING.isEnabled && urls.tests) {
    tabs.push({
      label: t`Tests`,
      to: urls.tests(card.id),
    });
  }

  if (PLUGIN_DEPENDENCIES.isEnabled && canSeeDependencies) {
    tabs.push({
      label: t`Dependencies`,
      to: urls.dependencies(card.id),
    });
  }

  if (urls.metricTree) {
    tabs.push({
      label: t`Metric tree`,
      to: urls.metricTree(card.id),
    });
  }

  if (showHistory) {
    tabs.push({
      label: t`History`,
      to: urls.history(card.id),
    });
  }

  return tabs.map((tab) => ({
    ...tab,
    isSelected: (pathname) => stripMetricSlug(pathname, aboutUrl) === tab.to,
  }));
}

/** V8 non-admin: Definition (the About URL), Overview and Metric tree. */
function getV8NonAdminTabs(
  card: Card,
  urls: MetricUrls,
  firstLabel = t`Definition`,
): PillTab[] {
  const aboutUrl = urls.about(card.id);
  const tabs: PillTab[] = [
    { label: firstLabel, to: aboutUrl },
    { label: t`Overview`, to: urls.overview(card.id) },
    { label: t`Metric tree`, to: `/metric/${card.id}/metric-tree` },
  ];
  return tabs.map((tab) => ({
    ...tab,
    isSelected: (pathname) => stripMetricSlug(pathname, aboutUrl) === tab.to,
  }));
}

/** V7 non-admin: Overview (the About URL) and Metric tree. */
function getV7NonAdminTabs(card: Card, urls: MetricUrls): PillTab[] {
  const aboutUrl = urls.about(card.id);
  const tabs: PillTab[] = [
    { label: t`Overview`, to: aboutUrl },
    { label: t`Metric tree`, to: `/metric/${card.id}/metric-tree` },
  ];
  return tabs.map((tab) => ({
    ...tab,
    isSelected: (pathname) => stripMetricSlug(pathname, aboutUrl) === tab.to,
  }));
}

/**
 * V7 tab rework: Definition, Dimensions, Dependencies, Metric tree, History.
 * V8 adds Overview back, between Definition and Dimensions.
 */
function getTabReworkTabs(
  card: Card,
  urls: MetricUrls,
  canSeeDependencies: boolean,
  withOverview: boolean,
): PillTab[] {
  const aboutUrl = urls.about(card.id);
  const tabs: PillTab[] = [
    { label: t`Definition`, to: urls.query(card.id) },
    ...(withOverview
      ? [{ label: t`Overview`, to: urls.overview(card.id) }]
      : []),
    { label: t`Dimensions`, to: urls.dimensions(card.id) },
  ];
  if (PLUGIN_DEPENDENCIES.isEnabled && canSeeDependencies) {
    tabs.push({ label: t`Dependencies`, to: urls.dependencies(card.id) });
  }
  if (urls.metricTree) {
    tabs.push({ label: t`Metric tree`, to: urls.metricTree(card.id) });
  }
  tabs.push({ label: t`History`, to: urls.history(card.id) });
  return tabs.map((tab) => ({
    ...tab,
    isSelected: (pathname) => stripMetricSlug(pathname, aboutUrl) === tab.to,
  }));
}

function stripMetricSlug(pathname: string, metricUrl: string): string {
  if (!pathname.startsWith(`${metricUrl}-`)) {
    return pathname;
  }

  return `${metricUrl}${pathname.slice(metricUrl.length).replace(/^-[^/]+/, "")}`;
}
