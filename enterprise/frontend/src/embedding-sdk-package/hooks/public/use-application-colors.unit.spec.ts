import { renderHook } from "@testing-library/react";

import { createMockState } from "__support__/state";
import { getApplicationColors } from "embedding-sdk-bundle/store/selectors";
import type { SdkStore } from "embedding-sdk-bundle/store/types";
import { createMockSdkState } from "embedding-sdk-bundle/test/mocks/state";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";
import type { ColorSettings } from "metabase-types/api";
import { createMockSettings } from "metabase-types/api/mocks";

import { useApplicationColors } from "./use-application-colors";

type SetupOpts = {
  colors?: ColorSettings;
  bundle?: Partial<MetabaseEmbeddingSdkBundleExports>;
};

const setup = ({ colors, bundle = { getApplicationColors } }: SetupOpts) => {
  const state = createMockState({ sdk: createMockSdkState() });

  // The settings selectors read the bootstrap until a request has filled their cache.
  window.MetabaseBootstrap = colors
    ? createMockSettings({ "application-colors": colors })
    : undefined;

  // The cast leaves out the bundle exports that the hook doesn't read.
  const sdkBundle = bundle as MetabaseEmbeddingSdkBundleExports;
  window.METABASE_EMBEDDING_SDK_BUNDLE = sdkBundle;

  // The cast leaves out the store methods that the hook doesn't call.
  const reduxStore = {
    getState: () => state,
    subscribe: () => () => undefined,
  } as unknown as SdkStore;

  ensureMetabaseProviderPropsStore().updateInternalProps({ reduxStore });

  const { result, unmount } = renderHook(() => useApplicationColors());
  unmount();

  return result.current;
};

describe("useApplicationColors", () => {
  afterEach(() => {
    delete window.METABASE_EMBEDDING_SDK_BUNDLE;
    ensureMetabaseProviderPropsStore().cleanup();
  });

  it("returns the admin's brand and chart colors, with Metabase's for the charts left unset", () => {
    const colors = setup({
      colors: { brand: "#1A6B54", filter: "#7172AD", accent1: "#C2504A" },
    });

    expect(colors).toEqual({
      brand: "#1A6B54",
      charts: [
        "#509EE3",
        "#C2504A",
        "#A989C5",
        "#EF8C8C",
        "#F9D45C",
        "#F2A86F",
        "#98D9D9",
        "#7172AD",
      ],
    });
  });

  it("leaves out the colors an admin hasn't set", () => {
    expect(setup({ colors: {} })).toEqual({});
  });

  it("returns null until the settings load", () => {
    expect(setup({})).toBeNull();
  });

  it("returns null on an older Metabase without the selector", () => {
    expect(setup({ colors: { brand: "#1A6B54" }, bundle: {} })).toBeNull();
  });
});
