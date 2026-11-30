import { act } from "react";

import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  type TestRouter,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { PluginPlaceholderModal } from "metabase/plugins/components/PluginPlaceholder";
import { Outlet, Route } from "metabase/router";
import { settingsApi } from "metabase/settings";
import {
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import {
  featureGatedComponent,
  featureGatedRoute,
} from "./feature-gated-route";

type SetupOpts = {
  enabled: boolean;
  ui: JSX.Element;
  initialRoute: string;
};

const setup = ({ enabled, ui, initialRoute }: SetupOpts) => {
  const { store, router } = renderWithProviders(ui, {
    initialRoute,
    withRouter: true,
    storeInitialState: createMockState({
      settings: mockSettings({
        "token-features": createMockTokenFeatures({ audit_app: enabled }),
      }),
    }),
  });

  // What a settings refresh does in an open session: the session properties
  // cache gets new data, and nothing reloads the page or the router.
  const setFeature = (value: boolean) =>
    act(async () => {
      await store.dispatch(
        settingsApi.util.upsertQueryData(
          "getSessionProperties",
          undefined,
          createMockSettings({
            "token-features": createMockTokenFeatures({ audit_app: value }),
          }),
        ),
      );
    });

  return { router, setFeature };
};

const pageLoaders = () => ({
  enabledPage: jest.fn(async () => ({
    Component: () => <div>Licensed page</div>,
  })),
  disabledPage: jest.fn(async () => ({
    Component: () => <div>Upsell page</div>,
  })),
});

const setupGatedRoute = ({ enabled }: Pick<SetupOpts, "enabled">) => {
  const { enabledPage, disabledPage } = pageLoaders();
  const utils = setup({
    enabled,
    initialRoute: "/gated",
    ui: (
      <>
        <Route
          path="/gated"
          lazy={featureGatedRoute("audit_app", enabledPage, disabledPage)}
        />
        <Route path="/elsewhere" element={<div>Elsewhere</div>} />
      </>
    ),
  });

  return { ...utils, enabledPage, disabledPage };
};

describe("featureGatedRoute", () => {
  it("loads only the page the feature picks", async () => {
    const { enabledPage, disabledPage } = setupGatedRoute({ enabled: true });

    expect(await screen.findByText("Licensed page")).toBeInTheDocument();
    expect(enabledPage).toHaveBeenCalledTimes(1);
    expect(disabledPage).not.toHaveBeenCalled();
  });

  it("does not load the page the feature hides", async () => {
    const { enabledPage, disabledPage } = setupGatedRoute({ enabled: false });

    expect(await screen.findByText("Upsell page")).toBeInTheDocument();
    expect(disabledPage).toHaveBeenCalledTimes(1);
    expect(enabledPage).not.toHaveBeenCalled();
  });

  it("follows a feature change on a revisit in the same session", async () => {
    // The router resolves a route's lazy once per session, so this is the
    // regression: visit, leave, gain the feature, and come back.
    const { router, setFeature } = setupGatedRoute({ enabled: false });

    expect(await screen.findByText("Upsell page")).toBeInTheDocument();

    await act(async () => {
      await router?.navigate("/elsewhere");
    });
    expect(await screen.findByText("Elsewhere")).toBeInTheDocument();

    await setFeature(true);

    await act(async () => {
      await router?.navigate("/gated");
    });
    expect(await screen.findByText("Licensed page")).toBeInTheDocument();
  });

  it("follows a feature change while the page is open", async () => {
    const { setFeature } = setupGatedRoute({ enabled: false });

    expect(await screen.findByText("Upsell page")).toBeInTheDocument();

    await setFeature(true);

    expect(await screen.findByText("Licensed page")).toBeInTheDocument();
  });

  it("asks for a chunk again after a failed load", async () => {
    // The router's chunk retries call the loader again, so a rejection the
    // gate kept would turn every retry into no request at all.
    mockSettings({
      "token-features": createMockTokenFeatures({ audit_app: true }),
    });
    const { disabledPage } = pageLoaders();
    const enabledPage = jest
      .fn()
      .mockRejectedValueOnce(new Error("chunk failed"))
      .mockResolvedValue({ Component: () => <div>Licensed page</div> });
    const route = featureGatedRoute("audit_app", enabledPage, disabledPage);

    await expect(route()).rejects.toThrow("chunk failed");
    await expect(route()).resolves.toHaveProperty("Component");
    expect(enabledPage).toHaveBeenCalledTimes(2);
  });
});

describe("featureGatedComponent", () => {
  const GatedModal = featureGatedComponent(
    "audit_app",
    () => <div>Licensed modal</div>,
    PluginPlaceholderModal,
  );

  const setupGatedModal = ({ enabled }: Pick<SetupOpts, "enabled">) =>
    setup({
      enabled,
      initialRoute: "/elsewhere",
      ui: (
        <>
          <Route path="/elsewhere" element={<div>Elsewhere</div>} />
          <Route
            path="/parent"
            element={
              <div>
                Parent page
                <Outlet />
              </div>
            }
          >
            <Route path="modal" element={<GatedModal />} />
          </Route>
        </>
      ),
    });

  const openModal = async (router: TestRouter | undefined) => {
    expect(await screen.findByText("Elsewhere")).toBeInTheDocument();
    await act(async () => {
      router?.navigate("/parent/modal");
    });
  };

  it("renders the modal with the feature", async () => {
    const { router } = setupGatedModal({ enabled: true });
    await openModal(router);

    expect(await screen.findByText("Licensed modal")).toBeInTheDocument();
  });

  it("leaves for the page under the modal without the feature", async () => {
    const { router } = setupGatedModal({ enabled: false });
    await openModal(router);

    await waitFor(() => expect(router?.location.pathname).toBe("/parent"));
    expect(screen.getByText("Parent page")).toBeInTheDocument();
    expect(screen.queryByText("Licensed modal")).not.toBeInTheDocument();

    // The modal's URL was replaced, not pushed, so Back leaves the section
    // instead of landing on a URL that only leaves again.
    await act(async () => {
      router?.back();
    });
    await waitFor(() => expect(router?.location.pathname).toBe("/elsewhere"));
  });

  it("leaves when the feature goes away while the modal is open", async () => {
    const { router, setFeature } = setupGatedModal({ enabled: true });
    await openModal(router);
    expect(await screen.findByText("Licensed modal")).toBeInTheDocument();

    await setFeature(false);

    await waitFor(() => expect(router?.location.pathname).toBe("/parent"));
    expect(screen.queryByText("Licensed modal")).not.toBeInTheDocument();
  });
});
