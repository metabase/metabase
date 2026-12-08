import { memo, useCallback, useEffect, useMemo, useRef } from "react";
import { t } from "ttag";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { SidebarContent } from "metabase/common/components/SidebarContent";
import CS from "metabase/css/core/index.css";
import { useDispatch, useSelector } from "metabase/redux";
import { QuestionChartSettings } from "metabase/visualizations/components/ChartSettings";
import { visualizations } from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type { Dataset, VisualizationSettings } from "metabase-types/api";

import {
  onReplaceAllVisualizationSettings,
  renameColumnFromTitle,
} from "../../../actions";
import { onCloseChartSettings, onOpenChartType } from "../../../store/actions";
import {
  getUiControls,
  getVisualizationSettings,
} from "../../../store/selectors";
import { getColumnTitle } from "../../../utils/column-title-rename";

function getChangedTitleKeys(
  settings: VisualizationSettings,
  nextSettings: VisualizationSettings,
) {
  const columnKeys = new Set([
    ...Object.keys(settings.column_settings ?? {}),
    ...Object.keys(nextSettings.column_settings ?? {}),
  ]);
  return [...columnKeys].filter(
    (columnKey) =>
      getColumnTitle(settings, columnKey) !==
      getColumnTitle(nextSettings, columnKey),
  );
}

interface ChartSettingsSidebarProps {
  question: Question;
  result: Dataset;
}

function ChartSettingsSidebarInner({
  question,
  result,
}: ChartSettingsSidebarProps) {
  const dispatch = useDispatch();

  const visualizationSettings = useSelector(getVisualizationSettings);
  const { initialChartSetting, showSidebarTitle = false } =
    useSelector(getUiControls);

  const sidebarContentProps = showSidebarTitle
    ? {
        title: t`${visualizations.get(question.display())?.getUiName()} options`,
        onBack: () => dispatch(onOpenChartType()),
      }
    : {};

  const handleClose = useCallback(() => {
    dispatch(onCloseChartSettings());
  }, [dispatch]);

  const card = question.card();
  const series = useMemo(() => {
    return [
      {
        ...result,
        card,
      },
    ];
  }, [card, result]);

  const titleChangedKeysRef = useRef(new Set<string>());

  const onChange = (
    settings: VisualizationSettings,
    nextQuestion?: Question,
  ) => {
    getChangedTitleKeys(question.settings(), settings).forEach((key) =>
      titleChangedKeysRef.current.add(key),
    );
    dispatch(onReplaceAllVisualizationSettings(settings, nextQuestion));
  };

  const handleCloseWidget = useCallback(() => {
    titleChangedKeysRef.current.forEach((columnKey) =>
      dispatch(renameColumnFromTitle(columnKey)),
    );
    titleChangedKeysRef.current.clear();
  }, [dispatch]);

  useEffect(() => handleCloseWidget, [handleCloseWidget]);

  return (
    result && (
      <SidebarContent
        className={CS.fullHeight}
        onDone={handleClose}
        {...sidebarContentProps}
      >
        <ErrorBoundary>
          <QuestionChartSettings
            question={question}
            series={series}
            onChange={onChange}
            initial={initialChartSetting}
            computedSettings={visualizationSettings}
            onCloseWidget={handleCloseWidget}
          />
        </ErrorBoundary>
      </SidebarContent>
    )
  );
}

export const ChartSettingsSidebar = memo(ChartSettingsSidebarInner);
