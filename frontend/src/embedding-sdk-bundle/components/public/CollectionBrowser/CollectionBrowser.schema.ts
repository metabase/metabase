import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { CollectionBrowserProps } from "./CollectionBrowser";

const propsSchema = Yup.object({
  EmptyContentComponent: Yup.mixed<unknown>(),
  className: Yup.mixed<unknown>(),
  collectionId: Yup.mixed<unknown>(),
  onClick: Yup.mixed<unknown>(),
  pageSize: Yup.mixed<unknown>(),
  showDashboardQuestions: Yup.mixed<unknown>(),
  style: Yup.mixed<unknown>(),
  visibleColumns: Yup.mixed<unknown>(),
  visibleEntityTypes: Yup.mixed<unknown>(),
} satisfies Record<keyof CollectionBrowserProps, Yup.AnySchema>).noUnknown();

export const collectionBrowserPropsSchema: FunctionSchema = {
  input: [propsSchema],
};
