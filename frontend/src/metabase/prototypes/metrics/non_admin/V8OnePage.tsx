/* eslint-disable boundaries/element-types -- throwaway prototype: wraps the real main-app metric pages. */
import cx from "classnames";
import { type ReactNode, useEffect, useRef, useState } from "react";

import { useGetMetricQuery } from "metabase/api/metric";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import type { MetricPageParams } from "metabase/common/metrics/types";
import { MetricDimensionGrid } from "metabase/metrics/components/MetricDimensionGrid";
import { MetricPageCard } from "metabase/metrics/components/MetricPageCard";
import { MetricPageShell } from "metabase/metrics/components/MetricPageShell";
import { metricUrls } from "metabase/metrics/urls";
import { useParams } from "metabase/router";
import {
  Box,
  Flex,
  Group,
  Icon,
  Loader,
  Stack,
  Text,
  UnstyledButton,
} from "metabase/ui";
import type { CardId } from "metabase-types/api";

import { InvestigationCanvas } from "../investigation_v3/InvestigationModePrototype";

import S from "./V8OnePage.module.css";

const SECTIONS = [
  { id: "overview", label: "Overview" },
  { id: "metric-tree", label: "Metric tree" },
  { id: "breakouts", label: "Breakouts" },
] as const;

type SectionId = (typeof SECTIONS)[number]["id"];

/** How far below the scroll container's top a section counts as the current one. */
const ACTIVE_OFFSET = 120;

const sectionDomId = (id: SectionId) => `v8-section-${id}`;

/**
 * V8 no sidebar: Overview (the chart and its cards), Metric tree and
 * Breakouts on one page, with a sticky menu on the left that follows the scroll.
 */
export function V8OnePage({ definition }: { definition: ReactNode }) {
  const { cardId } = useParams<MetricPageParams>();
  const scrollRef = useRef<HTMLDivElement>(null);
  const [active, setActive] = useState<SectionId>("overview");
  const [isBreakoutsOpen, setBreakoutsOpen] = useState(false);

  useEffect(() => {
    const container = scrollRef.current;
    if (!container) {
      return;
    }
    const handleScroll = () => {
      const top = container.getBoundingClientRect().top + ACTIVE_OFFSET;
      const isAtBottom =
        container.scrollTop + container.clientHeight >=
        container.scrollHeight - 1;
      const passed = SECTIONS.filter(({ id }) => {
        const element = document.getElementById(sectionDomId(id));
        return element != null && element.getBoundingClientRect().top <= top;
      });
      const last = isAtBottom
        ? SECTIONS[SECTIONS.length - 1]
        : passed[passed.length - 1];
      setActive(last?.id ?? "overview");
    };
    container.addEventListener("scroll", handleScroll);
    return () => container.removeEventListener("scroll", handleScroll);
  });

  const scrollTo = (id: SectionId) =>
    document
      .getElementById(sectionDomId(id))
      ?.scrollIntoView({ behavior: "smooth", block: "start" });

  return (
    <MetricPageCard cardId={cardId}>
      {(card) => (
        <PageContainer ref={scrollRef}>
          <MetricPageShell card={card} urls={metricUrls} />
          <Flex gap="xl" align="flex-start">
            <Stack gap={2} className={S.nav}>
              {SECTIONS.map(({ id, label }) => (
                <UnstyledButton
                  key={id}
                  className={cx(S.navItem, { [S.active]: id === active })}
                  onClick={() => scrollTo(id)}
                >
                  {label}
                </UnstyledButton>
              ))}
            </Stack>
            <Stack flex={1} miw={0} gap="3rem">
              <Section id="overview" label="Overview">
                {definition}
              </Section>
              <Section id="metric-tree" label="Metric tree">
                <Flex h={680}>
                  <InvestigationCanvas flex={1} mih={640} simpleBreakouts />
                </Flex>
              </Section>
              <Box id={sectionDomId("breakouts")} className={S.section}>
                <UnstyledButton
                  onClick={() => setBreakoutsOpen(!isBreakoutsOpen)}
                >
                  <Group gap="sm">
                    <Icon
                      name={isBreakoutsOpen ? "chevrondown" : "chevronright"}
                    />
                    <Text fw={700} fz="lg">
                      Breakouts
                    </Text>
                  </Group>
                </UnstyledButton>
                {isBreakoutsOpen && (
                  <Box mt="md">
                    <Breakouts cardId={card.id} />
                  </Box>
                )}
              </Box>
            </Stack>
          </Flex>
        </PageContainer>
      )}
    </MetricPageCard>
  );
}

function Section({
  id,
  label,
  children,
}: {
  id: SectionId;
  label: string;
  children: ReactNode;
}) {
  return (
    <Stack id={sectionDomId(id)} gap="md" className={S.section}>
      <Text fw={700} fz="lg">
        {label}
      </Text>
      {children}
    </Stack>
  );
}

/**
 * V8 sections (one pager): Definition and Overview (the editor, its cards
 * above the chart), then Relationships: the metric tree. No menu.
 */
export function V8SectionsPage({
  definition,
  withRelationships = true,
}: {
  definition: ReactNode;
  withRelationships?: boolean;
}) {
  const { cardId } = useParams<MetricPageParams>();
  return (
    <MetricPageCard cardId={cardId}>
      {(card) => (
        <PageContainer>
          <MetricPageShell card={card} urls={metricUrls} />
          <Stack gap="3rem">
            {definition}
            {withRelationships && (
              <Stack gap="md">
                <Stack gap={4}>
                  <Text fw={700} fz="lg">
                    Relationships
                  </Text>
                  <Text c="text-secondary">
                    How other metrics feed into this one
                  </Text>
                </Stack>
                <Flex h={680}>
                  <InvestigationCanvas flex={1} mih={640} simpleBreakouts />
                </Flex>
              </Stack>
            )}
          </Stack>
        </PageContainer>
      )}
    </MetricPageCard>
  );
}

/** The real Overview page's charts, mounted (and queried) only once expanded. */
export function Breakouts({ cardId }: { cardId: CardId }) {
  const { data: metric, isLoading } = useGetMetricQuery(cardId);
  if (isLoading) {
    return <Loader />;
  }
  const dimensions = metric?.dimensions ?? [];
  return dimensions.length > 0 ? (
    <MetricDimensionGrid metricId={cardId} dimensions={dimensions} />
  ) : (
    <Text c="text-secondary">No breakouts</Text>
  );
}
