import * as Yup from "yup";

import type { FunctionSchema } from "embedding-sdk-bundle/types/schema";

import type { CreateDashboardModalProps } from "./CreateDashboardModal";

const propsSchema = Yup.object({
  initialCollectionId: Yup.mixed<unknown>(),
  targetCollection: Yup.mixed<unknown>(),
  isOpen: Yup.mixed<unknown>(),
  onClose: Yup.mixed<unknown>(),
  onCreate: Yup.object().required(),
} satisfies Record<keyof CreateDashboardModalProps, Yup.AnySchema>).noUnknown();

export const createDashboardModalSchema: FunctionSchema = {
  input: [propsSchema],
};
