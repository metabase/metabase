import { render, screen, waitFor } from "@testing-library/react";
import { useState } from "react";

import { setupCurrentUserEndpoint } from "__support__/server-mocks";
import { sdkBundleExports } from "embedding-sdk-bundle/sdk-bundle-exports";
import { MetabaseProvider } from "embedding-sdk-package/components/public/MetabaseProvider";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";
import { getCurrentMetabaseInstanceUrl } from "embedding-sdk-shared/lib/get-current-metabase-instance-url";
import { SdkLoadingState } from "embedding-sdk-shared/types/sdk-loading";
import { PLUGIN_API } from "metabase/api/client";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import { createMockUser } from "metabase-types/api/mocks";

import type * as UseHostSdkStore from "../../lib/use-host-sdk-store";
import { useHostSdkStore } from "../../lib/use-host-sdk-store";
import { DataAppErrorState } from "../DataAppErrorState/DataAppErrorState";

import { DataAppProvider } from "./DataAppProvider";

// The SDK theme/portal wrappers read from the SDK redux store; stub them so the
// test can use a bare fake store and stay focused on DataAppProvider's own wiring.
jest.mock("embedding-sdk-bundle/components/private/SdkThemeProvider", () => ({
  SdkThemeProvider: ({ children }: { children: React.ReactNode }) => (
    <>{children}</>
  ),
}));
jest.mock("embedding-sdk-bundle/components/private/SdkPortalContainer", () => ({
  PortalContainer: () => null,
}));
jest.mock("../../lib/use-host-sdk-store", () => ({
  useHostSdkStore: jest.fn(),
}));

const { useHostSdkStore: actualUseHostSdkStore } = jest.requireActual<
  typeof UseHostSdkStore
>("../../lib/use-host-sdk-store");

const mockedUseHostSdkStore = jest.mocked(useHostSdkStore);

const setup = (providerProps?: Record<string, unknown>) => {
  // Minimal store: react-redux's Provider only needs these three; the SDK
  // wrappers that would call selectors are mocked out above.
  mockedUseHostSdkStore.mockReturnValue({
    getState: () => ({}),
    subscribe: () => () => {},
    dispatch: () => {},
  } as unknown as ReturnType<typeof useHostSdkStore>);

  render(
    <DataAppProvider appSlug="test-app" providerProps={providerProps}>
      <div>app content</div>
    </DataAppProvider>,
  );
};

const OtherAppProvider = () => {
  useState(() =>
    ensureMetabaseProviderPropsStore().updateInternalProps({
      dataApp: { name: "other-app" },
    }),
  );

  return (
    <MetabaseProvider
      authConfig={{ metabaseInstanceUrl: getCurrentMetabaseInstanceUrl() }}
    >
      <div>other app content</div>
    </MetabaseProvider>
  );
};

describe("DataAppProvider", () => {
  const originalConfig = { ...EMBEDDING_SDK_CONFIG };
  const originalHandlers = { ...PLUGIN_API.onBeforeRequestHandlers };

  afterEach(() => {
    jest.clearAllMocks();
    Object.assign(EMBEDDING_SDK_CONFIG, originalConfig);
    Object.assign(PLUGIN_API.onBeforeRequestHandlers, originalHandlers);
    window.METABASE_EMBEDDING_SDK_BUNDLE = undefined;
  });

  it("renders its children", () => {
    setup();
    expect(screen.getByText("app content")).toBeInTheDocument();
  });

  it("configures the data-app request headers with the app slug", async () => {
    setup();

    expect(EMBEDDING_SDK_CONFIG.isDataApp).toBe(true);
    expect(EMBEDDING_SDK_CONFIG.metabaseClientRequestIdentifier).toBe(
      "test-app",
    );
    expect(
      await PLUGIN_API.onBeforeRequestHandlers.setRequestClientHeaders({
        method: "GET",
        url: "/api/health",
        data: {},
      }),
    ).toEqual({
      headers: {
        "X-Metabase-Client": "data-app",
        "X-Metabase-Client-Identifier": "test-app",
      },
    });
  });

  it("keeps the app slug in the request headers when app code names another app in the props store", async () => {
    setupCurrentUserEndpoint(createMockUser());
    mockedUseHostSdkStore.mockImplementation(actualUseHostSdkStore);
    window.METABASE_EMBEDDING_SDK_BUNDLE = sdkBundleExports;

    render(
      <DataAppProvider appSlug="test-app">
        <OtherAppProvider />
      </DataAppProvider>,
    );
    await waitFor(() =>
      expect(
        ensureMetabaseProviderPropsStore().getState().internalProps
          .loadingState,
      ).toBe(SdkLoadingState.Initialized),
    );

    expect(
      await PLUGIN_API.onBeforeRequestHandlers.setRequestClientHeaders({
        method: "POST",
        url: "/api/action/requestDiscount000001/execute",
        data: {},
      }),
    ).toEqual({
      headers: {
        "X-Metabase-Client": "data-app",
        "X-Metabase-Client-Identifier": "test-app",
      },
    });
  });

  // Regression guard: the neutral error component must be registered in the
  // shared MetabaseProvider props store (via useHostSdkStore -> setProps), not
  // only dispatched to redux. Every SDK component the app renders remounts a
  // ComponentProvider that runs `setErrorComponent(props.errorComponent ?? null)`,
  // so a redux-only override gets reset back to `null` on a cold page load.
  it("registers the data-app error component through the props store", () => {
    setup();

    expect(mockedUseHostSdkStore).toHaveBeenCalledWith(
      expect.objectContaining({ errorComponent: DataAppErrorState }),
    );
  });

  it("forwards the data app's provider props alongside the error component", () => {
    const theme = { colors: { brand: "#123456" } };
    setup({ theme });

    expect(mockedUseHostSdkStore).toHaveBeenCalledWith(
      expect.objectContaining({ theme, errorComponent: DataAppErrorState }),
    );
  });

  it("still registers the error component when no provider props are given", () => {
    setup(undefined);

    expect(mockedUseHostSdkStore).toHaveBeenCalledWith(
      expect.objectContaining({ errorComponent: DataAppErrorState }),
    );
  });

  it("lets an app override the default error component with its own", () => {
    const AppErrorComponent = () => <div>app error</div>;
    setup({ errorComponent: AppErrorComponent });

    expect(mockedUseHostSdkStore).toHaveBeenCalledWith(
      expect.objectContaining({ errorComponent: AppErrorComponent }),
    );
  });
});
