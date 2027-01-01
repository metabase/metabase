import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { InteractiveQuestionInternalProps } from "./InteractiveQuestion";

type EntityProps = Partial<
  Record<"questionId" | "token" | "card" | "query", unknown>
>;

const hasEntityProp = (props: EntityProps | null | undefined) =>
  props != null &&
  (props.questionId !== undefined ||
    props.token !== undefined ||
    props.card !== undefined ||
    props.query !== undefined);

// Typed against the internal shape so runtime validation accepts both the
// public object `query` prop and the internal string `query` prop used by the
// `useMetabot` hook.
const propsSchema = Yup.object({
  children: Yup.mixed<unknown>(),
  className: Yup.mixed<unknown>(),
  componentPlugins: Yup.object({
    mapQuestionClickActions: Yup.mixed<unknown>(),
    dashboard: Yup.mixed<unknown>(),
  })
    .optional()
    .noUnknown(),
  deserializedCard: Yup.mixed<unknown>(),
  entityTypes: Yup.mixed<unknown>(),
  dataPicker: Yup.mixed<unknown>(),
  height: Yup.mixed<unknown>(),
  initialSqlParameters: Yup.mixed<unknown>(),
  sqlParameters: Yup.mixed<unknown>(),
  onSqlParametersChange: Yup.mixed<unknown>(),
  hiddenParameters: Yup.mixed<unknown>(),
  isSaveEnabled: Yup.mixed<unknown>(),
  onBeforeSave: Yup.mixed<unknown>(),
  onNavigateBack: Yup.mixed<unknown>(),
  onRun: Yup.mixed<unknown>(),
  onSave: Yup.mixed<unknown>(),
  options: Yup.mixed<unknown>(),
  plugins: Yup.object({
    mapQuestionClickActions: Yup.mixed<unknown>(),
    dashboard: Yup.mixed<unknown>(),
  })
    .optional()
    .noUnknown(),
  questionId: Yup.mixed<unknown>(),
  token: Yup.mixed<unknown>(),
  card: Yup.mixed<unknown>(),
  query: Yup.mixed<unknown>(),
  style: Yup.mixed<unknown>(),
  targetCollection: Yup.mixed<unknown>(),
  initialCollection: Yup.mixed<unknown>(),
  targetDashboardId: Yup.mixed<unknown>(),
  title: Yup.mixed<unknown>(),
  width: Yup.mixed<unknown>(),
  withChartTypeSelector: Yup.mixed<unknown>(),
  withEditorButton: Yup.mixed<unknown>(),
  withDownloads: Yup.mixed<unknown>(),
  withAlerts: Yup.mixed<unknown>(),
  onDrillThrough: Yup.mixed<unknown>(),
  onVisualizationChange: Yup.mixed<unknown>(),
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
