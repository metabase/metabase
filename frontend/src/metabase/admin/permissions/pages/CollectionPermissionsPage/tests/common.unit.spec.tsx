import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { screen, waitFor, within } from "__support__/ui";
import { checkNotNull } from "metabase/utils/types";
import type { CollectionPermissionsGraph, GroupInfo } from "metabase-types/api";
import { createMockCollection } from "metabase-types/api/mocks";

import { defaultCollections, defaultPermissionsGraph, setup } from "./setup";

// Three levels deep, as the toggle affects every descendant
const THIRD_COLLECTION = createMockCollection({
  id: 12,
  name: "Third collection",
  location: "/10/11/",
  children: [],
});
const SECOND_COLLECTION = createMockCollection({
  id: 11,
  name: "Second collection",
  location: "/10/",
  children: [THIRD_COLLECTION],
});
const FIRST_COLLECTION = createMockCollection({
  id: 10,
  name: "First collection",
  location: "/",
  children: [SECOND_COLLECTION],
});
const NESTED_ROOT_COLLECTION = createMockCollection({
  id: "root",
  name: "Our analytics",
  children: [FIRST_COLLECTION],
});

const NESTED_GROUPS: GroupInfo[] = [
  {
    id: 1,
    name: "All Users",
    member_count: 5,
    magic_group_type: "all-internal-users",
  },
  { id: 2, name: "Administrators", member_count: 1, magic_group_type: "admin" },
  { id: 3, name: "collection", member_count: 1, magic_group_type: null },
  { id: 4, name: "data", member_count: 1, magic_group_type: null },
  { id: 5, name: "nosql", member_count: 1, magic_group_type: null },
  { id: 6, name: "readonly", member_count: 1, magic_group_type: null },
];

const NESTED_GROUP_VALUES = {
  1: "none",
  2: "write",
  3: "write",
  4: "none",
  5: "none",
  6: "read",
} as const;

const NESTED_PERMISSIONS_GRAPH: CollectionPermissionsGraph = {
  revision: 5,
  groups: Object.fromEntries(
    Object.entries(NESTED_GROUP_VALUES).map(([groupId, value]) => [
      groupId,
      { root: value, 10: value, 11: value, 12: value },
    ]),
  ),
};

const setupNested = () =>
  setup({
    collections: [FIRST_COLLECTION],
    rootCollection: NESTED_ROOT_COLLECTION,
    permissionGroups: NESTED_GROUPS,
    permissionsGraph: NESTED_PERMISSIONS_GRAPH,
    initialRoute: `/admin/permissions/collections/${SECOND_COLLECTION.id}`,
  });

const getSidebarItems = () =>
  screen.getAllByRole("menuitem").map((item) => item.textContent);

const selectSidebarItem = async (name: string) =>
  userEvent.click(await screen.findByRole("menuitem", { name }));

const getPermissionTableRows = () =>
  within(screen.getByTestId("permission-table"))
    .getAllByRole("row")
    .slice(1) // header row
    .map((row) => [
      within(row).getAllByRole("cell")[0].textContent,
      within(row).getByTestId("permissions-select").textContent,
    ]);

const expectAllUsersValue = async (collectionName: string, value: string) => {
  expect(
    await screen.findByText(`Permissions for ${collectionName}`),
  ).toBeInTheDocument();
  // The rows wait for the permissions graph
  await waitFor(() =>
    expect(getPermissionTableRows()).toEqual([
      ["Administrators", "Curate"],
      ["All Users", value],
      ["collection", "Curate"],
      ["data", "No access"],
      ["nosql", "No access"],
      ["readonly", "View"],
    ]),
  );
};

const openAllUsersSelect = async () => {
  const row = screen.getByRole("row", { name: /All Users/ });
  await userEvent.click(within(row).getByTestId("permissions-select"));
  return screen.findByRole("dialog");
};

const getOptionNames = (popover: HTMLElement) =>
  within(popover)
    .getAllByRole("option")
    .map((option) => option.textContent);

describe("Admin > CollectionPermissionsPage", () => {
  describe("CollectionPermissionsPage", () => {
    it("should show a collections tree in the sidebar", async () => {
      await setup();

      expect(
        await screen.findByText("Select a collection to see its permissions"),
      ).toBeVisible();
      expect(await screen.findByText("Our analytics")).toBeVisible();
      const collectionItems = await screen.findAllByRole("menuitem", {
        name: /Collection One/,
      });
      expect(collectionItems[0]).toBeVisible();

      const collectionTwoItems = await screen.findAllByRole("menuitem", {
        name: /Collection Two/,
      });
      expect(collectionTwoItems[0]).toBeVisible();
    });

    it("should allow expansion of nested collections", async () => {
      await setup();

      const collection1 = (
        await screen.findAllByRole("menuitem", { name: /Collection One/ })
      )[0];
      expect(screen.queryAllByText("Nested One")).toHaveLength(0);
      await userEvent.click(collection1);
      expect(await screen.findByText("Nested One")).toBeInTheDocument();
    });

    it("should not show personal collection", async () => {
      await setup();

      expect(
        await screen.findByRole("menuitem", { name: /Collection One/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /Personal/ }),
      ).not.toBeInTheDocument();
    });

    it("should not show the trash", async () => {
      // The collection tree mock, like the API, drops the trash only when the
      // request excludes archived collections.
      const trashCollection = createMockCollection({
        id: 20000000,
        name: "Trash",
        type: "trash",
      });
      await setup({ collections: [...defaultCollections, trashCollection] });

      expect(
        await screen.findByRole("menuitem", { name: /Collection One/ }),
      ).toBeInTheDocument();
      expect(
        screen.queryByRole("menuitem", { name: /Trash/ }),
      ).not.toBeInTheDocument();
      const treeRequestUrl = fetchMock.callHistory.lastCall(
        "path:/api/collection/tree",
      )?.url;
      expect(
        new URL(checkNotNull(treeRequestUrl)).searchParams.get(
          "exclude-archived",
        ),
      ).toBe("true");
    });

    it("should show a permissions table for the selected collection", async () => {
      await setup();

      expect(
        await screen.findByText("Select a collection to see its permissions"),
      ).toBeVisible();

      await userEvent.click(
        (await screen.findAllByRole("menuitem", { name: /Collection One/ }))[0],
      );
      await userEvent.click(
        (await screen.findAllByRole("menuitem", { name: /Nested One/ }))[0],
      );

      expect(
        await screen.findByText("Permissions for Nested One"),
      ).toBeVisible();
      expect(await screen.findByText("Administrators")).toBeVisible();
      expect(await screen.findByText("All internal users")).toBeVisible();
      expect(await screen.findByText("Other Users")).toBeVisible();

      // 1 groups has write, 1 has read, 1 has none
      expect(await screen.findByText("Curate")).toBeInTheDocument();
      expect(await screen.findByText("View")).toBeInTheDocument();
      expect(await screen.findByText("No access")).toBeInTheDocument();
    });

    it("can change group permissions", async () => {
      await setup();

      expect(
        await screen.findByText("Select a collection to see its permissions"),
      ).toBeVisible();

      await userEvent.click(
        (await screen.findAllByRole("menuitem", { name: /Collection One/ }))[0],
      );
      await userEvent.click(
        (await screen.findAllByRole("menuitem", { name: /Nested One/ }))[0],
      );

      // change Other users from no access to view
      await userEvent.click(await screen.findByText("No access"));
      const listbox = await screen.findByRole("listbox");
      await userEvent.click(within(listbox).getByText("View"));

      expect(
        await screen.findByText("You've made changes to permissions."),
      ).toBeInTheDocument();

      await userEvent.click(await screen.findByText("Save changes"));

      // are you sure you want to save?
      await userEvent.click(await screen.findByText("Yes"));

      expect(
        screen.queryByText("You've made changes to permissions."),
      ).not.toBeInTheDocument();

      expect(await screen.findByText("Curate")).toBeInTheDocument();
      expect(await screen.findAllByText("View")).toHaveLength(2);
      expect(screen.queryByText("No access")).not.toBeInTheDocument();

      const lastCall = fetchMock.callHistory.lastCall(
        "path:/api/collection/graph",
        { method: "PUT" },
      );
      const lastRequest =
        typeof lastCall?.options?.body === "string"
          ? JSON.parse(lastCall?.options?.body)
          : undefined;

      expect(lastRequest).toEqual({
        ...defaultPermissionsGraph,
        groups: {
          3: {
            ...defaultPermissionsGraph.groups[3],
            3: "read",
          },
        },
      });
    });

    it("can propagate permissions changes to sub-collection", async () => {
      await setup();

      expect(
        await screen.findByText("Select a collection to see its permissions"),
      ).toBeVisible();

      await userEvent.click(
        (await screen.findAllByRole("menuitem", { name: /Collection One/ }))[0],
      );

      // change other users from read to curate on collection one
      // should also change permissions on nested one from no access to curate
      const otherUsersRow = await screen
        .findAllByRole("row")
        .then((rows) => rows[3]);

      expect(within(otherUsersRow).getByText("Other Users")).toBeVisible();
      await userEvent.click(within(otherUsersRow).getByText("View"));

      const popover = await screen.findByRole("dialog");
      await userEvent.click(within(popover).getByRole("switch")); // propagate switch
      await userEvent.click(within(popover).getByText("Curate"));

      expect(
        await screen.findByText("You've made changes to permissions."),
      ).toBeInTheDocument();

      await userEvent.click(await screen.findByText("Save changes"));

      // are you sure you want to save?
      await userEvent.click(await screen.findByText("Yes"));

      expect(
        screen.queryByText("You've made changes to permissions."),
      ).not.toBeInTheDocument();

      expect(await screen.findAllByText("Curate")).toHaveLength(3);
      expect(screen.queryByText("No access")).not.toBeInTheDocument();

      const lastCall = fetchMock.callHistory.lastCall(
        "path:/api/collection/graph",
        { method: "PUT" },
      );
      const lastRequest =
        typeof lastCall?.options?.body === "string"
          ? JSON.parse(lastCall?.options?.body)
          : undefined;

      expect(lastRequest).toEqual({
        ...defaultPermissionsGraph,
        groups: {
          3: {
            ...defaultPermissionsGraph.groups[3],
            1: "write",
            3: "write",
          },
        },
      });
    });

    it("should show toggle to change sub-collection permissions if the collection has sub-collections", async () => {
      await setup();

      await userEvent.click(
        (await screen.findAllByRole("menuitem", { name: /Collection One/ }))[0],
      );
      await userEvent.click(await screen.findByText("View"));

      expect(
        await screen.findByText("Also change sub-collections"),
      ).toBeInTheDocument();
    });

    it("should not show toggle to change sub-collection permissions if the collection does not have sub-collections", async () => {
      await setup();

      await userEvent.click(
        (await screen.findAllByRole("menuitem", { name: /Collection One/ }))[0],
      );
      await userEvent.click(
        (await screen.findAllByRole("menuitem", { name: /Nested One/ }))[0],
      );
      await userEvent.click(await screen.findByText("View"));

      expect(
        screen.queryByText("Also change sub-collections"),
      ).not.toBeInTheDocument();
    });
  });

  describe("sub-collections toggle (metabase#30494)", () => {
    it("lists the collection tree and the options of each collection", async () => {
      await setup({
        collections: [FIRST_COLLECTION],
        rootCollection: NESTED_ROOT_COLLECTION,
        permissionGroups: NESTED_GROUPS,
        permissionsGraph: NESTED_PERMISSIONS_GRAPH,
      });

      expect(await screen.findByText("Our analytics")).toBeInTheDocument();
      expect(getSidebarItems()).toEqual(["Our analytics", "First collection"]);

      await selectSidebarItem("First collection");
      expect(getSidebarItems()).toEqual([
        "Our analytics",
        "First collection",
        "Second collection",
      ]);

      await selectSidebarItem("Second collection");
      await expectAllUsersValue("Second collection", "No access");

      // A collection with children lists its current value, so the toggle can
      // apply it to the children
      expect(getOptionNames(await openAllUsersSelect())).toEqual([
        "Curate",
        "View",
        "No access",
      ]);

      await selectSidebarItem("Third collection");
      await expectAllUsersValue("Third collection", "No access");
      expect(getOptionNames(await openAllUsersSelect())).toEqual([
        "Curate",
        "View",
      ]);
    });

    it("does not propagate a change to sub-collections after the toggle is turned off", async () => {
      await setupNested();
      await expectAllUsersValue("Second collection", "No access");

      let popover = await openAllUsersSelect();
      await userEvent.click(within(popover).getByRole("switch"));
      await userEvent.click(within(popover).getByText("View"));

      popover = await openAllUsersSelect();
      expect(within(popover).getByRole("switch")).toBeChecked();
      await userEvent.click(within(popover).getByRole("switch"));
      expect(within(popover).getByRole("switch")).not.toBeChecked();

      await selectSidebarItem("Third collection");
      await expectAllUsersValue("Third collection", "No access");

      await selectSidebarItem("Second collection");
      await expectAllUsersValue("Second collection", "View");
    });

    it("propagates a change only down to sub-collections and saves it", async () => {
      await setupNested();
      await expectAllUsersValue("Second collection", "No access");

      let popover = await openAllUsersSelect();
      await userEvent.click(within(popover).getByRole("switch"));
      await userEvent.click(within(popover).getByText("View"));

      await selectSidebarItem("Third collection");
      await expectAllUsersValue("Third collection", "View");

      await selectSidebarItem("First collection");
      await expectAllUsersValue("First collection", "No access");

      popover = await openAllUsersSelect();
      expect(within(popover).getByRole("switch")).not.toBeChecked();
      await userEvent.click(within(popover).getByText("Curate"));

      await selectSidebarItem("Second collection");
      await expectAllUsersValue("Second collection", "View");

      await userEvent.click(
        screen.getByRole("button", { name: "Save changes" }),
      );
      const modal = await screen.findByRole("dialog", {
        name: "Save permissions?",
      });
      expect(
        within(modal).getByText("Are you sure you want to do this?"),
      ).toBeInTheDocument();
      await userEvent.click(within(modal).getByRole("button", { name: "Yes" }));

      await waitFor(() =>
        expect(
          screen.queryByRole("button", { name: "Save changes" }),
        ).not.toBeInTheDocument(),
      );
      expect(
        screen.queryByText("You've made changes to permissions."),
      ).not.toBeInTheDocument();
      await expectAllUsersValue("Second collection", "View");

      const putCall = fetchMock.callHistory.lastCall(
        "path:/api/collection/graph",
        { method: "PUT" },
      );
      expect(JSON.parse(String(putCall?.options?.body))).toEqual({
        revision: NESTED_PERMISSIONS_GRAPH.revision,
        groups: {
          1: { root: "none", 10: "write", 11: "read", 12: "read" },
        },
      });
    });
  });

  it("hides the tenant collections tab when tenants feature is not available", async () => {
    await setup();

    expect(
      screen.queryByRole("tab", { name: "Shared collections" }),
    ).not.toBeInTheDocument();
  });
});
