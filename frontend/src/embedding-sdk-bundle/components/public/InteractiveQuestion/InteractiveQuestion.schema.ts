import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { InteractiveQuestionInternalProps } from "./InteractiveQuestion";

const hasEntityProp = (
  props: InteractiveQuestionInternalProps | null | undefined,
) =>
  props != null &&
  (props.questionId !== undefined ||
    props.token !== undefined ||
    props.card !== undefined ||
    props.query !== undefined);

// Typed against the internal shape so runtime validation accepts both the
// public object `query` prop and the internal string `query` prop used by the
// `useMetabot` hook.
const propsSchema = Yup.object({
  children: Yup.mixed(),
  className: Yup.mixed(),
  componentPlugins: Yup.object({
    mapQuestionClickActions: Yup.mixed(),
    dashboard: Yup.mixed(),
  })
    .optional()
    .noUnknown(),
  deserializedCard: Yup.mixed(),
  entityTypes: Yup.mixed(),
  dataPicker: Yup.mixed(),
  height: Yup.mixed(),
  initialSqlParameters: Yup.mixed(),
  sqlParameters: Yup.mixed(),
  onSqlParametersChange: Yup.mixed(),
  hiddenParameters: Yup.mixed(),
  isSaveEnabled: Yup.mixed(),
  onBeforeSave: Yup.mixed(),
  onNavigateBack: Yup.mixed(),
  onRun: Yup.mixed(),
  onSave: Yup.mixed(),
  options: Yup.mixed(),
  plugins: Yup.object({
    mapQuestionClickActions: Yup.mixed(),
    dashboard: Yup.mixed(),
  })
    .optional()
    .noUnknown(),
  questionId: Yup.mixed(),
  token: Yup.mixed(),
  card: Yup.mixed(),
  query: Yup.mixed(),
  style: Yup.mixed(),
  targetCollection: Yup.mixed(),
  initialCollection: Yup.mixed(),
  targetDashboardId: Yup.mixed(),
  title: Yup.mixed(),
  width: Yup.mixed(),
  withChartTypeSelector: Yup.mixed(),
  withEditorButton: Yup.mixed(),
  withDownloads: Yup.mixed(),
  withAlerts: Yup.mixed(),
  onDrillThrough: Yup.mixed(),
  onVisualizationChange: Yup.mixed(),
} satisfies Record<
  // `componentPlugins` is accepted for compatibility, but is not a declared prop.
  keyof InteractiveQuestionInternalProps | "componentPlugins",
  Yup.AnySchema
>)
  .test(
    "has-entity-prop",
    "questionId, token, card, or query is required",
    hasEntityProp,
  )
  .noUnknown();

export const interactiveQuestionSchema: FunctionSchema = {
  input: [propsSchema],
};
