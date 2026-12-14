import { useDisclosure } from "@mantine/hooks";
import { useCallback, useMemo } from "react";
import { useLatest } from "react-use";
import { t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { SaveQuestionModal } from "metabase/common/components/SaveQuestionModal";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata";
import { useToast } from "metabase/common/hooks";
import { useMetadataProvider } from "metabase/metadata-store";
import { isEventTableSetUp } from "metabase/product-analytics-core";
import { useLocation } from "metabase/router";
import { Group, Paper, Stack } from "metabase/ui";
import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import type {
  Card,
  JsProductAnalysis,
  ProductAnalyticsKind,
  SegmentId,
  Table,
  TableId,
  VisualizationSettings,
} from "metabase-types/api";

import { getAnalysisConfig } from "../analyses/config";
import { buildAnalysisCard } from "../analysis-card";
import { getColumnName } from "../columns";
import { getDrillValues } from "../drills/drill";
import { getDrillMode } from "../drills/drill-mode";
import { createNewAnalysis } from "../new-analysis";
import {
  getAnalysisRoleColumnSettings,
  getRoleColumnChanges,
  getTableRoleColumnSettings,
} from "../role-column-changes";
import { SegmentDragProvider } from "../segment-drag";
import { addSegmentFilter } from "../segments";
import {
  JUST_CREATED_STATE,
  JUST_CREATED_WITH_DISPLAY_STATE,
  isJustCreated,
  isJustCreatedWithDisplay,
} from "../use-add-to-dashboard-toast";
import { useAnalysis } from "../use-analysis";
import { useDiscardChangesOnReload } from "../use-discard-changes-on-reload";
import { useSaveAnalysis } from "../use-save-analysis";
import { useSettledValue } from "../use-settled-value";
import { useStoredAnalysis } from "../use-stored-analysis";

import { AnalysisActionsMenu } from "./AnalysisActionsMenu";
import { AnalysisResult } from "./AnalysisResult";
import { AnalysisTitle, getNewAnalysisTitle } from "./AnalysisTitle";
import { AnalysisToolbar } from "./AnalysisToolbar";
import S from "./AnalysisWorkspace.module.css";
import { ArchivedAnalysisBanner } from "./ArchivedAnalysisBanner";
import { DisplayPanel, type DisplayPanelChart } from "./DisplayPanel";
import { DrillModal } from "./DrillModal";
import { FilterPills } from "./FilterPills";
import { SetupPanel } from "./SetupPanel";
import { TableNotSetUp } from "./TableNotSetUp";
import { SegmentsPanel } from "./segments/SegmentsPanel";

const STAGE_INDEX = -1;

type SavedAnalysis = {
  card: Card;
  productAnalysis: JsProductAnalysis;
};

type NewAnalysis =
  | { jsAnalysis: JsProductAnalysis; error?: never }
  | { jsAnalysis?: never; error: unknown };

function getNewAnalysis(
  kind: ProductAnalyticsKind,
  table: Table,
  metadataProvider: Lib.MetadataProvider,
): NewAnalysis {
  try {
    return {
      jsAnalysis: LibAnalysis.toJsAnalysis(
        createNewAnalysis(kind, table, metadataProvider),
      ),
    };
  } catch (error) {
    return { error };
  }
}

type AnalysisWorkspaceProps = {
  kind: ProductAnalyticsKind;
  tableId: TableId | undefined;
  /** A saved analysis: its card, and the card's `product_analysis`. */
  saved?: SavedAnalysis;
  /** For a new analysis, where the toolbar's picker picks the table. */
  onTableChange?: (tableId: TableId) => void;
};

/**
 * An analysis: the title and toolbar across the top, and below them the
 * segments panel, the setup panel, the result and the display panel side by
 * side. Without a table, the toolbar's table picker opens and nothing shows
 * below. Picking a table runs the analysis, and each change to a setting the
 * query reads reruns it. A saved analysis runs its card until one of those
 * settings changes.
 */
export const AnalysisWorkspace = ({
  kind,
  tableId,
  saved,
  onTableChange,
}: AnalysisWorkspaceProps) => {
  const location = useLocation();
  // Filters can use the columns of the tables the event table links to.
  const { table, isLoading, error } = useLoadTableWithMetadata(tableId, {
    includeForeignTables: true,
  });
  const isTableSetUp = table !== undefined && isEventTableSetUp(table);
  const eventTable = isTableSetUp ? table : undefined;
  const [areFiltersExpanded, { open: expandFilters, toggle: toggleFilters }] =
    useDisclosure(false);
  // A saved analysis opens on its result. A new one opens on its setup, and
  // keeps it and the display panel open through the first save, which opens
  // the saved analysis.
  const [isSetupOpen, { close: closeSetup, toggle: toggleSetup }] =
    useDisclosure(saved === undefined || isJustCreated(location.state));
  const [isDisplayOpen, { close: closeDisplay, toggle: toggleDisplay }] =
    useDisclosure(isJustCreatedWithDisplay(location.state));
  const [isSegmentsOpen, { close: closeSegments, toggle: toggleSegments }] =
    useDisclosure(false);
  const metadataProvider = useMetadataProvider(eventTable?.db_id ?? null);
  const savedProductAnalysis = saved?.productAnalysis;
  const newAnalysis = useMemo(
    () =>
      savedProductAnalysis === undefined && eventTable !== undefined
        ? getNewAnalysis(kind, eventTable, metadataProvider)
        : undefined,
    [savedProductAnalysis, kind, eventTable, metadataProvider],
  );
  const {
    analysis,
    analysisInfo,
    hasUnsavedChanges,
    hasUnsavedQueryChanges,
    onChangeAnalysis,
    onDiscardChanges,
  } = useStoredAnalysis({
    savedAnalysis:
      eventTable !== undefined
        ? (savedProductAnalysis ?? newAnalysis?.jsAnalysis)
        : undefined,
    metadataProvider,
  });
  const handleReverted = useDiscardChangesOnReload(
    saved?.card,
    onDiscardChanges,
  );
  const {
    filterQuery,
    breakoutQuery,
    eventQuery,
    title,
    display,
    derivedVizSettings,
    vizSettings,
    colorSlots,
    productAnalysis,
    query,
    datasetQuery,
    drill,
    rawSeries,
    dataset,
    isRunning,
    error: buildError,
  } = useAnalysis({
    analysis,
    analysisInfo,
    // A display change is drawn over the same result, so the card still runs.
    cardId:
      saved !== undefined && !hasUnsavedQueryChanges
        ? saved.card.id
        : undefined,
  });
  const analysisError =
    newAnalysis?.error !== undefined
      ? getErrorMessage(newAnalysis.error)
      : buildError;
  const config = getAnalysisConfig(kind);
  const [sendToast] = useToast();

  const roleColumnChanges = useMemo(
    () =>
      eventTable !== undefined &&
      eventQuery !== undefined &&
      analysisInfo !== undefined
        ? getRoleColumnChanges({
            query: eventQuery,
            table: eventTable,
            settings: analysisInfo,
          })
        : [],
    [eventTable, eventQuery, analysisInfo],
  );
  // A saved analysis keeps its person column, which can differ from the
  // table's.
  const personColumnName = useMemo(
    () =>
      eventQuery !== undefined && analysisInfo !== undefined
        ? getColumnName(eventQuery, analysisInfo["columns.person"])
        : null,
    [eventQuery, analysisInfo],
  );
  // The toast's undo runs later, after other changes may have been made.
  const onChangeAnalysisRef = useLatest(onChangeAnalysis);
  const handleUpdateRoleColumns = () => {
    const analysisRoleColumnSettings =
      getAnalysisRoleColumnSettings(roleColumnChanges);
    onChangeAnalysis(getTableRoleColumnSettings(roleColumnChanges));
    sendToast({
      message: t`Updated to the new event settings`,
      actionLabel: t`Undo`,
      action: () => onChangeAnalysisRef.current(analysisRoleColumnSettings),
    });
  };

  // A rerun has no result until it finishes, so the chart and the display
  // panel keep the last run's. The panel still shows the current settings.
  const shownRawSeries = useSettledValue(rawSeries, isRunning);
  const displayChart = useMemo(
    (): DisplayPanelChart | null =>
      shownRawSeries !== null &&
      derivedVizSettings !== undefined &&
      vizSettings !== undefined &&
      colorSlots !== undefined
        ? {
            series: shownRawSeries,
            settings: vizSettings,
            derivedSettings: derivedVizSettings,
            colorSlots,
          }
        : null,
    [shownRawSeries, derivedVizSettings, vizSettings, colorSlots],
  );

  const mode = useMemo(
    () =>
      query !== undefined
        ? getDrillMode({
            query,
            onDrill: (clickedDrill) =>
              onChangeAnalysis({ drill: clickedDrill }),
          })
        : undefined,
    [query, onChangeAnalysis],
  );
  const drillTitle = useMemo(
    () =>
      analysisInfo?.drill != null && query !== undefined && rawSeries != null
        ? config.describeDrill(
            analysisInfo,
            getDrillValues(query, rawSeries, analysisInfo.drill),
          )
        : null,
    [config, analysisInfo, query, rawSeries],
  );
  const drillVizSettings = useMemo(
    () =>
      analysisInfo !== undefined && breakoutQuery !== undefined
        ? config.getDrillVizSettings(analysisInfo, breakoutQuery)
        : {},
    [config, analysisInfo, breakoutQuery],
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
    createdState: isDisplayOpen
      ? JUST_CREATED_WITH_DISPLAY_STATE
      : JUST_CREATED_STATE,
  });

  const filterCount =
    filterQuery !== undefined
      ? Lib.filters(filterQuery, STAGE_INDEX).length
      : 0;

  const handleFilterQueryChange = (newFilterQuery: Lib.Query) =>
    onChangeAnalysis({ filters: Lib.filters(newFilterQuery, STAGE_INDEX) });

  const handleFilterAdd = (newFilterQuery: Lib.Query) => {
    handleFilterQueryChange(newFilterQuery);
    expandFilters();
  };

  const handleFilterBySegment = (segmentId: SegmentId) => {
    const newFilterQuery =
      filterQuery !== undefined
        ? addSegmentFilter(filterQuery, segmentId)
        : null;
    if (newFilterQuery !== null) {
      handleFilterAdd(newFilterQuery);
    }
  };

  const handleDisplaySettingsChange = useCallback(
    (displaySettings: VisualizationSettings) =>
      onChangeAnalysis({ "display.settings": displaySettings }),
    [onChangeAnalysis],
  );

  const displayColors = analysisInfo?.["display.colors"];
  const handleDisplayColorChange = useCallback(
    (key: string, color: string) =>
      onChangeAnalysis({
        "display.colors": { ...displayColors, [key]: color },
      }),
    [displayColors, onChangeAnalysis],
  );

  return (
    <SegmentDragProvider>
      <Stack flex={1} h="100%" gap={0} bg="background_page-secondary">
        {saved?.card.archived && <ArchivedAnalysisBanner card={saved.card} />}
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
            moderationReviews={saved?.card.moderation_reviews}
            onRename={canRename ? handleRename : undefined}
          />
          <AnalysisToolbar
            table={table}
            isTableLoading={isLoading}
            isTablePickerInitiallyOpened={tableId === undefined}
            analysisInfo={analysisInfo}
            options={config.options}
            display={display}
            vizSettings={vizSettings}
            query={query}
            filterQuery={filterQuery}
            breakoutQuery={breakoutQuery}
            areFiltersExpanded={areFiltersExpanded}
            isSegmentsOpen={isSegmentsOpen}
            isSetupOpen={isSetupOpen}
            canSave={canSave}
            isSaveDisabled={isSaveDisabled}
            actionsMenu={
              <AnalysisActionsMenu
                savedCard={saved?.card}
                rawSeries={rawSeries}
                dataset={dataset}
                eventQuery={eventQuery}
                onReverted={handleReverted}
              />
            }
            roleColumnChanges={roleColumnChanges}
            onTableChange={onTableChange}
            onChangeAnalysis={onChangeAnalysis}
            onToggleFilters={toggleFilters}
            onAddFilter={handleFilterAdd}
            onToggleSegments={toggleSegments}
            onToggleSetup={toggleSetup}
            onSave={handleSave}
            onUpdateRoleColumns={handleUpdateRoleColumns}
          />
          {areFiltersExpanded &&
            filterQuery !== undefined &&
            filterCount > 0 && (
              <FilterPills
                query={filterQuery}
                onChange={handleFilterQueryChange}
              />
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
            {isSegmentsOpen && eventTable !== undefined && (
              <SegmentsPanel
                table={eventTable}
                metadataProvider={metadataProvider}
                onFilterBySegment={handleFilterBySegment}
                onClose={closeSegments}
              />
            )}
            {isSetupOpen &&
              analysisInfo !== undefined &&
              eventQuery !== undefined && (
                <SetupPanel onClose={closeSetup}>
                  <config.SetupSettings
                    info={analysisInfo}
                    eventQuery={eventQuery}
                    onChange={onChangeAnalysis}
                  />
                </SetupPanel>
              )}
            <Paper
              withBorder
              radius="md"
              p="lg"
              flex={1}
              miw={0}
              display="flex"
            >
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
                      rawSeries={shownRawSeries}
                      isRunning={isRunning}
                      error={analysisError}
                      mode={mode}
                      isDisplayOpen={isDisplayOpen}
                      onToggleDisplay={toggleDisplay}
                    />
                  ) : (
                    <TableNotSetUp table={table} />
                  ))}
              </LoadingAndErrorWrapper>
            </Paper>
            {isDisplayOpen && isTableSetUp && (
              <DisplayPanel
                chart={displayChart}
                onChangeSettings={handleDisplaySettingsChange}
                onChangeColor={handleDisplayColorChange}
                onClose={closeDisplay}
              />
            )}
          </Group>
        )}
        {analysisInfo?.drill != null &&
          drill !== undefined &&
          eventTable !== undefined && (
            <DrillModal
              title={drillTitle}
              table={eventTable}
              personColumnName={personColumnName}
              vizSettings={drillVizSettings}
              drill={drill}
              onClose={() => onChangeAnalysis({ drill: null })}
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
        <LeaveRouteConfirmModal
          isEnabled={!saved?.card.archived && hasUnsavedChanges}
          isLocationAllowed={isLocationAllowed}
        />
      </Stack>
    </SegmentDragProvider>
  );
};
