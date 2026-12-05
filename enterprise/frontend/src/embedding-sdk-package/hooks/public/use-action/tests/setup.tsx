/* eslint-disable metabase/no-external-references-for-sdk-package-code */

import type { ReactNode } from "react";

import {
  getHttpActionPagesSelector,
  getHttpActionReadSelector,
  queryHttpAction,
  queryHttpActionPages,
} from "embedding-sdk-bundle/lib/query-http-action";
import { getLoginStatus } from "embedding-sdk-bundle/store/selectors";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";

export type RenderReadersOpts = {
  bundleExports?: Partial<MetabaseEmbeddingSdkBundleExports>;
};

/** Renders `readers` in the SDK's providers, with a bundle that reads HTTP actions unless `bundleExports` is given. */
export function renderReaders(
  readers: ReactNode,
  {
    bundleExports = {
      queryHttpAction,
      getHttpActionReadSelector,
      queryHttpActionPages,
      getHttpActionPagesSelector,
      getLoginStatus,
    },
  }: RenderReadersOpts = {},
) {
  const { state } = setupSdkState();

  const { rerender, store } = renderWithSDKProviders(<>{readers}</>, {
    metabaseEmbeddingSdkBundleExports: bundleExports,
    storeInitialState: state,
    componentProviderProps: {
      authConfig: createMockSdkConfig(),
    },
  });

  return {
    rerender: (next: ReactNode) => rerender(<>{next}</>),
    store,
  };
}
