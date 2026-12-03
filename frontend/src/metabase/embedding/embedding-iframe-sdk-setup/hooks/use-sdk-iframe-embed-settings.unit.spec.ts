import fetchMock from "fetch-mock";

import { setupUpdateSettingEndpoint } from "__support__/server-mocks";
import { createMockSettingsState } from "__support__/state";
import { act, renderHookWithProviders, waitFor } from "__support__/ui";

import { USER_SETTINGS_DEBOUNCE_MS } from "../constants";

import { useSdkIframeEmbedSettings } from "./use-sdk-iframe-embed-settings";

const THEME_ROUTE = "path:/api/setting/sdk-iframe-embed-setup-settings";

function setup() {
  setupUpdateSettingEndpoint();
  return renderHookWithProviders(
    ({ isRecentsLoading }) =>
      useSdkIframeEmbedSettings({
        initialState: { resourceType: "dashboard", resourceId: 1 },
        recentDashboards: [],
        isRecentsLoading,
        modelCount: 0,
        isSimpleEmbedFeatureAvailable: true,
        isGuestEmbedsEnabled: true,
        isSsoEnabledAndConfigured: true,
      }),
    {
      initialProps: { isRecentsLoading: true },
      storeInitialState: {
        settings: createMockSettingsState({
          "sdk-iframe-embed-setup-settings": { theme: { preset: "light" } },
        }),
      },
    },
  );
}

it("keeps the edited theme when the wizard finishes loading", async () => {
  const { result, rerender } = setup();
  act(() => {
    result.current.updateSettings({ theme: { preset: "dark" } });
    result.current.updateSettings({ useExistingUserSession: true });
  });
  rerender({ isRecentsLoading: false });

  expect(result.current.settings.theme).toEqual({ preset: "dark" });
  expect(result.current.settings.useExistingUserSession).toBe(true);

  await waitFor(() =>
    expect(fetchMock.callHistory.calls(THEME_ROUTE)).toHaveLength(1),
  );
  const calls = fetchMock.callHistory.calls(THEME_ROUTE);
  const body: unknown = await calls[0]?.request?.json();
  expect(body).toEqual({ value: { theme: { preset: "dark" } } });
});

it("does not erase a saved theme when changing a different setting before hydration", async () => {
  const { result, rerender } = setup();
  act(() => result.current.updateSettings({ useExistingUserSession: true }));
  await act(
    () =>
      new Promise<void>((resolve) =>
        setTimeout(resolve, USER_SETTINGS_DEBOUNCE_MS + 50),
      ),
  );

  expect(fetchMock.callHistory.calls(THEME_ROUTE)).toHaveLength(0);
  rerender({ isRecentsLoading: false });
  expect(result.current.settings.theme).toEqual({ preset: "light" });
  expect(result.current.settings.useExistingUserSession).toBe(true);
});
