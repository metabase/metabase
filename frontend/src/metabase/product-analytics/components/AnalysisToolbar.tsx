import type { ReactNode } from "react";
import { t } from "ttag";

import { Button, Group, Icon, Tooltip } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type {
  CardDisplayType,
  Table,
  TableId,
  VisualizationSettings,
} from "metabase-types/api";

import type { CommonSettings, CommonSettingsOptions } from "../analyses/types";

import { EventTablePicker } from "./EventTablePicker";
import { ViewSqlButton } from "./ViewSqlButton";
import { BreakoutButton } from "./toolbar/BreakoutButton";
import { CountingMenu } from "./toolbar/CountingMenu";
import { DateRangeButton } from "./toolbar/DateRangeButton";
import { FiltersButton } from "./toolbar/FiltersButton";
import { GranularityButton } from "./toolbar/GranularityButton";

type AnalysisToolbarProps = {
  table: Table | undefined;
  isTableLoading: boolean;
  isTablePickerInitiallyOpened: boolean;
  settings: CommonSettings | undefined;
  options: CommonSettingsOptions;
  display: CardDisplayType | undefined;
  vizSettings: VisualizationSettings | undefined;
  query: Lib.Query | undefined;
  baseQuery: Lib.Query | undefined;
  areFiltersExpanded: boolean;
  isSegmentsOpen: boolean;
  isSetupOpen: boolean;
  canSave: boolean;
  isSaveDisabled: boolean;
  actionsMenu: ReactNode;
  /** Absent when the table is fixed, as it is for a saved analysis. */
  onTableChange?: (tableId: TableId) => void;
  onChangeSettings: (changes: Partial<CommonSettings>) => void;
  onToggleFilters: () => void;
  onAddFilter: (baseQuery: Lib.Query) => void;
  onToggleSegments: () => void;
  onToggleSetup: () => void;
  onSave: () => void;
};

/** The controls every analysis shares. */
export const AnalysisToolbar = ({
  table,
  isTableLoading,
  isTablePickerInitiallyOpened,
  settings,
  options,
  display,
  vizSettings,
  query,
  baseQuery,
  areFiltersExpanded,
  isSegmentsOpen,
  isSetupOpen,
  canSave,
  isSaveDisabled,
  actionsMenu,
  onTableChange,
  onChangeSettings,
  onToggleFilters,
  onAddFilter,
  onToggleSegments,
  onToggleSetup,
  onSave,
}: AnalysisToolbarProps) => (
  <Group justify="space-between" gap="sm">
    <Group gap="sm">
      <Button.Group>
        {onTableChange !== undefined ? (
          <EventTablePicker
            table={table}
            isLoading={isTableLoading}
            isInitiallyOpened={isTablePickerInitiallyOpened}
            onChange={onTableChange}
          />
        ) : (
          <Button
            component="div"
            variant="default"
            fw="bold"
            loading={isTableLoading}
            leftSection={<Icon name="database" />}
            style={{ pointerEvents: "none" }}
          >
            {table?.display_name}
          </Button>
        )}
        <FiltersButton
          query={baseQuery}
          isExpanded={areFiltersExpanded}
          onToggle={onToggleFilters}
          onAdd={onAddFilter}
        />
        <Tooltip label={t`Event segments`}>
          <Button
            variant="default"
            px="sm"
            aria-label={t`Event segments`}
            aria-pressed={isSegmentsOpen}
            disabled={settings === undefined}
            leftSection={<Icon name="segment" />}
            onClick={onToggleSegments}
          />
        </Tooltip>
      </Button.Group>
      {settings !== undefined && (
        <Button.Group>
          <CountingMenu value={settings.counting} />
          <BreakoutButton
            query={baseQuery}
            value={settings.breakout}
            onChange={(breakout) => onChangeSettings({ breakout })}
          />
        </Button.Group>
      )}
      <Button
        variant="default"
        leftSection={<Icon name="sliders" aria-hidden />}
        aria-pressed={isSetupOpen}
        disabled={settings === undefined}
        onClick={onToggleSetup}
      >
        {t`Setup`}
      </Button>
    </Group>
    <Group gap="sm">
      {settings !== undefined && (
        <>
          <DateRangeButton
            value={settings.date_range}
            onChange={(date_range) => onChangeSettings({ date_range })}
          />
          <GranularityButton
            value={settings.granularity}
            units={options.granularity}
            onChange={(granularity) => onChangeSettings({ granularity })}
          />
        </>
      )}
      {query !== undefined &&
        display !== undefined &&
        vizSettings !== undefined && (
          <ViewSqlButton
            query={query}
            display={display}
            vizSettings={vizSettings}
          />
        )}
      {actionsMenu}
      {canSave && (
        <Button variant="subtle" disabled={isSaveDisabled} onClick={onSave}>
          {t`Save`}
        </Button>
      )}
    </Group>
  </Group>
);
