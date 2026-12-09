/* eslint-disable metabase/no-external-references-for-sdk-package-code */

import type { ReactNode } from "react";

import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";

export type RenderReadersOpts = {
  bundleExports: Partial<MetabaseEmbeddingSdkBundleExports>;
};

/** Renders `readers` in the SDK's providers, with `bundleExports` as the loaded bundle. */
export function renderReaders(
  readers: ReactNode,
  { bundleExports }: RenderReadersOpts,
) {
  const { state } = setupSdkState();

  renderWithSDKProviders(<>{readers}</>, {
    metabaseEmbeddingSdkBundleExports: bundleExports,
    storeInitialState: state,
    componentProviderProps: {
      authConfig: createMockSdkConfig(),
    },
  });
}
