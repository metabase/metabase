import type { MetabaseProviderPropsStoreExternalProps } from "embedding-sdk-bundle/components/public/ComponentProvider";
import type { MetabaseEmbeddingSdkBundleExports } from "embedding-sdk-bundle/types/sdk-bundle";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";
import { getWindow } from "embedding-sdk-shared/lib/get-window";
import { SdkLoadingState } from "embedding-sdk-shared/types/sdk-loading";

import { TEST_PROVIDER_NAME } from "./constants";

type MockSdkStore = {
  getState: () => undefined;
  subscribe: (listener: () => void) => () => void;
};

const mockSdkStoreListeners = new Set<() => void>();

const MOCK_SDK_STORE: MockSdkStore = {
  getState: () => undefined,
  subscribe: (listener) => {
    mockSdkStoreListeners.add(listener);
    return () => {
      mockSdkStoreListeners.delete(listener);
    };
  },
};

/** Tells the mock store's readers that a mock's state changed, as a dispatch to the real store would. */
export function notifyMockSdkStore() {
  mockSdkStoreListeners.forEach((listener) => listener());
}

function getPropsStore() {
  return ensureMetabaseProviderPropsStore<
    MetabaseProviderPropsStoreExternalProps,
    MockSdkStore
  >();
}

/** Installs `bundle` as the SDK, in a data app whose viewer can run the HTTP actions `runnableActions` names. */
export function installMockSdk(
  bundle: MetabaseEmbeddingSdkBundleExports,
  runnableActions: string[] = [],
) {
  const win = getWindow();

  if (!win) {
    return () => undefined;
  }

  if (win.METABASE_EMBEDDING_SDK_BUNDLE) {
    throw new Error(
      `An SDK bundle is already installed. Render one ${TEST_PROVIDER_NAME} at a time.`,
    );
  }

  win.METABASE_EMBEDDING_SDK_BUNDLE = bundle;

  const propsStore = getPropsStore();
  propsStore.setProps({});
  propsStore.updateInternalProps({
    reduxStore: MOCK_SDK_STORE,
    loadingState: SdkLoadingState.Initialized,
    loadingError: null,
    dataApp: { name: TEST_PROVIDER_NAME, runnableActions },
  });

  return () => {
    delete win.METABASE_EMBEDDING_SDK_BUNDLE;
    getPropsStore().cleanup();
  };
}
