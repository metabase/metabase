import { QueryStatus } from "@reduxjs/toolkit/query";
import userEvent from "@testing-library/user-event";

import { setupListDataAppsEndpoint } from "__support__/server-mocks";
import { createMockSettingsState, createMockState } from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import * as Analytics from "metabase/analytics";
import { Route } from "metabase/router";
import type { DataApp, Settings } from "metabase-types/api";
import { createMockDataApp, createMockUser } from "metabase-types/api/mocks";

import { DataAppsNavbarSection } from "./DataAppsNavbarSection";

const GUIDE_TITLE = "How to build a data app";

type SetupOpts = {
  apps: DataApp[];
  isAdmin?: boolean;
  settings?: Partial<Settings>;
  responseDelay?: number;
};

function setup({ apps, isAdmin = false, settings, responseDelay }: SetupOpts) {
  setupListDataAppsEndpoint(apps, responseDelay);
  const onItemSelect = jest.fn<void, []>();
  // metabase/analytics is mocked for every test in frontend/test/__support__/mocks.js
  const trackSimpleEvent = jest.mocked(Analytics.trackSimpleEvent);
  trackSimpleEvent.mockClear();

  const { router, store } = renderWithProviders(
    <Route
      path="*"
      element={<DataAppsNavbarSection onItemSelect={onItemSelect} />}
    />,
    {
      withRouter: true,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
        settings: createMockSettingsState(settings),
      }),
    },
  );

  return { onItemSelect, router, store, trackSimpleEvent };
}

function hasLoadedDataApps(store: ReturnType<typeof setup>["store"]) {
  return Object.values(store.getState()["metabase-api"].queries).some(
    (query) =>
      query?.endpointName === "listDataApps" &&
      query.status === QueryStatus.fulfilled,
  );
}

describe("DataAppsNavbarSection", () => {
  it("does not show the section to a non-admin when there are no data apps", async () => {
    const { store } = setup({ apps: [] });

    await waitFor(() => {
      expect(hasLoadedDataApps(store)).toBe(true);
    });

    expect(
      screen.queryByRole("heading", { name: "Data apps" }),
    ).not.toBeInTheDocument();
  });

  it("shows every enabled, current data app as a link", async () => {
    const { onItemSelect } = setup({
      apps: [
        createMockDataApp({ slug: "gizmo", name: "Gizmo" }),
        createMockDataApp({ slug: "gadget", name: "Gadget" }),
        createMockDataApp({
          slug: "disabled",
          name: "Disabled",
          enabled: false,
        }),
        createMockDataApp({
          slug: "outdated",
          name: "Outdated",
          outdated: true,
        }),
      ],
    });

    expect(
      await screen.findByRole("heading", { name: "Data apps" }),
    ).toBeInTheDocument();

    const gizmoLink = await screen.findByRole("link", { name: /Gizmo/ });
    expect(gizmoLink).toHaveAttribute("href", "/apps/gizmo");
    expect(gizmoLink).toHaveAttribute("target", "_blank");

    expect(
      within(gizmoLink).getByRole("img", { name: "app icon" }),
    ).toBeInTheDocument();

    expect(screen.getByRole("link", { name: /Gadget/ })).toHaveAttribute(
      "href",
      "/apps/gadget",
    );

    await userEvent.click(gizmoLink);

    expect(onItemSelect).toHaveBeenCalledTimes(1);
    expect(
      screen.queryByRole("button", { name: /Gizmo|Gadget/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: /Contents/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: /Disabled|Outdated/ }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: GUIDE_TITLE }),
    ).not.toBeInTheDocument();
  });

  it("links to the site-url origin when apps are served cross-origin", async () => {
    setup({
      apps: [createMockDataApp({ slug: "gizmo", name: "Gizmo" })],
      settings: {
        "isolated-origin": "https://apps.example.com",
        "site-url": "https://mb.example.com",
      },
    });

    expect(await screen.findByRole("link", { name: /Gizmo/ })).toHaveAttribute(
      "href",
      "https://mb.example.com/apps/gizmo",
    );
  });

  it.each([
    { scenario: "there are no data apps", apps: [] },
    {
      scenario: "no data app can be opened",
      apps: [createMockDataApp({ enabled: false })],
    },
  ])("shows a Guide item to an admin when $scenario", async ({ apps }) => {
    const { onItemSelect, router, trackSimpleEvent } = setup({
      apps,
      isAdmin: true,
    });

    const guideLink = await screen.findByRole("link", { name: /Guide/ });
    expect(guideLink).toHaveAttribute("href", "/data-apps");
    expect(
      screen.queryByRole("link", { name: GUIDE_TITLE }),
    ).not.toBeInTheDocument();

    await userEvent.click(guideLink);

    expect(router?.location.pathname).toBe("/data-apps");
    expect(onItemSelect).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_app_guide_opened",
      triggered_from: "nav-item",
    });
  });

  it("shows a guide link beside the heading to an admin when there are data apps", async () => {
    const { onItemSelect, router, trackSimpleEvent } = setup({
      apps: [createMockDataApp({ slug: "gizmo", name: "Gizmo" })],
      isAdmin: true,
    });

    const guideLink = await screen.findByRole("link", { name: GUIDE_TITLE });
    expect(guideLink).toHaveAttribute("href", "/data-apps");
    expect(
      screen.queryByRole("link", { name: /Guide/ }),
    ).not.toBeInTheDocument();
    expect(
      within(screen.getByRole("button", { name: /Data apps/ })).queryByRole(
        "link",
      ),
    ).not.toBeInTheDocument();

    act(() => guideLink.focus());
    await userEvent.keyboard("{Enter}");

    expect(router?.location.pathname).toBe("/data-apps");
    expect(screen.getByRole("link", { name: /Gizmo/ })).toBeInTheDocument();
    expect(onItemSelect).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledTimes(1);
    expect(trackSimpleEvent).toHaveBeenCalledWith({
      event: "data_app_guide_opened",
      triggered_from: "nav-heading",
    });
  });

  it("does not show the Guide item to an admin while the data apps load", async () => {
    setup({
      apps: [createMockDataApp({ slug: "gizmo", name: "Gizmo" })],
      isAdmin: true,
      responseDelay: 50,
    });

    expect(
      screen.queryByRole("link", { name: /Guide/ }),
    ).not.toBeInTheDocument();
    expect(
      await screen.findByRole("link", { name: /Gizmo/ }),
    ).toBeInTheDocument();
  });
});
