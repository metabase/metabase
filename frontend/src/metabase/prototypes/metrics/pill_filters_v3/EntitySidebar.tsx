/* eslint-disable boundaries/element-types -- throwaway prototype: embeds the real measure editor. */
import type { ReactNode } from "react";

import { useGetMeasureQuery } from "metabase/api";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata";
import { useIsPanelBesideChart } from "metabase/common/metrics/definition-prototype";
import { useMeasureQuery } from "metabase/data-studio/measures/hooks/use-measure-query";
import { MeasureAggregationPicker } from "metabase/querying/measures";
import {
  ActionIcon,
  Box,
  Group,
  Icon,
  Loader,
  Stack,
  Text,
  Tooltip,
} from "metabase/ui";
import type { ColorName } from "metabase/ui/colors/types";
import type { Measure } from "metabase-types/api";
import type { IconName } from "metabase-types/api/icon";

import S from "./CreateSidebars.module.css";

const SIDEBAR_WIDTH = 560;

/** The side panel's box: right of the page, or in V8 beside chart a card that fills its column. */
export function PanelFrame({ children }: { children: ReactNode }) {
  const isBesideChart = useIsPanelBesideChart();
  return (
    <Stack
      {...(isBesideChart
        ? { w: "100%", className: S.besideChart }
        : {
            flex: `0 0 ${SIDEBAR_WIDTH}px`,
            w: SIDEBAR_WIDTH,
            className: S.sidePanel,
          })}
      h="100%"
      gap={0}
      bg="background_page-primary"
    >
      {children}
    </Stack>
  );
}

/** An opened measure's or metric's panel: icon, name, open in a new tab and close. Read only. */
export function EntitySidebar({
  icon,
  name,
  href,
  onClose,
  children,
}: {
  icon: IconName;
  name: string;
  href: string;
  onClose: () => void;
  children: ReactNode;
}) {
  return (
    <PanelFrame>
      <Group
        px="lg"
        py="md"
        gap="sm"
        wrap="nowrap"
        style={{ borderBottom: "1px solid var(--mb-color-border-neutral)" }}
      >
        <Icon
          name={icon}
          c={icon === "ruler" ? "core-summarize" : "core-brand"}
        />
        <Text flex={1} miw={0} fz="lg" fw="bold" truncate>
          {name}
        </Text>
        <Tooltip label="Open in a new tab">
          <ActionIcon
            component="a"
            href={href}
            target="_blank"
            variant="subtle"
            c="text-secondary"
            aria-label="Open in a new tab"
          >
            <Icon name="external" />
          </ActionIcon>
        </Tooltip>
        <ActionIcon
          variant="subtle"
          c="text-secondary"
          onClick={onClose}
          aria-label="Close"
        >
          <Icon name="close" />
        </ActionIcon>
      </Group>
      <Box flex={1} miw={0} mih={0} style={{ overflow: "auto" }}>
        {children}
      </Box>
    </PanelFrame>
  );
}

/** A measure's Definition, as on its Data Studio page, in the side panel. */
export function MeasureSidebar({
  measureId,
  onClose,
}: {
  measureId: number;
  onClose: () => void;
}) {
  const { data: measure } = useGetMeasureQuery(measureId);
  const { table } = useLoadTableWithMetadata(measure?.table_id, {
    includeForeignTables: true,
  });
  if (!measure || !table) {
    return (
      <EntitySidebar icon="ruler" name="" href="#" onClose={onClose}>
        <Loader m="xl" />
      </EntitySidebar>
    );
  }
  return (
    <MeasureSidebarBody
      measure={measure}
      tableName={table.display_name}
      onClose={onClose}
    />
  );
}

/** The measure's Definition and description, read only. */
function MeasureSidebarBody({
  measure,
  tableName,
  onClose,
}: {
  measure: Measure;
  tableName: string;
  onClose: () => void;
}) {
  const { query } = useMeasureQuery(measure.definition);

  return (
    <EntitySidebar
      icon="ruler"
      name={measure.name}
      href={`/data-studio/library/tables/${measure.table_id}/measures/${measure.id}`}
      onClose={onClose}
    >
      {query ? (
        <Stack gap="xl" p="lg">
          <SidebarSection label="Table">
            <Group gap="sm" wrap="nowrap">
              <Icon name="table" c="text-secondary" />
              <Text fw="bold">{tableName}</Text>
            </Group>
          </SidebarSection>
          <SidebarSection label="Definition">
            <MeasureAggregationPicker
              query={query}
              onChange={() => undefined}
              readOnly
            />
          </SidebarSection>
          {measure.description && (
            <SidebarSection label="Description">
              <Text style={{ whiteSpace: "pre-wrap" }}>
                {measure.description}
              </Text>
            </SidebarSection>
          )}
        </Stack>
      ) : (
        <Loader m="xl" />
      )}
    </EntitySidebar>
  );
}

export function SidebarSection({
  label,
  labelColor = "text-secondary",
  children,
}: {
  label: string;
  labelColor?: ColorName;
  children: ReactNode;
}) {
  return (
    <Stack gap="sm">
      <Text size="sm" fw="bold" c={labelColor}>
        {label}
      </Text>
      {children}
    </Stack>
  );
}
