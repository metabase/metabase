import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { StaticQuestionInternalProps } from "./StaticQuestion";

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
  height: Yup.mixed<unknown>(),
  initialSqlParameters: Yup.mixed<unknown>(),
  sqlParameters: Yup.mixed<unknown>(),
  onSqlParametersChange: Yup.mixed<unknown>(),
  hiddenParameters: Yup.mixed<unknown>(),
  questionId: Yup.mixed<unknown>(),
  token: Yup.mixed<unknown>(),
  card: Yup.mixed<unknown>(),
  query: Yup.mixed<unknown>(),
  style: Yup.mixed<unknown>(),
  title: Yup.mixed<unknown>(),
  width: Yup.mixed<unknown>(),
  withChartTypeSelector: Yup.mixed<unknown>(),
  withDownloads: Yup.mixed<unknown>(),
  withAlerts: Yup.mixed<unknown>(),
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
