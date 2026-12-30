import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { StaticQuestionInternalProps } from "./StaticQuestion";

const hasEntityProp = (props: StaticQuestionInternalProps | null | undefined) =>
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
  height: Yup.mixed(),
  initialSqlParameters: Yup.mixed(),
  sqlParameters: Yup.mixed(),
  onSqlParametersChange: Yup.mixed(),
  hiddenParameters: Yup.mixed(),
  questionId: Yup.mixed(),
  token: Yup.mixed(),
  card: Yup.mixed(),
  query: Yup.mixed(),
  style: Yup.mixed(),
  title: Yup.mixed(),
  width: Yup.mixed(),
  withChartTypeSelector: Yup.mixed(),
  withDownloads: Yup.mixed(),
  withAlerts: Yup.mixed(),
} satisfies Record<keyof StaticQuestionInternalProps, Yup.AnySchema>)
  .test(
    "has-entity-prop",
    "questionId, token, card, or query is required",
    hasEntityProp,
  )
  .noUnknown();

export const staticQuestionSchema: FunctionSchema = {
  input: [propsSchema],
};
