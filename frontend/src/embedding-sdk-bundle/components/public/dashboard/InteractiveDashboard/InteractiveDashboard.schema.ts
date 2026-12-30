import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { InteractiveDashboardProps } from "./InteractiveDashboard";

const propsSchema: Yup.SchemaOf<InteractiveDashboardProps> = Yup.object({
  children: Yup.mixed(),
  className: Yup.mixed(),
  dashboardId: Yup.mixed().required(),
  token: Yup.mixed(),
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
    getNoDataIllustration: Yup.mixed(),
    getNoObjectIllustration: Yup.mixed(),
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

export const interactiveDashboardSchema: FunctionSchema = {
  input: [propsSchema],
};
