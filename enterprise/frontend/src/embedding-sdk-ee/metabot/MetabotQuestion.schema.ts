import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { MetabotQuestionProps } from ".";

const propsSchema = Yup.object({
  height: Yup.mixed<unknown>(),
  width: Yup.mixed<unknown>(),
  className: Yup.string(),
  style: Yup.object(),
  layout: Yup.mixed<"auto" | "sidebar" | "stacked">().oneOf([
    "auto",
    "sidebar",
    "stacked",
  ]),
  isSaveEnabled: Yup.mixed<unknown>(),
  targetCollection: Yup.mixed<unknown>(),
} satisfies Record<keyof MetabotQuestionProps, Yup.AnySchema>);

export const metabotQuestionSchema: FunctionSchema = { input: [propsSchema] };
