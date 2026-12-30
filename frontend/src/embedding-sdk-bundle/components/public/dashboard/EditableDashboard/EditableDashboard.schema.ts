import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { EditableDashboardProps } from "./EditableDashboard";

const propsSchema: Yup.SchemaOf<EditableDashboardProps> = Yup.object({
  children: Yup.mixed(),
  className: Yup.mixed(),
  dashboardId: Yup.mixed().required(),
  token: Yup.mixed(),
  dataPickerProps: Yup.object({
    dataPicker: Yup.mixed(),
    entityTypes: Yup.mixed(),
  })
    .optional()
    .noUnknown(),
  drillThroughQuestionHeight: Yup.mixed(),
  drillThroughQuestionProps: Yup.object({
    children: Yup.mixed(),
    className: Yup.mixed(),
    entityTypes: Yup.mixed(),
    height: Yup.mixed(),
    initialSqlParameters: Yup.mixed(),
    isSaveEnabled: Yup.mixed(),
    onBeforeSave: Yup.mixed(),
    onRun: Yup.mixed(),
    onSave: Yup.mixed(),
    plugins: Yup.mixed(),
    style: Yup.mixed(),
    targetCollection: Yup.mixed(),
    title: Yup.mixed(),
    width: Yup.mixed(),
    withChartTypeSelector: Yup.mixed(),
    withDownloads: Yup.mixed(),
  })
    .optional()
    .noUnknown(),
  hiddenParameters: Yup.mixed(),
  initialParameters: Yup.mixed(),
  parameters: Yup.mixed(),
  onParametersChange: Yup.mixed(),
  navigatedEntityParameters: Yup.mixed(),
  onNavigatedEntityParametersChange: Yup.mixed(),
  onLoad: Yup.mixed(),
  onLoadWithoutCards: Yup.mixed(),
  plugins: Yup.object({
    mapQuestionClickActions: Yup.mixed(),
    dashboard: Yup.mixed(),
  })
    .optional()
    .noUnknown(),
  renderDrillThroughQuestion: Yup.mixed(),
  style: Yup.mixed(),
  autoRefreshInterval: Yup.mixed(),
  withCardTitle: Yup.mixed(),
  withDownloads: Yup.mixed(),
  withSubscriptions: Yup.mixed(),
  withTitle: Yup.mixed(),
  onVisualizationChange: Yup.mixed(),
  enableEntityNavigation: Yup.mixed(),
}).noUnknown();

export const editableDashboardSchema: FunctionSchema = {
  input: [propsSchema],
};
