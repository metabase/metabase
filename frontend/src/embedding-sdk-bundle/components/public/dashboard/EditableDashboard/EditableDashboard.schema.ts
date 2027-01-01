import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { EditableDashboardProps } from "./EditableDashboard";

const propsSchema = Yup.object({
  children: Yup.mixed<unknown>(),
  className: Yup.mixed<unknown>(),
  dashboardId: Yup.mixed<unknown>().required(),
  token: Yup.mixed<unknown>(),
  dataPickerProps: Yup.object({
    dataPicker: Yup.mixed<unknown>(),
    entityTypes: Yup.mixed<unknown>(),
  })
    .optional()
    .noUnknown(),
  drillThroughQuestionHeight: Yup.mixed<unknown>(),
  drillThroughQuestionProps: Yup.object({
    children: Yup.mixed<unknown>(),
    className: Yup.mixed<unknown>(),
    entityTypes: Yup.mixed<unknown>(),
    height: Yup.mixed<unknown>(),
    initialSqlParameters: Yup.mixed<unknown>(),
    isSaveEnabled: Yup.mixed<unknown>(),
    onBeforeSave: Yup.mixed<unknown>(),
    onRun: Yup.mixed<unknown>(),
    onSave: Yup.mixed<unknown>(),
    plugins: Yup.mixed<unknown>(),
    style: Yup.mixed<unknown>(),
    targetCollection: Yup.mixed<unknown>(),
    title: Yup.mixed<unknown>(),
    width: Yup.mixed<unknown>(),
    withChartTypeSelector: Yup.mixed<unknown>(),
    withDownloads: Yup.mixed<unknown>(),
  })
    .optional()
    .noUnknown(),
  hiddenParameters: Yup.mixed<unknown>(),
  initialParameters: Yup.mixed<unknown>(),
  parameters: Yup.mixed<unknown>(),
  onParametersChange: Yup.mixed<unknown>(),
  navigatedEntityParameters: Yup.mixed<unknown>(),
  onNavigatedEntityParametersChange: Yup.mixed<unknown>(),
  onLoad: Yup.mixed<unknown>(),
  onLoadWithoutCards: Yup.mixed<unknown>(),
  plugins: Yup.object({
    mapQuestionClickActions: Yup.mixed<unknown>(),
    dashboard: Yup.mixed<unknown>(),
  })
    .optional()
    .noUnknown(),
  renderDrillThroughQuestion: Yup.mixed<unknown>(),
  style: Yup.mixed<unknown>(),
  autoRefreshInterval: Yup.mixed<unknown>(),
  withCardTitle: Yup.mixed<unknown>(),
  withDownloads: Yup.mixed<unknown>(),
  withSubscriptions: Yup.mixed<unknown>(),
  withTitle: Yup.mixed<unknown>(),
  onVisualizationChange: Yup.mixed<unknown>(),
  enableEntityNavigation: Yup.mixed<unknown>(),
} satisfies Record<keyof EditableDashboardProps, Yup.AnySchema>).noUnknown();

export const editableDashboardSchema: FunctionSchema = {
  input: [propsSchema],
};
