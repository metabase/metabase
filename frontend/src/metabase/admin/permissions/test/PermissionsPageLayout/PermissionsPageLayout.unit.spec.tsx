import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { screen, waitFor, within } from "__support__/ui";
import { getSetting } from "metabase/settings";

import {
  ALL_USERS_GROUP,
  DATA_GROUP,
  SAMPLE_DATABASE,
  SPLIT_PERMISSIONS_MESSAGE,
  confirmSave,
  getLastRequestBody,
  getPermissionsSelect,
  modifyPermission,
  openGroup,
  selectSidebarItem,
  setup,
} from "./setup";

describe("PermissionsPageLayout", () => {
  describe("leaving with unsaved changes", () => {
    it("warns when leaving the data permissions with unsaved changes", async () => {
      const { router } = setup({ initialRoute: "/admin/permissions" });
      await openGroup("All Users");

      await modifyPermission("Sample Database", "Query builder and native");
      expect(
        screen.getByText("You've made changes to permissions."),
      ).toBeInTheDocument();

      // Switching to the databases focus stays in the data permissions
      await userEvent.click(screen.getByRole("tab", { name: "Databases" }));
      await waitFor(() =>
        expect(router?.location.pathname).toMatch(
          /^\/admin\/permissions\/data\/database\/?$/,
        ),
      );
      expect(
        await screen.findByText("Select a database to see group permissions"),
      ).toBeInTheDocument();
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "Collections" }));
      let modal = await screen.findByRole("dialog", {
        name: "Discard your changes?",
      });
      expect(
        within(modal).getByText(
          "Your changes haven't been saved, so you'll lose them if you navigate away.",
        ),
      ).toBeInTheDocument();
      await userEvent.click(
        within(modal).getByRole("button", { name: "Cancel" }),
      );

      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
      expect(router?.location.pathname).toMatch(
        /^\/admin\/permissions\/data\/database\/?$/,
      );

      await userEvent.click(screen.getByRole("tab", { name: "Collections" }));
      modal = await screen.findByRole("dialog", {
        name: "Discard your changes?",
      });
      await userEvent.click(
        within(modal).getByRole("button", { name: "Discard changes" }),
      );

      await waitFor(() =>
        expect(router?.location.pathname).toBe(
          "/admin/permissions/collections",
        ),
      );
    });

    it("warns when leaving the collection permissions with unsaved changes", async () => {
      const { router } = setup({
        initialRoute: "/admin/permissions/collections",
      });

      await selectSidebarItem("First collection");
      expect(
        await screen.findByText("Permissions for First collection"),
      ).toBeInTheDocument();
      await userEvent.click(getPermissionsSelect("All Users"));
      const popover = await screen.findByRole("dialog");
      await userEvent.click(within(popover).getByRole("switch"));
      await userEvent.click(within(popover).getByText("View"));
      expect(
        screen.getByText("You've made changes to permissions."),
      ).toBeInTheDocument();

      // Switching to another collection stays in the collection permissions
      await selectSidebarItem("Our analytics");
      expect(
        await screen.findByText("Permissions for Our analytics"),
      ).toBeInTheDocument();
      expect(router?.location.pathname).toBe(
        "/admin/permissions/collections/root",
      );
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();

      await userEvent.click(screen.getByRole("tab", { name: "Data" }));
      let modal = await screen.findByRole("dialog", {
        name: "Discard your changes?",
      });
      expect(
        within(modal).getByText(
          "Your changes haven't been saved, so you'll lose them if you navigate away.",
        ),
      ).toBeInTheDocument();
      await userEvent.click(
        within(modal).getByRole("button", { name: "Cancel" }),
      );

      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );
      expect(router?.location.pathname).toBe(
        "/admin/permissions/collections/root",
      );

      await userEvent.click(screen.getByRole("tab", { name: "Data" }));
      modal = await screen.findByRole("dialog", {
        name: "Discard your changes?",
      });
      await userEvent.click(
        within(modal).getByRole("button", { name: "Discard changes" }),
      );

      await waitFor(() =>
        expect(router?.location.pathname).toBe("/admin/permissions/data/group"),
      );
    });
  });

  it("shows the error of a failed save", async () => {
    const { store } = setup({
      initialRoute: `/admin/permissions/data/group/${ALL_USERS_GROUP.id}`,
    });
    // The page drops the promise of the save thunk, so its rejection would be
    // unhandled and fail the test (see the PR findings). Record it instead.
    const saveRejections: unknown[] = [];
    const dispatch = store.dispatch;
    const observingDispatch = (action: Parameters<typeof dispatch>[0]) => {
      const result: unknown = dispatch(action);
      if (result instanceof Promise) {
        result.catch((error: unknown) => saveRejections.push(error));
      }
      return result;
    };
    // It returns whatever the real dispatch returns, so the overloaded
    // signature of the store's dispatch still holds
    store.dispatch = observingDispatch as typeof dispatch;
    expect(
      await screen.findByText("Permissions for the All Users group"),
    ).toBeInTheDocument();
    fetchMock.put("path:/api/permissions/graph", {
      status: 500,
      body: "Server error",
    });

    await modifyPermission("Sample Database", "Query builder and native");
    await confirmSave();

    const errorModal = await screen.findByRole("dialog", {
      name: "There was an error saving",
    });
    expect(within(errorModal).getByText("Server error")).toBeInTheDocument();

    expect(getLastRequestBody("path:/api/permissions/graph")).toEqual({
      revision: 1,
      groups: {
        [ALL_USERS_GROUP.id]: {
          [SAMPLE_DATABASE.id]: expect.objectContaining({
            "create-queries": "query-builder-and-native",
          }),
        },
      },
    });
    expect(saveRejections).toEqual([{ status: 500, data: "Server error" }]);
  });

  describe("permissions revision", () => {
    const REVISION_CHANGED_MODAL = "Someone just changed permissions";

    it("does not show the revision modal when nobody else changed permissions", async () => {
      setup({ initialRoute: "/admin/permissions" });
      await openGroup("collection");
      await modifyPermission("Sample Database", "Query builder and native");

      await openGroup("data");
      // The data group graph has loaded
      expect(
        within(getPermissionsSelect("Sample Database")).getByText(
          "Query builder and native",
        ),
      ).toBeInTheDocument();
      expect(
        fetchMock.callHistory.called(
          `path:/api/permissions/graph/group/${DATA_GROUP.id}`,
        ),
      ).toBe(true);
      expect(
        screen.queryByRole("dialog", { name: REVISION_CHANGED_MODAL }),
      ).not.toBeInTheDocument();
    });

    it("shows a modal when the revision changes while editing in the group focused view", async () => {
      const { revisionState } = setup({ initialRoute: "/admin/permissions" });
      await openGroup("collection");
      await modifyPermission("Sample Database", "Query builder and native");

      // Another admin saves permissions
      revisionState.revision = 2;
      await selectSidebarItem("data");

      const modal = await screen.findByRole("dialog", {
        name: REVISION_CHANGED_MODAL,
      });
      expect(
        within(modal).getByRole("button", { name: "Refresh the page" }),
      ).toBeInTheDocument();
    });

    it("shows a modal when the revision changes while editing, then opening the database focused view", async () => {
      const { revisionState } = setup({ initialRoute: "/admin/permissions" });
      await openGroup("collection");
      await modifyPermission("Sample Database", "Query builder and native");

      // Another admin saves permissions
      revisionState.revision = 2;
      await userEvent.click(screen.getByRole("tab", { name: "Databases" }));
      expect(
        screen.queryByRole("dialog", { name: REVISION_CHANGED_MODAL }),
      ).not.toBeInTheDocument();
      await selectSidebarItem("Sample Database");

      expect(
        await screen.findByRole("dialog", { name: REVISION_CHANGED_MODAL }),
      ).toBeInTheDocument();
      expect(
        fetchMock.callHistory.called(
          `path:/api/permissions/graph/db/${SAMPLE_DATABASE.id}`,
        ),
      ).toBe(true);
    });
  });

  describe("split permissions modal and banner (metabase#45073)", () => {
    const SPLIT_PERMISSIONS_MODAL = /permissions may look different/;

    it("dismisses the modal and the banner for good", async () => {
      const { unmount, settingsStore } = setup({
        initialRoute: "/admin/permissions",
        settings: {
          "show-updated-permission-modal": true,
          "show-updated-permission-banner": true,
        },
      });

      const modal = await screen.findByRole("dialog", {
        name: SPLIT_PERMISSIONS_MODAL,
      });
      await userEvent.click(
        within(modal).getByRole("button", { name: "Got it" }),
      );
      await waitFor(() =>
        expect(
          screen.queryByRole("dialog", { name: SPLIT_PERMISSIONS_MODAL }),
        ).not.toBeInTheDocument(),
      );
      await waitFor(() =>
        expect(settingsStore["show-updated-permission-modal"]).toBe(false),
      );
      expect(
        getLastRequestBody("path:/api/setting/show-updated-permission-modal"),
      ).toEqual({ value: false });

      await userEvent.click(
        screen.getByRole("menuitem", { name: "All Users" }),
      );
      const banner = await screen.findByRole("alert");
      expect(banner).toHaveTextContent(SPLIT_PERMISSIONS_MESSAGE);
      const sessionPropertiesFetches = fetchMock.callHistory.calls(
        "path:/api/session/properties",
      ).length;
      await userEvent.click(within(banner).getByRole("button"));

      // The dismissal saves the setting, then refetches the session properties
      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(
            "path:/api/setting/show-updated-permission-banner",
          ),
        ).toBe(true),
      );
      expect(
        getLastRequestBody("path:/api/setting/show-updated-permission-banner"),
      ).toEqual({ value: false });
      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls("path:/api/session/properties").length,
        ).toBeGreaterThan(sessionPropertiesFetches),
      );
      await fetchMock.callHistory.flush(true);
      await waitFor(() =>
        expect(screen.queryByRole("alert")).not.toBeInTheDocument(),
      );

      // Reload: the app boots with the settings the backend now returns
      unmount();
      fetchMock.removeRoutes();
      fetchMock.clearHistory();
      setup({
        initialRoute: `/admin/permissions/data/group/${ALL_USERS_GROUP.id}`,
        settings: {
          "show-updated-permission-modal":
            settingsStore["show-updated-permission-modal"] === true,
          "show-updated-permission-banner":
            settingsStore["show-updated-permission-banner"] === true,
        },
      });
      expect(
        await screen.findByText("Permissions for the All Users group"),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("menuitem", { name: "All Users" }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("dialog", { name: SPLIT_PERMISSIONS_MODAL }),
      ).not.toBeInTheDocument();
      expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    });

    it("dismisses the modal even if saving the setting fails", async () => {
      const { router, store } = setup({
        initialRoute: "/admin/permissions",
        settings: { "show-updated-permission-modal": true },
      });
      fetchMock.removeRoute("update-setting");
      fetchMock.put("path:/api/setting/show-updated-permission-modal", 500);

      const modal = await screen.findByRole("dialog", {
        name: SPLIT_PERMISSIONS_MODAL,
      });
      await userEvent.click(
        within(modal).getByRole("button", { name: "Got it" }),
      );
      await waitFor(() =>
        expect(
          fetchMock.callHistory.called(
            "path:/api/setting/show-updated-permission-modal",
          ),
        ).toBe(true),
      );
      // The failed write rolls the optimistic setting back to `true`, and the
      // modal must stay dismissed after that
      await waitFor(() =>
        expect(
          getSetting(store.getState(), "show-updated-permission-modal"),
        ).toBe(true),
      );
      expect(
        screen.queryByRole("dialog", { name: SPLIT_PERMISSIONS_MODAL }),
      ).not.toBeInTheDocument();

      await userEvent.click(
        screen.getByRole("menuitem", { name: "All Users" }),
      );
      await waitFor(() =>
        expect(router?.location.pathname).toBe(
          `/admin/permissions/data/group/${ALL_USERS_GROUP.id}`,
        ),
      );
      expect(
        await screen.findByText("Permissions for the All Users group"),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("dialog", { name: SPLIT_PERMISSIONS_MODAL }),
      ).not.toBeInTheDocument();
    });
  });
});
