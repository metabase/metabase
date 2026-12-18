import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupUpdateSettingEndpoint } from "__support__/server-mocks";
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
import type { DataApp, Settings, UserSettings } from "metabase-types/api";
import { createMockDataApp, createMockUser } from "metabase-types/api/mocks";

import { DataAppsNavbarSection } from "./DataAppsNavbarSection";

const GUIDE_TITLE = "How to build a data app";

type SetupOpts = {
  apps?: DataApp[];
  isAdmin?: boolean;
  settings?: Partial<Settings & UserSettings>;
};

function setup({ apps = [], isAdmin = false, settings }: SetupOpts) {
  const onItemSelect = jest.fn<void, []>();
  // metabase/analytics is mocked for every test in frontend/test/__support__/mocks.js
  const trackSimpleEvent = jest.mocked(Analytics.trackSimpleEvent);
  trackSimpleEvent.mockClear();

  const { router } = renderWithProviders(
    <Route
      path="*"
      element={
        <DataAppsNavbarSection dataApps={apps} onItemSelect={onItemSelect} />
      }
    />,
    {
      withRouter: true,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
        settings: createMockSettingsState(settings),
      }),
    },
  );

  return { onItemSelect, router, trackSimpleEvent };
}

describe("DataAppsNavbarSection", () => {
  it("does not show the section to a non-admin when there are no data apps", () => {
    setup({ apps: [] });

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

    expect(within(gizmoLink).getByLabelText("app icon")).toBeInTheDocument();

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
    { scenario: "there are no data apps", opts: { apps: [] } },
    {
      scenario: "no data app can be opened",
      opts: { apps: [createMockDataApp({ enabled: false })] },
    },
  ])("shows a Guide item to an admin when $scenario", async ({ opts }) => {
    const { onItemSelect, router, trackSimpleEvent } = setup({
      ...opts,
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

  it("is expanded by default and saves collapsed state", async () => {
    setupUpdateSettingEndpoint();
    setup({ apps: [createMockDataApp({ name: "Gizmo" })] });
    expect(
      await screen.findByRole("link", { name: /Gizmo/ }),
    ).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: /Data apps/ }));

    expect(
      screen.queryByRole("link", { name: /Gizmo/ }),
    ).not.toBeInTheDocument();
    await waitFor(() =>
      expect(
        fetchMock.callHistory
          .calls("path:/api/setting/expand-data-apps-in-nav")
          .map(({ options }): unknown => JSON.parse(String(options.body))),
      ).toEqual([{ value: false }]),
    );
  });

  it("restores collapsed state", async () => {
    setup({
      apps: [createMockDataApp({ name: "Gizmo" })],
      settings: { "expand-data-apps-in-nav": false },
    });

    expect(
      await screen.findByRole("button", { name: /Data apps/ }),
    ).toHaveAttribute("aria-expanded", "false");
    expect(
      screen.queryByRole("link", { name: /Gizmo/ }),
    ).not.toBeInTheDocument();
  });
});
