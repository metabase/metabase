import { useDisclosure } from "@mantine/hooks";
import { useMemo } from "react";

import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { AddToDashSelectDashModal } from "metabase/common/components/Pickers/AddToDashSelectDashModal";
import { SaveQuestionModal } from "metabase/common/components/SaveQuestionModal";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata";
import { useMetadataProvider } from "metabase/metadata-store";
import { isEventTableSetUp } from "metabase/product-analytics-core";
import { useLocation, useNavigate } from "metabase/router";
import { Group, Paper, Stack } from "metabase/ui";
import * as Lib from "metabase-lib";
import type {
  Card,
  ProductAnalysis,
  ProductAnalyticsKind,
  TableId,
} from "metabase-types/api";

import {
  getAnalysisConfig,
  getAnalysisSettingWidgets,
} from "../analyses/config";
import type { AnalysisSettingsByKind } from "../analyses/types";
import {
  buildAnalysisCard,
  getSavedRoleColumnKeys,
  getSavedSettings,
} from "../analysis-card";
import { getDrillValues } from "../drills/drill";
import { getDrillMode } from "../drills/drill-mode";
import {
  isJustCreated,
  useAddToDashboardToast,
} from "../use-add-to-dashboard-toast";
import { useAnalysis } from "../use-analysis";
import { useSaveAnalysis } from "../use-save-analysis";
import { useStoredSettings } from "../use-stored-settings";

import { AnalysisResult } from "./AnalysisResult";
import { AnalysisTitle, getNewAnalysisTitle } from "./AnalysisTitle";
import { AnalysisToolbar } from "./AnalysisToolbar";
import S from "./AnalysisWorkspace.module.css";
import { DrillModal } from "./DrillModal";
import { FilterPills } from "./FilterPills";
import { SetupPanel } from "./SetupPanel";
import { TableNotSetUp } from "./TableNotSetUp";

const STAGE_INDEX = -1;

type Settings = AnalysisSettingsByKind[ProductAnalyticsKind];

type SavedAnalysis = {
  card: Card;
  productAnalysis: ProductAnalysis;
};

type AnalysisWorkspaceProps = {
  kind: ProductAnalyticsKind;
  tableId: TableId | undefined;
  /** A saved analysis: its card, and the card's `product_analysis`. */
  saved?: SavedAnalysis;
  /** For a new analysis, where the toolbar's picker picks the table. */
  onTableChange?: (tableId: TableId) => void;
};

/**
 * An analysis: the title and toolbar across the top, and the result below.
 * Without a table, the toolbar's table picker opens and nothing shows below.
 * Picking a table runs the analysis, and each settings change reruns it. A
 * saved analysis runs its card until its settings change.
 */
export const AnalysisWorkspace = ({
  kind,
  tableId,
  saved,
  onTableChange,
}: AnalysisWorkspaceProps) => {
  const location = useLocation();
  const navigate = useNavigate();
  // Filters can use the columns of the tables the event table links to.
  const { table, isLoading, error } = useLoadTableWithMetadata(tableId, {
    includeForeignTables: true,
  });
  const isTableSetUp = table !== undefined && isEventTableSetUp(table);
  const eventTable = isTableSetUp ? table : undefined;
  const [areFiltersExpanded, { open: expandFilters, toggle: toggleFilters }] =
    useDisclosure(false);
  // A saved analysis opens on its result. A new one opens on its setup, and
  // keeps it open through the first save, which opens the saved analysis.
  const [isSetupOpen, { close: closeSetup, toggle: toggleSetup }] =
    useDisclosure(saved === undefined || isJustCreated(location.state));
  const metadataProvider = useMetadataProvider(eventTable?.db_id ?? null);
  const savedProductAnalysis = saved?.productAnalysis;
  const savedSettings = useMemo(
    () =>
      savedProductAnalysis !== undefined
        ? getSavedSettings(savedProductAnalysis)
        : undefined,
    [savedProductAnalysis],
  );
  const savedRoleColumnKeys = useMemo(
    () =>
      savedProductAnalysis !== undefined
        ? getSavedRoleColumnKeys(savedProductAnalysis)
        : undefined,
    [savedProductAnalysis],
  );
  const { storedSettings, hasUnsavedChanges, onChangeSettings } =
    useStoredSettings<Settings>(savedSettings);
  const {
    settings,
    baseQuery,
    title,
    display,
    vizSettings,
    productAnalysis,
    query,
    datasetQuery,
    drill,
    rawSeries,
    isRunning,
    error: analysisError,
  } = useAnalysis({
    kind,
    table: eventTable,
    storedSettings,
    roleColumnKeys: savedRoleColumnKeys,
    cardId:
      saved !== undefined && !hasUnsavedChanges ? saved.card.id : undefined,
  });
  const config = getAnalysisConfig(kind);

  const mode = useMemo(
    () =>
      query !== undefined
        ? getDrillMode({
            query,
            onDrill: (clickedDrill) =>
              onChangeSettings({ drill: clickedDrill }),
          })
        : undefined,
    [query, onChangeSettings],
  );
  const drillTitle = useMemo(
    () =>
      settings?.drill != null && query !== undefined && rawSeries != null
        ? config.describeDrill(
            settings,
            getDrillValues(query, rawSeries, settings.drill),
          )
        : null,
    [config, settings, query, rawSeries],
  );
  const drillVizSettings = useMemo(
    () =>
      settings !== undefined && baseQuery !== undefined
        ? config.getDrillVizSettings(settings, baseQuery)
        : {},
    [config, settings, baseQuery],
  );

  const settingWidgets = useMemo(
    () =>
      eventTable !== undefined && settings !== undefined
        ? getAnalysisSettingWidgets(
            kind,
            { table: eventTable, metadataProvider },
            storedSettings,
            settings,
            onChangeSettings,
          )
        : undefined,
    [
      kind,
      eventTable,
      metadataProvider,
      storedSettings,
      settings,
      onChangeSettings,
    ],
  );

  const analysisCard =
    display !== undefined &&
    vizSettings !== undefined &&
    productAnalysis !== undefined
      ? buildAnalysisCard({
          name:
            saved?.card.name ??
            getNewAnalysisTitle(kind, eventTable?.display_name),
          productAnalysis,
          display,
          vizSettings,
        })
      : undefined;
  const {
    canSave,
    isSaveDisabled,
    canRename,
    saveModal,
    handleSave,
    handleCreate,
    handleReplace,
    handleRename,
    handleCloseSaveModal,
    isLocationAllowed,
  } = useSaveAnalysis({
    savedCard: saved?.card,
    card: analysisCard,
    datasetQuery,
    hasUnsavedChanges,
  });
  const { isPickerOpen, closePicker } = useAddToDashboardToast();

  const filterCount =
    baseQuery !== undefined ? Lib.filters(baseQuery, STAGE_INDEX).length : 0;

  const handleBaseQueryChange = (newBaseQuery: Lib.Query) =>
    onChangeSettings({ base_query: Lib.toJsQuery(newBaseQuery) });

  const handleFirstFilterAdd = (newBaseQuery: Lib.Query) => {
    handleBaseQueryChange(newBaseQuery);
    expandFilters();
  };

  return (
    <Stack flex={1} h="100%" gap={0} bg="background_page-secondary">
      <Stack
        className={S.header}
        gap="md"
        pl="xxl"
        pr="lg"
        pt="lg"
        pb="md"
        bg="background_page-primary"
      >
        <AnalysisTitle
          kind={kind}
          tableName={table?.display_name}
          savedName={saved?.card.name}
          onRename={canRename ? handleRename : undefined}
        />
        <AnalysisToolbar
          table={table}
          isTableLoading={isLoading}
          isTablePickerInitiallyOpened={tableId === undefined}
          settings={settings}
          options={config.options}
          display={display}
          vizSettings={vizSettings}
          query={query}
          baseQuery={baseQuery}
          areFiltersExpanded={areFiltersExpanded}
          isSetupOpen={isSetupOpen}
          canSave={canSave}
          isSaveDisabled={isSaveDisabled}
          onTableChange={onTableChange}
          onChangeSettings={onChangeSettings}
          onToggleFilters={toggleFilters}
          onAddFirstFilter={handleFirstFilterAdd}
          onToggleSetup={toggleSetup}
          onSave={handleSave}
        />
        {areFiltersExpanded && baseQuery !== undefined && filterCount > 0 && (
          <FilterPills query={baseQuery} onChange={handleBaseQueryChange} />
        )}
      </Stack>
      {tableId !== undefined && (
        <Group
          flex={1}
          mih={0}
          py="lg"
          pl="xxl"
          pr="lg"
          gap="lg"
          align="stretch"
          wrap="nowrap"
        >
          {isSetupOpen && settingWidgets !== undefined && (
            <SetupPanel widgets={settingWidgets} onClose={closeSetup} />
          )}
          <Paper withBorder radius="md" p="lg" flex={1} miw={0} display="flex">
            <LoadingAndErrorWrapper
              className={S.result}
              loading={isLoading}
              error={error}
            >
              {table !== undefined &&
                (isTableSetUp ? (
                  <AnalysisResult
                    title={title}
                    display={display}
                    rawSeries={rawSeries}
                    isRunning={isRunning}
                    error={analysisError}
                    mode={mode}
                  />
                ) : (
                  <TableNotSetUp table={table} />
                ))}
            </LoadingAndErrorWrapper>
          </Paper>
        </Group>
      )}
      {settings?.drill != null && drill !== undefined && (
        <DrillModal
          title={drillTitle}
          vizSettings={drillVizSettings}
          drill={drill}
          onClose={() => onChangeSettings({ drill: null })}
        />
      )}
      {saveModal !== undefined && (
        <SaveQuestionModal
          opened
          question={saveModal.question}
          originalQuestion={saveModal.originalQuestion}
          onCreate={handleCreate}
          onSave={handleReplace}
          onClose={handleCloseSaveModal}
          closeOnSuccess
        />
      )}
      {saved !== undefined && isPickerOpen && (
        <AddToDashSelectDashModal
          card={saved.card}
          onClose={closePicker}
          onChangeLocation={navigate}
        />
      )}
      <LeaveRouteConfirmModal
        isEnabled={saved !== undefined && hasUnsavedChanges}
        isLocationAllowed={isLocationAllowed}
      />
    </Stack>
  );
};
