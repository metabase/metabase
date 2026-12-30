import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { CollectionBrowserProps } from "./CollectionBrowser";

const propsSchema: Yup.SchemaOf<CollectionBrowserProps> = Yup.object({
  EmptyContentComponent: Yup.mixed(),
  className: Yup.mixed(),
  collectionId: Yup.mixed(),
  onClick: Yup.mixed(),
  pageSize: Yup.mixed(),
  showDashboardQuestions: Yup.mixed(),
  style: Yup.mixed(),
  visibleColumns: Yup.mixed(),
  visibleEntityTypes: Yup.mixed(),
}).noUnknown();

export const collectionBrowserPropsSchema: FunctionSchema = {
  input: [propsSchema],
};
