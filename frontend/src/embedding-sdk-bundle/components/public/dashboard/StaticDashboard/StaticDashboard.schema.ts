import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { StaticDashboardProps } from "./StaticDashboard";

const propsSchema = Yup.object({
  children: Yup.mixed(),
  className: Yup.mixed(),
  dashboardId: Yup.mixed().when("token", {
    is: (token: unknown) => token !== undefined,
    then: (schema) => schema.notRequired(),
    otherwise: (schema) => schema.required(),
  }),
  token: Yup.mixed(),
  hiddenParameters: Yup.mixed(),
  initialParameters: Yup.mixed(),
  parameters: Yup.mixed(),
  onParametersChange: Yup.mixed(),
  onLoad: Yup.mixed(),
  onLoadWithoutCards: Yup.mixed(),
  plugins: Yup.object({
    mapQuestionClickActions: Yup.mixed(),
    dashboard: Yup.mixed(),
  })
    .optional()
    .noUnknown(),
  style: Yup.mixed(),
  autoRefreshInterval: Yup.mixed(),
  withCardTitle: Yup.mixed(),
  withDownloads: Yup.mixed(),
  withSubscriptions: Yup.mixed(),
  withTitle: Yup.mixed(),
  onVisualizationChange: Yup.mixed(),
} satisfies Record<keyof StaticDashboardProps, Yup.AnySchema>).noUnknown();

export const staticDashboardSchema: FunctionSchema = {
  input: [propsSchema],
};
