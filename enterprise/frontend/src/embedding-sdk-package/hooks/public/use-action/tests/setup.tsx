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
import {
  LINEAR_PROJECTS,
  REQUEST_DISCOUNT,
} from "embedding-sdk-bundle/test/mocks/http-action";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";

export type RenderReadersOpts = {
  bundleExports?: Partial<MetabaseEmbeddingSdkBundleExports>;
  /**
   * The entity ids of the HTTP actions the viewer can run in the app, the
   * mocked actions by default, or `null` outside a data app.
   */
  runnableActions?: string[] | null;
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
    runnableActions = [LINEAR_PROJECTS.entityId, REQUEST_DISCOUNT.entityId],
  }: RenderReadersOpts = {},
) {
  ensureMetabaseProviderPropsStore().updateInternalProps({
    dataApp:
      runnableActions === null ? null : { name: "sales", runnableActions },
  });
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
