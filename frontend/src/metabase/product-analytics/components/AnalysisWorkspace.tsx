import { useDisclosure } from "@mantine/hooks";
import { type ReactNode, useCallback, useMemo } from "react";
import { useLatest } from "react-use";
import { c, t } from "ttag";

import { getErrorMessage } from "metabase/api/utils";
import { LeaveRouteConfirmModal } from "metabase/common/components/LeaveConfirmModal";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { SaveQuestionModal } from "metabase/common/components/SaveQuestionModal";
import { ViewOnlyBadge } from "metabase/common/components/ViewOnlyBadge";
import { useLoadTableWithMetadata } from "metabase/common/data-studio/hooks/use-load-table-with-metadata";
import { useToast } from "metabase/common/hooks";
import { useMetadataProvider } from "metabase/metadata-store";
import {
  canDatabaseRunAnalysisKind,
  isEventTableSetUp,
} from "metabase/product-analytics-core";
import { useLocation } from "metabase/router";
import { Group, Paper, Stack } from "metabase/ui";
import type { MetabaseAccentColorKey } from "metabase/ui/colors/types";
import { is403Error } from "metabase/utils/errors";
import * as Lib from "metabase-lib";
import * as LibAnalysis from "metabase-lib/analysis";
import type {
  Card,
  JsProductAnalysis,
  ProductAnalyticsKind,
  RawSeries,
  SegmentId,
  Table,
  TableId,
  VisualizationSettings,
} from "metabase-types/api";

import { getAnalysisConfig } from "../analyses/config";
import { getColumnName } from "../columns";
import { getDrillValues } from "../drills/drill";
import { getDrillMode } from "../drills/drill-mode";
import { createNewAnalysis } from "../new-analysis";
import {
  getAnalysisRoleColumns,
  getRoleColumnChanges,
  getTableRoleColumns,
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
import { KindNotSupported } from "./KindNotSupported";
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
  tableId: TableId,
  metadataProvider: Lib.MetadataProvider,
): NewAnalysis {
  try {
    return {
      jsAnalysis: LibAnalysis.toJsAnalysis(
        createNewAnalysis(kind, tableId, metadataProvider),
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
 * below. Picking a table runs the analysis, and each change to its query
 * reruns it. A saved analysis runs its card until its query changes. It's
 * view-only, its card's result with nothing that changes the analysis, for a
 * viewer who can't load the table, and on a table an admin hid.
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
  const hiddenTableName =
    table?.data_layer === "hidden" ? table.display_name : undefined;
  const isViewOnly =
    saved !== undefined && (is403Error(error) || hiddenTableName !== undefined);
  // The metadata store leaves hidden tables out, so nothing can be built on
  // one.
  const eventTable =
    table !== undefined && !isViewOnly && canAnalyzeTable(table, kind)
      ? table
      : undefined;
  const [areFiltersExpanded, { open: expandFilters, toggle: toggleFilters }] =
    useDisclosure(false);
  // A saved analysis opens on its result. A new one opens on its setup, and
  // keeps it and the display panel open through the first save, which opens
  // the saved analysis.
  const [
    isSetupOpen,
    { open: openSetup, close: closeSetup, toggle: toggleSetup },
  ] = useDisclosure(saved === undefined || isJustCreated(location.state));
  const [isDisplayOpen, { close: closeDisplay, toggle: toggleDisplay }] =
    useDisclosure(isJustCreatedWithDisplay(location.state));
  const [isSegmentsOpen, { close: closeSegments, toggle: toggleSegments }] =
    useDisclosure(false);
  const metadataProvider = useMetadataProvider(eventTable?.db_id ?? null);
  const savedProductAnalysis = saved?.productAnalysis;
  const newAnalysis = useMemo(
    () =>
      savedProductAnalysis === undefined && eventTable !== undefined
        ? getNewAnalysis(kind, eventTable.id, metadataProvider)
        : undefined,
    [savedProductAnalysis, kind, eventTable, metadataProvider],
  );
  const {
    analysis,
    analysisInfo,
    hasUnsavedChanges,
    shouldRunSavedQuery,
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
    analysisVizSettings,
    vizSettings,
    colorSlots,
    query,
    datasetQuery,
    drill,
    rawSeries,
    dataset,
    isRunning,
    error: buildError,
    incompleteMessage,
  } = useAnalysis({
    analysis,
    analysisInfo,
    // A display change is drawn over the same result, so the card still runs.
    // A view-only analysis can't change, whatever the URL holds.
    cardId:
      saved !== undefined && (isViewOnly || shouldRunSavedQuery)
        ? saved.card.id
        : undefined,
    viewOnlyCard: isViewOnly ? saved.card : undefined,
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
      analysis !== undefined
        ? getRoleColumnChanges({ analysis, eventQuery, table: eventTable })
        : [],
    [eventTable, eventQuery, analysis],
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
    const analysisRoleColumns = getAnalysisRoleColumns(roleColumnChanges);
    onChangeAnalysis(getTableRoleColumns(roleColumnChanges));
    sendToast({
      message: t`Updated to the new event settings`,
      actionLabel: t`Undo`,
      action: () => onChangeAnalysisRef.current(analysisRoleColumns),
    });
  };

  // A rerun has no result until it finishes, so the chart and the display
  // panel keep the last run's. The panel still shows the current settings,
  // unless the last run drew another display, whose options aren't these.
  const shownRawSeries = useSettledValue(rawSeries, isRunning);
  const displayChart = useMemo(
    (): DisplayPanelChart | null =>
      shownRawSeries !== null &&
      shownRawSeries[0]?.card.display === display &&
      analysisVizSettings !== undefined &&
      vizSettings !== undefined &&
      colorSlots !== undefined
        ? {
            series: shownRawSeries,
            settings: vizSettings,
            analysisSettings: analysisVizSettings,
            colorSlots,
          }
        : null,
    [shownRawSeries, display, analysisVizSettings, vizSettings, colorSlots],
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
      analysisInfo !== undefined &&
      breakoutQuery !== undefined &&
      eventQuery !== undefined
        ? config.getDrillVizSettings(analysisInfo, {
            breakoutQuery,
            eventQuery,
          })
        : {},
    [config, analysisInfo, breakoutQuery, eventQuery],
  );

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
    name: getNewAnalysisTitle(kind, eventTable?.display_name),
    analysis,
    isIncomplete: incompleteMessage !== null,
    datasetQuery,
    display,
    vizSettings,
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
    (key: string, colorName: MetabaseAccentColorKey) =>
      onChangeAnalysis({
        "display.colors": { ...displayColors, [key]: colorName },
      }),
    [displayColors, onChangeAnalysis],
  );

  const actionsMenu = (
    <AnalysisActionsMenu
      savedCard={saved?.card}
      rawSeries={rawSeries}
      dataset={dataset}
      eventQuery={eventQuery}
      canRevert={!isViewOnly}
      onReverted={handleReverted}
    />
  );

  if (isViewOnly) {
    return (
      <ViewOnlyAnalysis
        kind={kind}
        card={saved.card}
        hiddenTableName={hiddenTableName}
        actionsMenu={actionsMenu}
        rawSeries={shownRawSeries}
        isRunning={isRunning}
        error={analysisError}
        onRename={canRename ? handleRename : undefined}
      />
    );
  }

  return (
    <SegmentDragProvider>
      <WorkspaceLayout
        card={saved?.card}
        header={
          <>
            <AnalysisTitle
              kind={kind}
              tableName={table?.display_name}
              savedName={saved?.card.name}
              moderationReviews={saved?.card.moderation_reviews}
              onRename={canRename ? handleRename : undefined}
            />
            <AnalysisToolbar
              kind={kind}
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
              eventQuery={eventQuery}
              areFiltersExpanded={areFiltersExpanded}
              isSegmentsOpen={isSegmentsOpen}
              isSetupOpen={isSetupOpen}
              canSave={canSave}
              isSaveDisabled={isSaveDisabled}
              actionsMenu={actionsMenu}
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
          </>
        }
      >
        {tableId !== undefined && (
          <WorkspaceBody>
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
                <SetupPanel
                  SetupSettings={config.SetupSettings}
                  AdvancedSettings={config.AdvancedSettings}
                  info={analysisInfo}
                  eventQuery={eventQuery}
                  onChange={onChangeAnalysis}
                  onClose={closeSetup}
                />
              )}
            <ResultPanel>
              <LoadingAndErrorWrapper
                className={S.result}
                loading={isLoading}
                error={error}
              >
                {eventTable !== undefined ? (
                  <AnalysisResult
                    title={title}
                    display={display}
                    rawSeries={shownRawSeries}
                    isRunning={isRunning}
                    error={analysisError}
                    incompleteMessage={incompleteMessage}
                    isSetupOpen={isSetupOpen}
                    onOpenSetup={openSetup}
                    mode={mode}
                    isDisplayOpen={isDisplayOpen}
                    onToggleDisplay={toggleDisplay}
                  />
                ) : (
                  table !== undefined && (
                    <UnavailableTable
                      table={table}
                      kind={kind}
                      canPickTable={onTableChange !== undefined}
                    />
                  )
                )}
              </LoadingAndErrorWrapper>
            </ResultPanel>
            {isDisplayOpen && eventTable !== undefined && (
              <DisplayPanel
                chart={displayChart}
                onChangeSettings={handleDisplaySettingsChange}
                onChangeColor={handleDisplayColorChange}
                onClose={closeDisplay}
              />
            )}
          </WorkspaceBody>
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
      </WorkspaceLayout>
    </SegmentDragProvider>
  );
};

type WorkspaceLayoutProps = {
  /** A saved analysis's card, which shows a banner while it's in the trash. */
  card: Card | undefined;
  header: ReactNode;
  children: ReactNode;
};

const WorkspaceLayout = ({ card, header, children }: WorkspaceLayoutProps) => (
  <Stack flex={1} h="100%" gap={0} bg="background_page-secondary">
    {card?.archived && <ArchivedAnalysisBanner card={card} />}
    <Stack
      className={S.header}
      gap="md"
      pl="xxl"
      pr="lg"
      pt="lg"
      pb="md"
      bg="background_page-primary"
    >
      {header}
    </Stack>
    {children}
  </Stack>
);

const canTableDatabaseRunKind = (table: Table, kind: ProductAnalyticsKind) =>
  table.db === undefined || canDatabaseRunAnalysisKind(table.db, kind);

const canAnalyzeTable = (table: Table, kind: ProductAnalyticsKind) =>
  isEventTableSetUp(table) && canTableDatabaseRunKind(table, kind);

type UnavailableTableProps = {
  table: Table;
  kind: ProductAnalyticsKind;
  canPickTable: boolean;
};

const UnavailableTable = ({
  table,
  kind,
  canPickTable,
}: UnavailableTableProps) =>
  canTableDatabaseRunKind(table, kind) ? (
    <TableNotSetUp table={table} />
  ) : (
    <KindNotSupported canPickTable={canPickTable} />
  );

const WorkspaceBody = ({ children }: { children: ReactNode }) => (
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
    {children}
  </Group>
);

const ResultPanel = ({ children }: { children: ReactNode }) => (
  <Paper withBorder radius="md" p="lg" flex={1} miw={0} display="flex">
    {children}
  </Paper>
);

type ViewOnlyAnalysisProps = {
  kind: ProductAnalyticsKind;
  card: Card;
  /** The event table's name, when it's view-only because an admin hid it. */
  hiddenTableName: string | undefined;
  actionsMenu: ReactNode;
  rawSeries: RawSeries | null;
  isRunning: boolean;
  error: string | undefined;
  onRename?: (name: string) => Promise<boolean>;
};

/**
 * A saved analysis that can't be changed: the card's name and result, drawn
 * with the card's own display and viz settings.
 */
const ViewOnlyAnalysis = ({
  kind,
  card,
  hiddenTableName,
  actionsMenu,
  rawSeries,
  isRunning,
  error,
  onRename,
}: ViewOnlyAnalysisProps) => (
  <WorkspaceLayout
    card={card}
    header={
      <Group justify="space-between" wrap="nowrap">
        <Group gap="sm" wrap="nowrap">
          <AnalysisTitle
            kind={kind}
            tableName={undefined}
            savedName={card.name}
            moderationReviews={card.moderation_reviews}
            onRename={onRename}
          />
          <ViewOnlyBadge
            message={
              hiddenTableName !== undefined
                ? c("{0} is a table name")
                    .t`One of the administrators hid the source table “${hiddenTableName}”, making this analysis view-only.`
                : undefined
            }
          />
        </Group>
        {actionsMenu}
      </Group>
    }
  >
    <WorkspaceBody>
      <ResultPanel>
        <AnalysisResult
          title={undefined}
          display={card.display}
          rawSeries={rawSeries}
          isRunning={isRunning}
          error={error}
          isDisplayOpen={false}
        />
      </ResultPanel>
    </WorkspaceBody>
  </WorkspaceLayout>
);
