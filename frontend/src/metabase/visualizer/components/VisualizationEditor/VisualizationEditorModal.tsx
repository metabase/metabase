import { useCallback, useEffect, useRef, useState } from "react";
import { useUnmount } from "react-use";
import { match } from "ts-pattern";
import { t } from "ttag";

import { useConfirmation } from "metabase/common/hooks/use-confirmation";
import { useDispatch, useSelector } from "metabase/redux";
import { Box, Center, Loader, Tabs } from "metabase/ui";
import Visualization from "metabase/visualizations/components/Visualization";
import {
  getDataSources,
  getIsDirty,
  getVisualizationTitle,
  getVisualizationType,
  getVisualizerRawSeries,
} from "metabase/visualizer/selectors";
import { canEditorAddSeries } from "metabase/visualizer/utils";
import {
  initializeVisualizer,
  resetVisualizer,
} from "metabase/visualizer/visualizer.slice";
import type {
  CardId,
  DashCardId,
  DashboardId,
  VisualizerVizDefinition,
} from "metabase-types/api";

import { VisualizerUiProvider } from "../VisualizerUiContext";

import { DataTab, type DataTabView } from "./DataTab";
import { EditorHeader } from "./EditorHeader";
import TabsS from "./EditorTabs.module.css";
import { DisplayTab, XAxisTab, YAxisTab } from "./InspectorTabs";
import { QuestionCombiner } from "./QuestionCombiner";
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
  initialState: VisualizerVizDefinition;
  dashboardId: DashboardId | undefined;
  dashcardId: DashCardId;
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
  /** PROTOTYPE: "Add" in the Data tab; without it, the tab shows a picker */
  onAddSeries?: () => void;
  onSave: (visualization: VisualizerVizDefinition) => void;
  onClose: () => void;
}

/**
 * Edits a visualization of a dashboard card: the questions that give its
 * series, the settings of each series, and the general chart settings.
 * PROTOTYPE: the settings are in a panel docked to the right of the
 * dashboard (SidebarEditor). It opens on the "Display" tab.
 */
export function VisualizationEditorModal({
  initialState,
  dashboardId,
  dashcardId,
  combineCardId,
  onCombineFailed,
  closeRequestCount = 0,
  onAddSeries,
  onSave,
  onClose,
}: VisualizationEditorModalProps) {
  const dispatch = useDispatch();
  const isDirty = useSelector(getIsDirty);
  const title = asString(useSelector(getVisualizationTitle));
  const mainSourceName = useSelector(getDataSources)[0]?.name;
  const { modalContent, show: askConfirmation } = useConfirmation();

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

  const panel = (
    <EditorPanel
      dashboardId={dashboardId}
      onAddSeries={onAddSeries}
      dataView={dataView}
      onChangeDataView={setDataView}
    />
  );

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
      <SidebarEditor
        dashcardId={dashcardId}
        // The chart shows its title as on the dashboard.
        chart={<EditorChart />}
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
      {modalContent}
    </VisualizerUiProvider>
  );
}

function EditorChart() {
  const rawSeries = useSelector(getVisualizerRawSeries);
  return rawSeries.length > 0 ? (
    <Visualization rawSeries={rawSeries} isDashboard isVisualizer showTitle />
  ) : (
    <Center h="100%">
      <Loader />
    </Center>
  );
}

function EditorPanel({
  dashboardId,
  onAddSeries,
  dataView,
  onChangeDataView,
}: {
  dashboardId: DashboardId | undefined;
  onAddSeries: (() => void) | undefined;
  /** PROTOTYPE: the view of the "Data" tab; the others hide the tabs */
  dataView: DataTabView;
  onChangeDataView: (view: DataTabView) => void;
}) {
  const display = useSelector(getVisualizationType);
  // PROTOTYPE: a number chart gets the Data tab too, to be grouped by a
  // dimension there
  const hasSeriesTab = canEditorAddSeries(display) || isNumberChart(display);
  const settingsTabs = useSettingsTabs(hasSeriesTab, true);
  const [selectedTab, setSelectedTab] = useState<string | null>(null);
  const selectedSettingsTab = settingsTabs.find(
    (settingsTab) => settingsTab.value === selectedTab,
  );
  // "Data" opens first, also for a card with one series
  const isSeriesTabSelected =
    hasSeriesTab && (selectedTab ?? SERIES_TAB) === SERIES_TAB;
  const settingsTab = isSeriesTabSelected
    ? undefined
    : (selectedSettingsTab ?? settingsTabs[0]);
  const tab = isSeriesTabSelected ? SERIES_TAB : (settingsTab?.value ?? null);

  const isSubView = isSeriesTabSelected && dataView !== "default";

  return (
    <>
      {!isSubView && (
        <Tabs
          value={tab}
          onChange={setSelectedTab}
          className={TabsS.Tabs}
          classNames={{
            list: TabsS.List,
            tab: TabsS.Tab,
            tabLabel: TabsS.TabLabel,
          }}
        >
          <Tabs.List>
            {hasSeriesTab && <Tabs.Tab value={SERIES_TAB}>{t`Data`}</Tabs.Tab>}
            {settingsTabs.map(({ value, label }) => (
              <Tabs.Tab key={value} value={value}>
                {label}
              </Tabs.Tab>
            ))}
          </Tabs.List>
        </Tabs>
      )}
      <Box className={S.PanelContent}>
        {isSeriesTabSelected && (
          <DataTab
            dashboardId={dashboardId}
            onAddSeries={onAddSeries}
            view={dataView}
            onChangeView={onChangeDataView}
          />
        )}
        {settingsTab && <SettingsTabContent tab={settingsTab} />}
      </Box>
    </>
  );
}

function SettingsTabContent({ tab }: { tab: SettingsTab }) {
  const props = { tab: tab.value, section: tab.section, widgets: tab.widgets };
  if (tab.section === t`Display`) {
    return <DisplayTab {...props} />;
  }
  if (tab.value === X_AXIS_TAB) {
    return <XAxisTab {...props} />;
  }
  if (tab.value === Y_AXIS_TAB) {
    return <YAxisTab {...props} />;
  }
  return <SettingsSection {...props} />;
}
