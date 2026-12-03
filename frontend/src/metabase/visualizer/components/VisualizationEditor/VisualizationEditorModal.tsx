import { useCallback, useEffect, useRef, useState } from "react";
import { useUnmount } from "react-use";
import { match } from "ts-pattern";
import { t } from "ttag";
import _ from "underscore";

import { useConfirmation } from "metabase/common/hooks/use-confirmation";
import {
  VISUALIZATION_EDITOR_LAYOUT,
  usePrototypeSetting,
} from "metabase/prototype";
import { useDispatch, useSelector } from "metabase/redux";
import { Box, Center, Flex, Loader, Modal, Tabs } from "metabase/ui";
import Visualization from "metabase/visualizations/components/Visualization";
import {
  getCurrentVisualizerState,
  getDataSources,
  getIsDirty,
  getUsedDataSources,
  getVisualizationTitle,
  getVisualizationType,
  getVisualizerRawSeries,
} from "metabase/visualizer/selectors";
import {
  canEditorAddSeries,
  isVisualizerSupportedVisualization,
} from "metabase/visualizer/utils";
import {
  initializeVisualizer,
  resetVisualizer,
  setDisplay,
} from "metabase/visualizer/visualizer.slice";
import { isCartesianChart } from "metabase/viz-core";
import type {
  CardId,
  DashCardId,
  DashboardId,
  VisualizationDisplay,
  VisualizerVizDefinition,
} from "metabase-types/api";

import { Header } from "../Header";
import { VisualizationPicker } from "../VisualizationPicker";
import { VisualizerUiProvider } from "../VisualizerUiContext";

import { DataTab, type DataTabView } from "./DataTab";
import { DirectEditor, type DirectEditorAnchor } from "./DirectEditor";
import { EditorHeader } from "./EditorHeader";
import TabsS from "./EditorTabs.module.css";
import { FloatingEditor } from "./FloatingEditor";
import { InspectorEditor } from "./InspectorEditor";
import { DisplayTab, XAxisTab, YAxisTab } from "./InspectorTabs";
import { QuestionCombiner } from "./QuestionCombiner";
import { SeriesManager } from "./SeriesManager";
import { SidebarEditor } from "./SidebarEditor";
import S from "./VisualizationEditor.module.css";
import { isNumberChart } from "./card-axis";
import {
  SettingsSection,
  type SettingsTab,
  X_AXIS_TAB,
  Y_AXIS_TAB,
  asString,
  useSettingsTabs,
} from "./settings";

const SERIES_TAB = "series";

export type VisualizationEditorMode = "series" | "appearance";

interface VisualizationEditorModalProps {
  /** PROTOTYPE: not used any more: the editor always opens on "Display". */
  mode: VisualizationEditorMode;
  initialState: VisualizerVizDefinition;
  dashboardId: DashboardId | undefined;
  dashcardId: DashCardId;
  /** PROTOTYPE: where the card was clicked; the "Direct manipulation" popover opens there */
  anchor?: DirectEditorAnchor;
  /**
   * PROTOTYPE: a question dropped on the card. The editor shows no UI: it adds
   * the question to the chart, saves, and closes.
   */
  combineCardId?: CardId;
  /** PROTOTYPE: the question in `combineCardId` can't be added to the chart */
  onCombineFailed?: (message: string) => void;
  /**
   * PROTOTYPE: goes up by one each time the dashboard asks the editor to
   * close, for example after a click on its empty space. The editor closes as
   * with its own close button, so it asks first when there are changes.
   */
  closeRequestCount?: number;
  onSave: (visualization: VisualizerVizDefinition) => void;
  onClose: () => void;
}

/**
 * Edits a visualization of a dashboard card: the questions that give its
 * series, the settings of each series, and the general chart settings.
 * It opens on the "Display" tab.
 */
export function VisualizationEditorModal({
  initialState,
  dashboardId,
  dashcardId,
  anchor,
  combineCardId,
  onCombineFailed,
  closeRequestCount = 0,
  onSave,
  onClose,
}: VisualizationEditorModalProps) {
  const dispatch = useDispatch();
  const [layout] = usePrototypeSetting(VISUALIZATION_EDITOR_LAYOUT);
  const isDirty = useSelector(getIsDirty);
  const title = asString(useSelector(getVisualizationTitle));
  const mainSourceName = useSelector(getDataSources)[0]?.name;
  const { modalContent, show: askConfirmation } = useConfirmation();

  // PROTOTYPE: the "Direct manipulation" version starts as a popover. Its
  // "All options" and "Edit data" buttons replace it with the sidebar, on the
  // tab that `mode` selects.
  const [directSidebarMode, setDirectSidebarMode] =
    useState<VisualizationEditorMode | null>(null);
  const isDirectPopover = layout === "direct" && directSidebarMode == null;
  const isSidebar =
    layout === "sidebar" || (layout === "direct" && directSidebarMode != null);
  const [dataView, setDataView] = useState<DataTabView>("default");
  const subView = match(dataView)
    .with("default", () => undefined)
    .with("dimensions", () => ({
      title: t`All dimensions`,
      onBack: () => setDataView("default"),
    }))
    .with("add-series", () => ({
      title: t`Add series`,
      onBack: () => setDataView("default"),
    }))
    .exhaustive();
  const visualizerState = useSelector(getCurrentVisualizerState);
  const display = useSelector(getVisualizationType);

  useEffect(() => {
    dispatch(initializeVisualizer({ state: initialState }));
    // Initialize once, when the editor opens.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useUnmount(() => {
    dispatch(resetVisualizer());
  });

  // The title of a chart defaults to the name of its main question. Store it,
  // so that the dashboard card keeps that title after the save. With several
  // questions the computed title is empty, so use the main question name.
  const getVisualizationToSave = useCallback(
    (visualization: VisualizerVizDefinition) => ({
      ...visualization,
      settings: {
        ...visualization.settings,
        "card.title":
          asString(visualization.settings["card.title"]) ??
          title ??
          mainSourceName,
      },
    }),
    [title, mainSourceName],
  );

  const confirmClose = useCallback(
    (close: () => void) => {
      if (!isDirty) {
        close();
        return;
      }
      askConfirmation({
        title: t`Are you sure you want to leave?`,
        message: t`Any unsaved changes will be lost.`,
        confirmButtonText: t`Close`,
        onConfirm: close,
      });
    },
    [askConfirmation, isDirty],
  );

  const lastCloseRequestCount = useRef(closeRequestCount);
  useEffect(() => {
    if (closeRequestCount !== lastCloseRequestCount.current) {
      lastCloseRequestCount.current = closeRequestCount;
      confirmClose(onClose);
    }
  }, [closeRequestCount, confirmClose, onClose]);

  // The popover has no Save button: closing it keeps the changes.
  const handleDismissPopover = () => {
    if (isDirty) {
      onSave(
        getVisualizationToSave(
          _.pick(visualizerState, [
            "display",
            "columnValuesMapping",
            "settings",
            "dimensionOverrides",
          ]),
        ),
      );
    } else {
      onClose();
    }
  };

  const panel = (
    <EditorPanel
      // the tab changes when the popover's buttons open the sidebar
      key={directSidebarMode}
      // PROTOTYPE: the panel opens on "Display". Only the popover's "Edit
      // data" button opens it on "Data".
      mode={directSidebarMode ?? "appearance"}
      dashboardId={dashboardId}
      hasNewStyle={layout !== "modal"}
      dataView={dataView}
      onChangeDataView={setDataView}
    />
  );

  const headerProps = {
    className: S.Header,
    saveLabel: t`Save`,
    showDataSidebarToggle: false,
  };

  if (combineCardId != null) {
    return (
      <VisualizerUiProvider>
        <QuestionCombiner
          cardId={combineCardId}
          onCombined={(visualization) =>
            onSave(getVisualizationToSave(visualization))
          }
          onFailed={(message) => {
            onCombineFailed?.(message);
            onClose();
          }}
        />
      </VisualizerUiProvider>
    );
  }

  return (
    <VisualizerUiProvider>
      {layout === "floating" && (
        <FloatingEditor
          dashcardId={dashcardId}
          // The chart shows its title as on the dashboard.
          chart={<EditorChart showTitle />}
          renderHeader={(animateOut) => (
            <EditorHeader
              subView={subView}
              onSave={(visualization) =>
                animateOut(() => onSave(getVisualizationToSave(visualization)))
              }
              onClose={() => confirmClose(() => animateOut(onClose))}
            />
          )}
          panel={panel}
        />
      )}
      {layout === "inspector" && (
        <InspectorEditor
          dashcardId={dashcardId}
          // The chart shows its title as on the dashboard.
          chart={<EditorChart showTitle />}
          header={
            <EditorHeader
              subView={subView}
              onSave={(visualization) =>
                onSave(getVisualizationToSave(visualization))
              }
              onClose={() => confirmClose(onClose)}
            />
          }
          panel={panel}
        />
      )}
      {isDirectPopover && (
        <DirectEditor
          dashcardId={dashcardId}
          anchor={anchor}
          // The chart shows its title as on the dashboard.
          chart={<EditorChart showTitle />}
          onDismiss={handleDismissPopover}
          onShowAllOptions={() => setDirectSidebarMode("appearance")}
          // only the charts with an x-axis have a Data tab
          onEditData={
            canEditorAddSeries(display)
              ? () => setDirectSidebarMode("series")
              : undefined
          }
        />
      )}
      {isSidebar && (
        <SidebarEditor
          dashcardId={dashcardId}
          // The chart shows its title as on the dashboard.
          chart={<EditorChart showTitle />}
          header={
            <EditorHeader
              subView={subView}
              onSave={(visualization) =>
                onSave(getVisualizationToSave(visualization))
              }
              onClose={() => confirmClose(onClose)}
            />
          }
          panel={panel}
        />
      )}
      {layout === "modal" && (
        <Modal
          opened
          size="100%"
          withCloseButton={false}
          padding={0}
          onClose={() => confirmClose(onClose)}
          styles={{ content: { overflow: "hidden" } }}
        >
          <Box className={S.Root}>
            <Header
              {...headerProps}
              onSave={(visualization) =>
                onSave(getVisualizationToSave(visualization))
              }
              onClose={() => confirmClose(onClose)}
            />
            <Box className={S.EditorLayout}>
              <Box className={S.Chart}>
                <EditorChart />
              </Box>
              <Flex className={S.Footer} px="xl" py="md">
                <ChartTypePicker />
              </Flex>
              <Box className={S.Panel}>{panel}</Box>
            </Box>
          </Box>
        </Modal>
      )}
      {modalContent}
    </VisualizerUiProvider>
  );
}

function EditorChart({ showTitle = false }: { showTitle?: boolean }) {
  const rawSeries = useSelector(getVisualizerRawSeries);
  return rawSeries.length > 0 ? (
    <Visualization
      rawSeries={rawSeries}
      isDashboard
      isVisualizer
      showTitle={showTitle}
    />
  ) : (
    <Center h="100%">
      <Loader />
    </Center>
  );
}

function ChartTypePicker() {
  const dispatch = useDispatch();
  const display = useSelector(getVisualizationType);
  const dataSourceCount = useSelector(getUsedDataSources).length;

  const handleChangeDisplay = useCallback(
    (nextDisplay: string) => {
      // The picker offers only keys of the visualization registry, and those
      // are displays, but the segmented control gives a plain string.
      dispatch(setDisplay(nextDisplay as VisualizationDisplay));
    },
    [dispatch],
  );

  // The picker offers only the chart types of the visualizer. A card with
  // another chart type keeps its type.
  return display && isVisualizerSupportedVisualization(display) ? (
    <VisualizationPicker
      value={display}
      onChange={handleChangeDisplay}
      // A chart with several questions shares one x-axis, so it can only
      // switch between the chart types with an x-axis.
      filter={dataSourceCount > 1 ? isCartesianChart : undefined}
    />
  ) : null;
}

function EditorPanel({
  mode,
  dashboardId,
  hasNewStyle,
  dataView,
  onChangeDataView,
}: {
  mode: VisualizationEditorMode;
  dashboardId: DashboardId | undefined;
  /** PROTOTYPE: the new tab design, with a tab for each axis */
  hasNewStyle: boolean;
  /** PROTOTYPE: the view of the "Data" tab; the others hide the tabs */
  dataView: DataTabView;
  onChangeDataView: (view: DataTabView) => void;
}) {
  const display = useSelector(getVisualizationType);
  // PROTOTYPE: a number chart gets the Data tab too, to be grouped by a
  // dimension there
  const hasSeriesTab = canEditorAddSeries(display) || isNumberChart(display);
  const settingsTabs = useSettingsTabs(hasSeriesTab, hasNewStyle);
  const [selectedTab, setSelectedTab] = useState<string | null>(
    mode === "series" ? SERIES_TAB : null,
  );
  const selectedSettingsTab = settingsTabs.find(
    (settingsTab) => settingsTab.value === selectedTab,
  );
  const isSeriesTabSelected =
    hasSeriesTab &&
    (selectedTab === SERIES_TAB ||
      (selectedSettingsTab == null && mode === "series"));
  const settingsTab = isSeriesTabSelected
    ? undefined
    : (selectedSettingsTab ?? settingsTabs[0]);
  const tab = isSeriesTabSelected ? SERIES_TAB : (settingsTab?.value ?? null);

  const isSubView =
    hasNewStyle && isSeriesTabSelected && dataView !== "default";

  return (
    <>
      {!isSubView && (
        <Tabs
          value={tab}
          onChange={setSelectedTab}
          {...(hasNewStyle
            ? {
                className: TabsS.Tabs,
                classNames: {
                  list: TabsS.List,
                  tab: TabsS.Tab,
                  tabLabel: TabsS.TabLabel,
                },
              }
            : { px: "lg", pt: "md" })}
        >
          <Tabs.List>
            {settingsTabs.map(({ value, label }) => (
              <Tabs.Tab key={value} value={value}>
                {label}
              </Tabs.Tab>
            ))}
            {/* "Display" is the first tab and "Data" the last */}
            {hasSeriesTab && <Tabs.Tab value={SERIES_TAB}>{t`Data`}</Tabs.Tab>}
          </Tabs.List>
        </Tabs>
      )}
      <Box className={S.PanelContent}>
        {isSeriesTabSelected &&
          (hasNewStyle ? (
            <DataTab
              dashboardId={dashboardId}
              view={dataView}
              onChangeView={onChangeDataView}
            />
          ) : (
            <SeriesManager dashboardId={dashboardId} />
          ))}
        {settingsTab && (
          <SettingsTabContent tab={settingsTab} hasNewStyle={hasNewStyle} />
        )}
      </Box>
    </>
  );
}

function SettingsTabContent({
  tab,
  hasNewStyle,
}: {
  tab: SettingsTab;
  /** PROTOTYPE: the Display and axis tabs laid out after the new design */
  hasNewStyle: boolean;
}) {
  const props = { tab: tab.value, section: tab.section, widgets: tab.widgets };
  if (hasNewStyle && tab.section === t`Display`) {
    return <DisplayTab {...props} />;
  }
  if (hasNewStyle && tab.value === X_AXIS_TAB) {
    return <XAxisTab {...props} />;
  }
  if (hasNewStyle && tab.value === Y_AXIS_TAB) {
    return <YAxisTab {...props} />;
  }
  return <SettingsSection {...props} />;
}
