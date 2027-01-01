import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { StaticDashboardProps } from "./StaticDashboard";

const propsSchema = Yup.object({
  children: Yup.mixed<unknown>(),
  className: Yup.mixed<unknown>(),
  dashboardId: Yup.mixed<unknown>().when("token", {
    is: (token: unknown) => token !== undefined,
    then: (schema) => schema.notRequired(),
    otherwise: (schema) => schema.required(),
  }),
  token: Yup.mixed<unknown>(),
  hiddenParameters: Yup.mixed<unknown>(),
  initialParameters: Yup.mixed<unknown>(),
  parameters: Yup.mixed<unknown>(),
  onParametersChange: Yup.mixed<unknown>(),
  onLoad: Yup.mixed<unknown>(),
  onLoadWithoutCards: Yup.mixed<unknown>(),
  plugins: Yup.object({
    mapQuestionClickActions: Yup.mixed<unknown>(),
    dashboard: Yup.mixed<unknown>(),
  })
    .optional()
    .noUnknown(),
  style: Yup.mixed<unknown>(),
  autoRefreshInterval: Yup.mixed<unknown>(),
  withCardTitle: Yup.mixed<unknown>(),
  withDownloads: Yup.mixed<unknown>(),
  withSubscriptions: Yup.mixed<unknown>(),
  withTitle: Yup.mixed<unknown>(),
  onVisualizationChange: Yup.mixed<unknown>(),
} satisfies Record<keyof StaticDashboardProps, Yup.AnySchema>).noUnknown();

export const staticDashboardSchema: FunctionSchema = {
  input: [propsSchema],
};
