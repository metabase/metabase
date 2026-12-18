import { useDisclosure } from "@mantine/hooks";
import { type ReactNode, useCallback, useMemo } from "react";
import { useLatest } from "react-use";
import { c, t } from "ttag";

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
import { is403Error } from "metabase/utils/errors";
import * as Lib from "metabase-lib";
import type {
  Card,
  ProductAnalysis,
  ProductAnalyticsKind,
  RawSeries,
  SegmentId,
  Table,
  TableId,
  VisualizationSettings,
} from "metabase-types/api";

import { DATE_RANGE_SECTION } from "../analyses/common-settings";
import {
  getAnalysisConfig,
  getAnalysisSettingWidgets,
} from "../analyses/config";
import type { AnalysisSettingsByKind } from "../analyses/types";
import { buildAnalysisCard, getSavedSettings } from "../analysis-card";
import { addSegmentFilter } from "../base-query";
import { getColumnName } from "../columns";
import { getDrillValues } from "../drills/drill";
import { getDrillMode } from "../drills/drill-mode";
import {
  getAnalysisRoleColumnSettings,
  getRoleColumnChanges,
  getTableRoleColumnSettings,
} from "../role-column-changes";
import { SegmentDragProvider } from "../segment-drag";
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
import { useStoredSettings } from "../use-stored-settings";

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
 * An analysis: the title and toolbar across the top, and below them the
 * segments panel, the setup panel, the result and the display panel side by
 * side. Without a table, the toolbar's table picker opens and nothing shows
 * below. Picking a table runs the analysis, and each change to a setting the
 * query reads reruns it. A saved analysis runs its card until one of those
 * settings changes. A saved analysis is view-only, its card's result with
 * nothing that changes the analysis, for a viewer who can't load the table,
 * and on a table an admin hid.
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
  const [isSetupOpen, { close: closeSetup, toggle: toggleSetup }] =
    useDisclosure(saved === undefined || isJustCreated(location.state));
  const [isDisplayOpen, { close: closeDisplay, toggle: toggleDisplay }] =
    useDisclosure(isJustCreatedWithDisplay(location.state));
  const [isSegmentsOpen, { close: closeSegments, toggle: toggleSegments }] =
    useDisclosure(false);
  const metadataProvider = useMetadataProvider(eventTable?.db_id ?? null);
  const savedProductAnalysis = saved?.productAnalysis;
  const savedSettings = useMemo(
    () =>
      savedProductAnalysis !== undefined
        ? getSavedSettings(savedProductAnalysis)
        : undefined,
    [savedProductAnalysis],
  );
  const {
    storedSettings,
    hasUnsavedChanges,
    hasUnsavedQueryChanges,
    onChangeSettings,
    onDiscardChanges,
  } = useStoredSettings<Settings>(savedSettings);
  const handleReverted = useDiscardChangesOnReload(
    saved?.card,
    onDiscardChanges,
  );
  const {
    settings,
    baseQuery,
    title,
    display,
    analysisVizSettings,
    vizSettings,
    colorSlots,
    productAnalysis,
    query,
    datasetQuery,
    drill,
    rawSeries,
    dataset,
    isRunning,
    error: analysisError,
  } = useAnalysis({
    kind,
    table: eventTable,
    storedSettings,
    // A display change is drawn over the same result, so the card still runs.
    // A view-only analysis can't change, whatever the URL holds.
    cardId:
      saved !== undefined && (isViewOnly || !hasUnsavedQueryChanges)
        ? saved.card.id
        : undefined,
    viewOnlyCard: isViewOnly ? saved.card : undefined,
  });
  const config = getAnalysisConfig(kind);
  const [sendToast] = useToast();

  const roleColumnChanges = useMemo(
    () =>
      eventTable !== undefined &&
      baseQuery !== undefined &&
      settings !== undefined
        ? getRoleColumnChanges({
            query: baseQuery,
            table: eventTable,
            settings,
          })
        : [],
    [eventTable, baseQuery, settings],
  );
  // A saved analysis keeps its person column, which can differ from the
  // table's.
  const personColumnName = useMemo(
    () =>
      baseQuery !== undefined && settings !== undefined
        ? getColumnName(baseQuery, settings["columns.person"])
        : null,
    [baseQuery, settings],
  );
  // The toast's undo runs later, after other changes may have been made.
  const onChangeSettingsRef = useLatest(onChangeSettings);
  const handleUpdateRoleColumns = () => {
    const analysisRoleColumnSettings =
      getAnalysisRoleColumnSettings(roleColumnChanges);
    onChangeSettings(getTableRoleColumnSettings(roleColumnChanges));
    sendToast({
      message: t`Updated to the new event settings`,
      actionLabel: t`Undo`,
      action: () => onChangeSettingsRef.current(analysisRoleColumnSettings),
    });
  };

  // A rerun has no result until it finishes, so the chart and the display
  // panel keep the last run's. The panel still shows the current settings.
  const shownRawSeries = useSettledValue(rawSeries, isRunning);
  const displayChart = useMemo(
    (): DisplayPanelChart | null =>
      shownRawSeries !== null &&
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
    [shownRawSeries, analysisVizSettings, vizSettings, colorSlots],
  );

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

  const setupWidgets = useMemo(
    () =>
      settingWidgets?.filter((widget) => widget.section !== DATE_RANGE_SECTION),
    [settingWidgets],
  );
  const getDateRangeWidgets = useCallback(
    (
      changes: Partial<Settings>,
      onChange: (changes: Partial<Settings>) => void,
    ) =>
      eventTable !== undefined && settings !== undefined
        ? getAnalysisSettingWidgets(
            kind,
            { table: eventTable, metadataProvider },
            storedSettings,
            { ...settings, ...changes },
            onChange,
          ).filter((widget) => widget.section === DATE_RANGE_SECTION)
        : [],
    [kind, eventTable, metadataProvider, storedSettings, settings],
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
    baseQuery !== undefined ? Lib.filters(baseQuery, STAGE_INDEX).length : 0;

  const handleBaseQueryChange = (newBaseQuery: Lib.Query) =>
    onChangeSettings({ base_query: Lib.toJsQuery(newBaseQuery) });

  const handleFilterAdd = (newBaseQuery: Lib.Query) => {
    handleBaseQueryChange(newBaseQuery);
    expandFilters();
  };

  const handleFilterBySegment = (segmentId: SegmentId) => {
    const newBaseQuery =
      baseQuery !== undefined ? addSegmentFilter(baseQuery, segmentId) : null;
    if (newBaseQuery !== null) {
      handleFilterAdd(newBaseQuery);
    }
  };

  const handleDisplaySettingsChange = useCallback(
    (displaySettings: VisualizationSettings) =>
      onChangeSettings({ "display.settings": displaySettings }),
    [onChangeSettings],
  );

  const displayColors = settings?.["display.colors"];
  const handleDisplayColorChange = useCallback(
    (key: string, color: string) =>
      onChangeSettings({
        "display.colors": { ...displayColors, [key]: color },
      }),
    [displayColors, onChangeSettings],
  );

  const actionsMenu = (
    <AnalysisActionsMenu
      savedCard={saved?.card}
      rawSeries={rawSeries}
      dataset={dataset}
      baseQuery={baseQuery}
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
              settings={settings}
              options={config.options}
              display={display}
              vizSettings={vizSettings}
              query={query}
              baseQuery={baseQuery}
              areFiltersExpanded={areFiltersExpanded}
              isSegmentsOpen={isSegmentsOpen}
              isSetupOpen={isSetupOpen}
              canSave={canSave}
              isSaveDisabled={isSaveDisabled}
              actionsMenu={actionsMenu}
              roleColumnChanges={roleColumnChanges}
              getDateRangeWidgets={getDateRangeWidgets}
              onTableChange={onTableChange}
              onChangeSettings={onChangeSettings}
              onToggleFilters={toggleFilters}
              onAddFilter={handleFilterAdd}
              onToggleSegments={toggleSegments}
              onToggleSetup={toggleSetup}
              onSave={handleSave}
              onUpdateRoleColumns={handleUpdateRoleColumns}
            />
            {areFiltersExpanded &&
              baseQuery !== undefined &&
              filterCount > 0 && (
                <FilterPills
                  query={baseQuery}
                  onChange={handleBaseQueryChange}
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
            {isSetupOpen && setupWidgets !== undefined && (
              <SetupPanel widgets={setupWidgets} onClose={closeSetup} />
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
        {settings?.drill != null &&
          drill !== undefined &&
          eventTable !== undefined && (
            <DrillModal
              title={drillTitle}
              table={eventTable}
              personColumnName={personColumnName}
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
