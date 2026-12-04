import type { ReactNode } from "react";

import type { BaseEntityId, TransformTest } from "metabase-types/api";

import { definePluginSlot } from "../slot";

type TransformTestQueryResult = {
  data?: TransformTest;
  error?: unknown;
  isFetching: boolean;
};

type TransformTestRequest = {
  abort: () => void;
};

export type DataTestingPlugin = {
  isEnabled: boolean;
  getTransformTestRoutes: () => ReactNode;
  /** A lazy query hook, which returns a function that requests a transform test, and the state of that request. */
  useLazyGetTransformTestQuery: () => readonly [
    (entityId: BaseEntityId) => TransformTestRequest,
    TransformTestQueryResult,
    ...unknown[],
  ];
};

const getDefaultPluginDataTesting = (): DataTestingPlugin => ({
  isEnabled: false,
  getTransformTestRoutes: () => null,
  useLazyGetTransformTestQuery: () => [
    () => ({ abort: () => undefined }),
    { isFetching: false },
  ],
});

export const PLUGIN_DATA_TESTING = definePluginSlot(
  getDefaultPluginDataTesting,
);
