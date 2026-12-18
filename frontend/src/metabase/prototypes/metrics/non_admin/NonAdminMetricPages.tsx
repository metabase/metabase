/* eslint-disable boundaries/element-types -- throwaway prototype: wraps the real main-app metric pages. */
import cx from "classnames";
import { type ComponentType, type ReactNode, useState } from "react";

import { useGetMetricQuery } from "metabase/api/metric";
import { ForwardRefLink } from "metabase/common/components/Link";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  MAIN_APP_VARIANTS,
  ReadOnlyContext,
  V5Context,
  V6Context,
  V7Context,
  V8NoSidebarContext,
  V8NonAdminContext,
  V8SectionsContext,
  V9Context,
  isV8NonAdminVariant,
  isV8OnePagerVariant,
  isV9Variant,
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
  Box,
  Button,
  FixedSizeIcon,
  Flex,
  Group,
  Icon,
  Menu,
  Paper,
  Stack,
  Text,
  UnstyledButton,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type { CardId } from "metabase-types/api";

import S from "../definition_variants/DefinitionVariantBar.module.css";
import { FloatingBar } from "../definition_variants/FloatingBar";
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

import { Breakouts, V8OnePage, V8SectionsPage } from "./V8OnePage";

/** The main app's floating bar: an iteration, then its variants, as in Data Studio. */
function MainAppVariantBar() {
  const variant = useMainAppVariant();
  const group = MAIN_APP_VARIANTS.find(({ value }) => value === variant)?.group;
  const groups = [...new Set(MAIN_APP_VARIANTS.map((option) => option.group))];
  const inGroup = MAIN_APP_VARIANTS.filter((option) => option.group === group);
  const variants = inGroup.filter((option) => !("isOther" in option));
  const others = inGroup.filter((option) => "isOther" in option);
  const selectedOther = others.find((option) => option.value === variant);

  return (
    <FloatingBar>
      <Menu position="top" shadow="md">
        <Menu.Target>
          <UnstyledButton className={S.bar} px="md" py={9}>
            <Group gap="xs" wrap="nowrap">
              <Text size="sm" fw={700}>
                {group}
              </Text>
              <FixedSizeIcon name="chevronup" c="text-secondary" />
            </Group>
          </UnstyledButton>
        </Menu.Target>
        <Menu.Dropdown>
          {groups.map((value) => (
            <Menu.Item
              key={value}
              rightSection={value === group && <FixedSizeIcon name="check" />}
              onClick={() => {
                const first = MAIN_APP_VARIANTS.find(
                  (option) => option.group === value,
                );
                if (value !== group && first) {
                  setMainAppVariant(first.value);
                }
              }}
            >
              {value}
            </Menu.Item>
          ))}
        </Menu.Dropdown>
      </Menu>
      {variants.length > 1 && (
        <Group className={S.bar} gap={2} p={3} wrap="nowrap">
          <Text size="sm" pl="md">
            Variant:
          </Text>
          {variants.map(({ value, label }) => (
            <UnstyledButton
              key={value}
              className={cx(S.option, { [S.selected]: value === variant })}
              px="md"
              py={6}
              aria-pressed={value === variant}
              onClick={() => setMainAppVariant(value)}
            >
              <Text size="sm" c="inherit" fw={value === variant ? 700 : 400}>
                {label}
              </Text>
            </UnstyledButton>
          ))}
        </Group>
      )}
      {others.length > 0 && (
        <Menu position="top" shadow="md">
          <Menu.Target>
            <UnstyledButton className={S.bar} px="md" py={9}>
              <Group gap="xs" wrap="nowrap">
                <Text size="sm" fw={selectedOther ? 700 : 400}>
                  {selectedOther ? `Others: ${selectedOther.label}` : "Others"}
                </Text>
                <FixedSizeIcon name="chevronup" c="text-secondary" />
              </Group>
            </UnstyledButton>
          </Menu.Target>
          <Menu.Dropdown>
            {others.map(({ value, label }) => (
              <Menu.Item
                key={value}
                rightSection={
                  value === variant && <FixedSizeIcon name="check" />
                }
                onClick={() => setMainAppVariant(value)}
              >
                {label}
              </Menu.Item>
            ))}
          </Menu.Dropdown>
        </Menu>
      )}
    </FloatingBar>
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
  const isV8 = isV8NonAdminVariant(variant);
  const isV7 = variant === "v7-non-admin" || isV8;
  const isV9 = isV9Variant(variant);
  const isRevisedAbout = variant === "v8-revised-about";
  const isNoSidebar = isV8OnePagerVariant(variant) || isRevisedAbout;
  const isSections = variant === "v8-sections" || isRevisedAbout;
  const version = isV8 ? "v8" : isV7 ? "v7" : "v6";
  const [exampleId] = useChosenExample(version, cardId ?? "");

  return (
    <MetricPageCard cardId={cardId}>
      {(card) => (
        <V9Context.Provider value={isV9}>
          <V8NoSidebarContext.Provider value={isNoSidebar}>
            <V8SectionsContext.Provider value={isSections}>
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
                          renderHeader={() =>
                            isNoSidebar ? null : (
                              <MetricPageShell
                                card={card}
                                urls={metricUrls}
                                actions={
                                  isV9 && <ExploreButton cardId={card.id} />
                                }
                              />
                            )
                          }
                          sidebar={
                            isSections
                              ? (_sourceTables, definition) => (
                                  <SectionsDefinition
                                    description={card.description}
                                    definition={definition}
                                    chartTitle={
                                      isRevisedAbout
                                        ? "At a glance"
                                        : "Overview"
                                    }
                                  />
                                )
                              : isNoSidebar
                                ? (_sourceTables, definition) => (
                                    <AboutCard
                                      description={card.description}
                                      definition={definition}
                                    />
                                  )
                                : isV7 && !isV9
                                  ? (sourceTables, definition) => (
                                      <DescriptionSection
                                        card={card}
                                        urls={metricUrls}
                                        sourceTables={sourceTables}
                                        definition={
                                          isV8 ? undefined : definition
                                        }
                                        withAboutTitle={isV8}
                                        isNonAdmin
                                        isCompact
                                      />
                                    )
                                  : undefined
                          }
                          footer={
                            isRevisedAbout ? undefined : isSections ? (
                              <ShowMoreBreakouts cardId={card.id} />
                            ) : isV7 && !isV8 ? (
                              <OverviewCharts cardId={card.id} />
                            ) : undefined
                          }
                        />
                      </V8NonAdminContext.Provider>
                    </V7Context.Provider>
                  </V6Context.Provider>
                </V5Context.Provider>
              </ReadOnlyContext.Provider>
            </V8SectionsContext.Provider>
          </V8NoSidebarContext.Provider>
        </V9Context.Provider>
      )}
    </MetricPageCard>
  );
}

/** V9: in the page's header, so the definition has its card's full width. */
function ExploreButton({ cardId }: { cardId: CardId }) {
  return (
    <Button
      component={ForwardRefLink}
      to={Urls.exploreMetric(cardId)}
      leftSection={<Icon name="click" />}
    >
      Explore
    </Button>
  );
}

/** V8 no sidebar: the description under the chart, the definition behind a button. */
function AboutCard({
  description,
  definition,
}: {
  description: string | null;
  definition: ReactNode;
}) {
  const [isDefinitionOpen, setDefinitionOpen] = useState(false);
  return (
    <Paper withBorder shadow="none" p="lg">
      <Stack gap="md" align="flex-start">
        {description && (
          <Stack gap="sm">
            <Text fw={700}>Description</Text>
            <Text>{description}</Text>
          </Stack>
        )}
        <Button
          variant="subtle"
          px={0}
          rightSection={
            <FixedSizeIcon
              name={isDefinitionOpen ? "chevronup" : "chevrondown"}
            />
          }
          onClick={() => setDefinitionOpen(!isDefinitionOpen)}
        >
          {isDefinitionOpen ? "Hide definition" : "View definition"}
        </Button>
        {isDefinitionOpen && <Box w="100%">{definition}</Box>}
      </Stack>
    </Paper>
  );
}

/**
 * V8 sections: the Definition section (description, then the read-only
 * definition), then the Overview title, both above the chart.
 */
function SectionsDefinition({
  description,
  definition,
  chartTitle,
}: {
  description: string | null;
  definition: ReactNode;
  chartTitle: string;
}) {
  return (
    <Stack gap="3rem">
      <Stack gap="md">
        <Text fw={700} fz="lg">
          Definition
        </Text>
        <Paper withBorder shadow="none" p="lg">
          <Stack gap="md">
            {description && <Text maw={768}>{description}</Text>}
            <Box
              p="md"
              style={{
                borderRadius: "var(--mantine-radius-md)",
                background: "var(--mb-color-background_surface-secondary)",
              }}
            >
              {definition}
            </Box>
          </Stack>
        </Paper>
      </Stack>
      {/* The page's xxl gap follows: pull the chart up to Definition's md gap. */}
      <Text
        fw={700}
        fz="lg"
        mb="calc(var(--mantine-spacing-md) - var(--mantine-spacing-xxl))"
      >
        {chartTitle}
      </Text>
    </Stack>
  );
}

/** V8 sections: under the chart, Show more opens the Overview page's breakouts. */
function ShowMoreBreakouts({ cardId }: { cardId: CardId }) {
  const [isOpen, setOpen] = useState(false);
  return (
    <Stack gap="md" align="center">
      <Button
        variant="subtle"
        color="text-primary"
        rightSection={
          <FixedSizeIcon name={isOpen ? "chevronup" : "chevrondown"} />
        }
        onClick={() => setOpen(!isOpen)}
      >
        {isOpen ? "Show less" : "Show more"}
      </Button>
      {isOpen && (
        <Box w="100%" p="md">
          <Breakouts cardId={cardId} />
        </Box>
      )}
    </Stack>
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
  if (variant === "v8-sections") {
    return <V8SectionsPage definition={<NonAdminDefinition />} />;
  }
  if (variant === "v8-revised-about") {
    return (
      <V8SectionsPage
        definition={<NonAdminDefinition />}
        withRelationships={false}
      />
    );
  }
  if (variant === "v8-no-sidebar") {
    return <V8OnePage definition={<NonAdminDefinition />} />;
  }
  return variant === "v7-non-admin" || isV8NonAdminVariant(variant) ? (
    <NonAdminDefinition />
  ) : (
    <MetricAboutPage />
  );
});

export const MainMetricQueryPage = withMainAppBar(function MetricQuery() {
  const { cardId } = useParams<MetricPageParams>();
  const variant = useMainAppVariant();
  if (variant === "v7-non-admin" || isV8NonAdminVariant(variant)) {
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
