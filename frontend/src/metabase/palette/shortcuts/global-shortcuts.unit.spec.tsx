import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupDashboardCreationEndpoints,
  setupDatabasesEndpoints,
  setupSearchEndpoints,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import * as Analytics from "metabase/analytics";
import { Palette } from "metabase/palette/components/Palette";
import { PLUGIN_DATA_APPS } from "metabase/plugins";
import { Route } from "metabase/router";
import type { User } from "metabase-types/api";
import {
  createMockCollection,
  createMockUser,
  createMockUserPermissions,
} from "metabase-types/api/mocks";

const PERSONAL_COLLECTION_ID = 42;

type SetupOpts = {
  user?: User;
};

const setup = async ({
  user = createMockUser({
    is_superuser: true,
    personal_collection_id: PERSONAL_COLLECTION_ID,
    permissions: createMockUserPermissions({
      can_create_queries: true,
      can_create_native_queries: true,
    }),
  }),
}: SetupOpts = {}) => {
  setupDatabasesEndpoints([]);
  setupSearchEndpoints([]);
  setupUserMetabotPermissionsEndpoint();
  setupDashboardCreationEndpoints({
    collections: [
      createMockCollection({
        id: PERSONAL_COLLECTION_ID,
        is_personal: true,
        can_write: true,
      }),
    ],
  });

  const view = renderWithProviders(<Route path="*" element={<Palette />} />, {
    withKBar: true,
    withRouter: true,
    storeInitialState: createMockState({
      currentUser: user,
    }),
  });

  // The palette registers its actions from an effect fed by /api/search. A
  // keystroke dispatched before that registration lands is lost.
  await waitFor(() =>
    expect(fetchMock.callHistory.called("path:/api/search")).toBe(true),
  );

  return view;
};

describe("global keyboard shortcuts", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("navigation", () => {
    it.each([
      ["g d", "gd", "/browse/databases"],
      ["g m", "gm", "/browse/models"],
      ["g k", "gk", "/browse/metrics"],
      ["g t", "gt", "/trash"],
      ["g u", "gu", "/account/profile"],
      ["g a", "ga", "/admin/settings"],
      ["g s", "gs", "/data-studio"],
      ["g p", "gp", `/collection/${PERSONAL_COLLECTION_ID}`],
    ])("%s navigates to %s", async (_name, keys, pathname) => {
      const { router } = await setup();

      // The shortcut handler registers in an effect that runs after setup
      // resolves, so under load the first keystroke can land before it is
      // listening and is dropped. Re-send until the navigation takes, but never
      // after it has, so we don't fire the shortcut on the destination page.
      await waitFor(async () => {
        if (router?.location.pathname !== pathname) {
          await userEvent.keyboard(keys);
        }
        expect(router?.location.pathname).toBe(pathname);
      });
    });

    it("navigates to Data Studio's data apps when data apps are enabled", async () => {
      jest.replaceProperty(PLUGIN_DATA_APPS, "isEnabled", true);
      const { router } = await setup();

      await waitFor(async () => {
        if (router?.location.pathname !== "/data-studio/apps") {
          await userEvent.keyboard("g{Shift>}a{/Shift}");
        }
        expect(router?.location.pathname).toBe("/data-studio/apps");
      });
    });

    it("does not navigate to data apps when they are not enabled", async () => {
      const { router } = await setup();

      await userEvent.keyboard("g{Shift>}a{/Shift}");
      expect(router?.location.pathname).toBe("/");
      await userEvent.keyboard("gt");

      await waitFor(() => expect(router?.location.pathname).toBe("/trash"));
    });

    it("does not navigate to Data Studio for users without access", async () => {
      const { router } = await setup({ user: createMockUser() });

      await waitForShortcutHandler(router);

      await userEvent.keyboard("gs");
      expect(router?.location.pathname).toBe("/trash");
    });

    it("does not navigate to admin settings for non-admins", async () => {
      const { router } = await setup({ user: createMockUser() });

      await waitForShortcutHandler(router);

      await userEvent.keyboard("ga");
      expect(router?.location.pathname).toBe("/trash");
    });
  });

  describe("creation", () => {
    it("c d opens dashboard creation", async () => {
      await setup();

      // The shortcut handler may not be listening yet when setup resolves, so the
      // first keystroke can be dropped. Re-send until the dialog opens, but never
      // after it has.
      await waitFor(async () => {
        if (!screen.queryByRole("dialog", { name: "New dashboard" })) {
          await userEvent.keyboard("cd");
        }
        expect(
          screen.getByRole("dialog", { name: "New dashboard" }),
        ).toBeInTheDocument();
      });
    });

    it.each([["c f", "cf", "collection"]])(
      "%s opens the %s modal",
      async (_name, keys, modalId) => {
        const { store } = await setup();

        // The shortcut handler may not be listening yet when setup resolves, so the
        // first keystroke can be dropped. Re-send until the modal opens, but never
        // after it has.
        await waitFor(async () => {
          if (store.getState().modal.id !== modalId) {
            await userEvent.keyboard(keys);
          }
          expect(store.getState().modal.id).toBe(modalId);
        });
      },
    );
  });

  describe("suppression", () => {
    it("ignores shortcuts while a text input holds focus", async () => {
      const { router } = await setup();

      await waitForShortcutHandler(router);

      const input = document.createElement("input");
      document.body.appendChild(input);
      input.focus();

      await userEvent.keyboard("gu");
      expect(router?.location.pathname).toBe("/trash");

      input.remove();
      document.body.focus();

      await userEvent.keyboard("gu");
      await waitFor(() =>
        expect(router?.location.pathname).toBe("/account/profile"),
      );
    });
  });

  describe("analytics", () => {
    it("reports the shortcut that was performed", async () => {
      const trackSimpleEvent = jest.spyOn(Analytics, "trackSimpleEvent");
      const { router } = await setup();

      await waitFor(async () => {
        if (router?.location.pathname !== "/trash") {
          await userEvent.keyboard("gt");
        }
        expect(trackSimpleEvent).toHaveBeenCalledWith({
          event: "keyboard_shortcut_performed",
          event_detail: "navigate-trash",
        });
      });
    });
  });
});

/**
 * Waits until the global shortcut handler is listening by pressing `g t` until
 * it navigates to `/trash`. The handler registers in an effect after `setup`
 * resolves, so keystrokes sent before then are dropped.
 */
async function waitForShortcutHandler(
  router: Awaited<ReturnType<typeof setup>>["router"],
) {
  await waitFor(async () => {
    if (router?.location.pathname !== "/trash") {
      await userEvent.keyboard("gt");
    }
    expect(router?.location.pathname).toBe("/trash");
  });
}
