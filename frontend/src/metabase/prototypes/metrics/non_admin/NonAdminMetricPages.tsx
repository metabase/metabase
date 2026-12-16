/* eslint-disable boundaries/element-types -- throwaway prototype: wraps the real main-app metric pages. */
import type { ComponentType } from "react";

import { useGetMetricQuery } from "metabase/api/metric";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  MAIN_APP_VARIANTS,
  ReadOnlyContext,
  V5Context,
  V6Context,
  V7Context,
  V8NonAdminContext,
  setMainAppVariant,
  useMainAppVariant,
} from "metabase/common/metrics/definition-prototype";
import type { MetricPageParams } from "metabase/common/metrics/types";
import { getDimensionDescriptors } from "metabase/common/metrics/utils/dimension-descriptors";
import { useMetricDefinition } from "metabase/metrics/common/hooks";
import { MetricDimensionGrid } from "metabase/metrics/components/MetricDimensionGrid";
import { MetricPageCard } from "metabase/metrics/components/MetricPageCard";
import { MetricPageShell } from "metabase/metrics/components/MetricPageShell";
import { MetricAboutPage } from "metabase/metrics/pages/MetricAboutPage";
import { DescriptionSection } from "metabase/metrics/pages/MetricAboutPage/MetricAbout";
import { MetricDimensionsPage } from "metabase/metrics/pages/MetricDimensionsPage";
import { MetricQueryPage } from "metabase/metrics/pages/MetricQueryPage";
import { metricUrls } from "metabase/metrics/urls";
import { Navigate, useParams } from "metabase/router";
import {
  FixedSizeIcon,
  Flex,
  Group,
  Menu,
  Paper,
  Text,
  UnstyledButton,
} from "metabase/ui";
import type { CardId } from "metabase-types/api";

import S from "../definition_variants/DefinitionVariantBar.module.css";
import { useChosenExample } from "../definition_variants/exampleChoice";
import { V5SideBySide } from "../dimension_side_by_side/V5SideBySide";
import {
  autoMatches,
  isEmptyDimension,
  v5SideBySideExample,
  withTimeDimension,
} from "../dimension_side_by_side/data";
import {
  useDefaultDimension,
  useSavedMapping,
} from "../dimension_side_by_side/savedMappings";
import { InvestigationCanvas } from "../investigation_v3/InvestigationModePrototype";
import { FiltersInPillDefinition } from "../pill_filters_v3/MetricEditorPrototype";

/** The main app's floating bar: the metric pages as they are, or Iteration 6 or 7. */
function MainAppVariantBar() {
  const variant = useMainAppVariant();
  const label = MAIN_APP_VARIANTS.find(({ value }) => value === variant)?.label;

  return (
    <Group className={S.controls} gap="xs" wrap="nowrap">
      <Menu position="top" shadow="md">
        <Menu.Target>
          <UnstyledButton className={S.bar} px="md" py={9}>
            <Group gap="xs" wrap="nowrap">
              <Text size="sm" fw={700}>
                {label}
              </Text>
              <FixedSizeIcon name="chevronup" c="text-secondary" />
            </Group>
          </UnstyledButton>
        </Menu.Target>
        <Menu.Dropdown>
          {MAIN_APP_VARIANTS.map((option) => (
            <Menu.Item
              key={option.value}
              rightSection={
                option.value === variant && <FixedSizeIcon name="check" />
              }
              onClick={() => setMainAppVariant(option.value)}
            >
              {option.label}
            </Menu.Item>
          ))}
        </Menu.Dropdown>
      </Menu>
    </Group>
  );
}

/** A main-app metric page with the floating bar under it. */
export function withMainAppBar(Page: ComponentType) {
  return function PageWithBar() {
    return (
      <>
        <Page />
        <MainAppVariantBar />
      </>
    );
  };
}

/** The Overview tab's charts, one per dimension, under V7's Overview card. */
/**
 * One chart per dimension of the metric, as its Dimensions tab maps them,
 * without the default one: that's the chart at the top. A scripted mapping's
 * names rarely exist on the card's table, so the rest are its other columns.
 */
function OverviewCharts({ cardId }: { cardId: CardId }) {
  const { data: metric } = useGetMetricQuery(cardId);
  const [exampleId] = useChosenExample("v5-dimensions", String(cardId));
  const savedMapping = useSavedMapping(String(cardId));
  const mapped =
    exampleId === undefined && savedMapping
      ? savedMapping.dimensions
      : (() => {
          const { terms } = v5SideBySideExample(exampleId);
          return withTimeDimension(terms, autoMatches(terms));
        })();
  const [defaultId] = useDefaultDimension(String(cardId), mapped);
  const names = mapped
    .filter(
      (dimension) => !isEmptyDimension(dimension) && dimension.id !== defaultId,
    )
    .map(({ name }) => name.toLowerCase());
  const { definition } = useMetricDefinition(cardId);
  // Only what the grid can chart: it drops the rest without a word.
  const chartable = definition ? getDimensionDescriptors(definition) : null;
  const available = (metric?.dimensions ?? []).filter(({ id, status }) => {
    const type = chartable?.get(id)?.dimensionType;
    return status !== "status/orphaned" && type != null && type !== "time";
  });
  const byName = available.filter(({ display_name }) =>
    names.includes(display_name.toLowerCase()),
  );
  const dimensions = [
    ...byName,
    ...available.filter((dimension) => !byName.includes(dimension)),
  ].slice(0, names.length);
  return dimensions.length > 0 ? (
    <MetricDimensionGrid metricId={cardId} dimensions={dimensions} />
  ) : null;
}

/**
 * V6's Definition as a non-admin sees it: the pills, nothing to edit. V7's is
 * the Overview: no bar, About's panel on the right, the charts under it. V8's
 * is the read-only bar and chart, About's panel on the right.
 */
function NonAdminDefinition() {
  const { cardId } = useParams<MetricPageParams>();
  const variant = useMainAppVariant();
  const isV8 = variant === "v8-non-admin";
  const isV7 = variant === "v7-non-admin" || isV8;
  const version = isV8 ? "v8" : isV7 ? "v7" : "v6";
  const [exampleId] = useChosenExample(version, cardId ?? "");

  return (
    <MetricPageCard cardId={cardId}>
      {(card) => (
        <ReadOnlyContext.Provider value>
          <V5Context.Provider value>
            <V6Context.Provider value>
              <V7Context.Provider value={isV7}>
                <V8NonAdminContext.Provider value={isV8 ? card.id : null}>
                  <FiltersInPillDefinition
                    key={version}
                    card={card}
                    exampleId={exampleId}
                    sessionKey={`non-admin-${version}:${card.id}:${exampleId ?? ""}`}
                    tab="Definition"
                    renderHeader={() => (
                      <MetricPageShell card={card} urls={metricUrls} />
                    )}
                    sidebar={
                      isV7
                        ? (sourceTables, definition) => (
                            <DescriptionSection
                              card={card}
                              urls={metricUrls}
                              sourceTables={sourceTables}
                              definition={isV8 ? undefined : definition}
                              withAboutTitle={isV8}
                              isNonAdmin
                              isCompact
                            />
                          )
                        : undefined
                    }
                    footer={
                      isV7 && !isV8 ? (
                        <OverviewCharts cardId={card.id} />
                      ) : undefined
                    }
                  />
                </V8NonAdminContext.Provider>
              </V7Context.Provider>
            </V6Context.Provider>
          </V5Context.Provider>
        </ReadOnlyContext.Provider>
      )}
    </MetricPageCard>
  );
}

/** V6's Dimensions as a non-admin sees them: only the metric's, read only. */
function NonAdminDimensions() {
  const { cardId } = useParams<MetricPageParams>();
  const [exampleId] = useChosenExample("v5-dimensions", cardId ?? "");
  const example = v5SideBySideExample(exampleId);

  return (
    <MetricPageCard cardId={cardId}>
      {(card) => (
        <PageContainer>
          <MetricPageShell card={card} urls={metricUrls} />
          <Paper
            withBorder
            shadow="none"
            flex={1}
            mih={0}
            display="flex"
            style={{ overflow: "hidden" }}
          >
            <Flex direction="column" flex={1} miw={0}>
              <ReadOnlyContext.Provider value>
                <V5SideBySide
                  key={example.id}
                  example={example}
                  cardId={cardId}
                />
              </ReadOnlyContext.Provider>
            </Flex>
          </Paper>
        </PageContainer>
      )}
    </MetricPageCard>
  );
}

function NonAdminMetricTree() {
  const { cardId } = useParams<MetricPageParams>();

  return (
    <MetricPageCard cardId={cardId}>
      {(card) => (
        <PageContainer>
          <MetricPageShell card={card} urls={metricUrls} />
          <InvestigationCanvas flex={1} mih={640} simpleBreakouts />
        </PageContainer>
      )}
    </MetricPageCard>
  );
}

export const MainMetricAboutPage = withMainAppBar(function MetricAbout() {
  const variant = useMainAppVariant();
  return variant === "v7-non-admin" || variant === "v8-non-admin" ? (
    <NonAdminDefinition />
  ) : (
    <MetricAboutPage />
  );
});

export const MainMetricQueryPage = withMainAppBar(function MetricQuery() {
  const { cardId } = useParams<MetricPageParams>();
  const variant = useMainAppVariant();
  if (variant === "v7-non-admin" || variant === "v8-non-admin") {
    // V7 folds the Definition into the Overview (the About URL).
    return <Navigate to={`/metric/${cardId}`} replace />;
  }
  return variant === "current" ? <MetricQueryPage /> : <NonAdminDefinition />;
});

export const MainMetricDimensionsPage = withMainAppBar(
  function MetricDimensions() {
    return useMainAppVariant() === "current" ? (
      <MetricDimensionsPage />
    ) : (
      <NonAdminDimensions />
    );
  },
);

export const MainMetricTreePage = withMainAppBar(NonAdminMetricTree);
