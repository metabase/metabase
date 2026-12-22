import type { ReactNode } from "react";
import { t } from "ttag";

import { Button, Group, Icon, Tooltip } from "metabase/ui";
import * as Lib from "metabase-lib";
import type * as LibAnalysis from "metabase-lib/analysis";
import type {
  CardDisplayType,
  ProductAnalyticsKind,
  Table,
  TableId,
  VisualizationSettings,
} from "metabase-types/api";

import type { ToolbarOptions } from "../analyses/types";
import { findTableRoleColumn } from "../columns";
import type { RoleColumnChange } from "../role-column-changes";

import { EventTablePicker } from "./EventTablePicker";
import { ViewSqlButton } from "./ViewSqlButton";
import { BreakoutButton } from "./toolbar/BreakoutButton";
import { CountingMenu } from "./toolbar/CountingMenu";
import { DateRangeButton } from "./toolbar/DateRangeButton";
import { FiltersButton } from "./toolbar/FiltersButton";
import { GranularityButton } from "./toolbar/GranularityButton";
import { SetupButton } from "./toolbar/SetupButton";

type AnalysisToolbarProps = {
  kind: ProductAnalyticsKind;
  table: Table | undefined;
  isTableLoading: boolean;
  isTablePickerInitiallyOpened: boolean;
  analysisInfo: LibAnalysis.AnalysisDisplayInfo | undefined;
  options: ToolbarOptions;
  display: CardDisplayType | undefined;
  vizSettings: VisualizationSettings | undefined;
  query: Lib.Query | undefined;
  filterQuery: Lib.Query | undefined;
  breakoutQuery: Lib.Query | undefined;
  eventQuery: Lib.Query | undefined;
  areFiltersExpanded: boolean;
  isSegmentsOpen: boolean;
  isSetupOpen: boolean;
  canSave: boolean;
  isSaveDisabled: boolean;
  actionsMenu: ReactNode;
  roleColumnChanges: RoleColumnChange[];
  /** Absent when the table is fixed, as it is for a saved analysis. */
  onTableChange?: (tableId: TableId) => void;
  onChangeAnalysis: (changes: LibAnalysis.AnalysisChanges) => void;
  onToggleFilters: () => void;
  onAddFilter: (filterQuery: Lib.Query) => void;
  onToggleSegments: () => void;
  onToggleSetup: () => void;
  onSave: () => void;
  onUpdateRoleColumns: () => void;
};

/**
 * The column an analysis counts sessions by. An analysis saved without a
 * session column uses the table's, if the table has a session column now.
 */
const getSessionColumnKey = (
  analysisInfo: LibAnalysis.AnalysisDisplayInfo,
  table: Table | undefined,
  eventQuery: Lib.Query | undefined,
): Lib.ColumnUniqueKey | null => {
  if (!("columns.session" in analysisInfo)) {
    return null;
  }
  const tableColumn =
    table !== undefined && eventQuery !== undefined
      ? findTableRoleColumn(eventQuery, table, "columns.session")
      : undefined;
  return (
    analysisInfo["columns.session"] ??
    (tableColumn !== undefined ? Lib.columnUniqueKey(tableColumn) : null)
  );
};

type AnalysisCountingMenuProps = Pick<
  AnalysisToolbarProps,
  "table" | "eventQuery" | "options" | "onChangeAnalysis"
> & {
  analysisInfo: LibAnalysis.AnalysisDisplayInfo;
};

const AnalysisCountingMenu = ({
  analysisInfo,
  table,
  eventQuery,
  options,
  onChangeAnalysis,
}: AnalysisCountingMenuProps) => {
  const sessionColumnKey = getSessionColumnKey(analysisInfo, table, eventQuery);
  return (
    <CountingMenu
      value={analysisInfo.counting}
      options={options.counting.filter(
        (option) => option !== "session" || sessionColumnKey !== null,
      )}
      onChange={(counting) =>
        onChangeAnalysis(
          counting === "session"
            ? { counting, "columns.session": sessionColumnKey }
            : { counting },
        )
      }
    />
  );
};

/** The controls every analysis shares. */
export const AnalysisToolbar = ({
  kind,
  table,
  isTableLoading,
  isTablePickerInitiallyOpened,
  analysisInfo,
  options,
  display,
  vizSettings,
  query,
  filterQuery,
  breakoutQuery,
  eventQuery,
  areFiltersExpanded,
  isSegmentsOpen,
  isSetupOpen,
  canSave,
  isSaveDisabled,
  actionsMenu,
  roleColumnChanges,
  onTableChange,
  onChangeAnalysis,
  onToggleFilters,
  onAddFilter,
  onToggleSegments,
  onToggleSetup,
  onSave,
  onUpdateRoleColumns,
}: AnalysisToolbarProps) => (
  <Group justify="space-between" gap="sm">
    <Group gap="sm">
      <Button.Group>
        {onTableChange !== undefined ? (
          <EventTablePicker
            kind={kind}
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
          query={filterQuery}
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
            disabled={analysisInfo === undefined}
            leftSection={<Icon name="segment" />}
            onClick={onToggleSegments}
          />
        </Tooltip>
      </Button.Group>
      {analysisInfo !== undefined && (
        <Button.Group>
          <AnalysisCountingMenu
            analysisInfo={analysisInfo}
            table={table}
            eventQuery={eventQuery}
            options={options}
            onChangeAnalysis={onChangeAnalysis}
          />
          {"breakout" in analysisInfo && (
            <BreakoutButton
              query={breakoutQuery}
              value={analysisInfo.breakout}
              onChange={(breakout) => onChangeAnalysis({ breakout })}
            />
          )}
        </Button.Group>
      )}
      <SetupButton
        isSetupOpen={isSetupOpen}
        disabled={analysisInfo === undefined}
        tableName={table?.display_name}
        roleColumnChanges={roleColumnChanges}
        onToggleSetup={onToggleSetup}
        onUpdateRoleColumns={onUpdateRoleColumns}
      />
    </Group>
    <Group gap="sm">
      {analysisInfo !== undefined && (
        <>
          <DateRangeButton
            value={analysisInfo.date_range}
            onChange={(date_range) => onChangeAnalysis({ date_range })}
          />
          <GranularityButton
            value={analysisInfo.granularity}
            units={options.granularity}
            onChange={(granularity) => onChangeAnalysis({ granularity })}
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
