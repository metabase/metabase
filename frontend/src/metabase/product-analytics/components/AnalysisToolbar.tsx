import { t } from "ttag";

import { Button, Group, Icon } from "metabase/ui";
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
  isSetupOpen: boolean;
  onTableChange: (tableId: TableId) => void;
  onChangeSettings: (changes: Partial<CommonSettings>) => void;
  onToggleFilters: () => void;
  onAddFirstFilter: (baseQuery: Lib.Query) => void;
  onToggleSetup: () => void;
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
  isSetupOpen,
  onTableChange,
  onChangeSettings,
  onToggleFilters,
  onAddFirstFilter,
  onToggleSetup,
}: AnalysisToolbarProps) => (
  <Group justify="space-between" gap="sm">
    <Group gap="sm">
      <Button.Group>
        <EventTablePicker
          table={table}
          isLoading={isTableLoading}
          isInitiallyOpened={isTablePickerInitiallyOpened}
          onChange={onTableChange}
        />
        <FiltersButton
          query={baseQuery}
          isExpanded={areFiltersExpanded}
          onToggle={onToggleFilters}
          onAdd={onAddFirstFilter}
        />
      </Button.Group>
      {settings !== undefined && <CountingMenu value={settings.counting} />}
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
            units={options.granularities}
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
    </Group>
  </Group>
);
