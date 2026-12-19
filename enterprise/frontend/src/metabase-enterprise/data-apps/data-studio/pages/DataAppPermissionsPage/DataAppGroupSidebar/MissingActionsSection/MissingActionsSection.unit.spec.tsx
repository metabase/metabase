import userEvent from "@testing-library/user-event";

import {
  setupCollectionPermissionsGraphEndpoint,
  setupCollectionsEndpoints,
  setupGroupsEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, within } from "__support__/ui";
import type { DataAppMissingAction } from "metabase-types/api";
import {
  createMockCollection,
  createMockDataAppMissingAction,
  createMockGroup,
} from "metabase-types/api/mocks";

import { MissingActionsSection } from "./MissingActionsSection";

const FOLDER_ID = 5;

const FOLDER = createMockCollection({
  id: FOLDER_ID,
  name: "Shop actions",
  namespace: "data-actions",
  location: "/",
});

const ADMIN_GROUP = createMockGroup({
  id: 2,
  name: "Administrators",
  magic_group_type: "admin",
});

type SetupOpts = {
  actions: DataAppMissingAction[];
};

function setup({ actions }: SetupOpts) {
  setupGroupsEndpoint([ADMIN_GROUP]);
  setupCollectionsEndpoints({
    collections: [
      createMockCollection({
        id: "root",
        name: "Data actions",
        namespace: "data-actions",
      }),
      FOLDER,
    ],
  });
  setupCollectionPermissionsGraphEndpoint({
    revision: 1,
    groups: { [ADMIN_GROUP.id]: { root: "write", [FOLDER_ID]: "write" } },
  });
  const onPermissionsClose = jest.fn<void, []>();
  renderWithProviders(
    <MissingActionsSection
      actions={actions}
      onPermissionsClose={onPermissionsClose}
    />,
  );
  return { onPermissionsClose };
}

describe("MissingActionsSection", () => {
  it("lists the actions with their folders and links to them", async () => {
    setup({
      actions: [
        createMockDataAppMissingAction({
          id: 10,
          name: "Refund order",
          collection_id: FOLDER_ID,
          collection_name: "Shop actions",
        }),
        createMockDataAppMissingAction({
          id: 11,
          name: "Cancel order",
          collection_id: null,
          collection_name: null,
        }),
      ],
    });

    const section = screen.getByRole("region", { name: "Missing actions" });
    expect(within(section).getByText("2")).toBeInTheDocument();
    expect(within(section).getByText("Shop actions")).toBeInTheDocument();
    expect(within(section).getByText("Cancel order")).toBeInTheDocument();
    expect(within(section).getByText("Data actions")).toBeInTheDocument();

    await userEvent.click(within(section).getByText("Refund order"));
    expect(
      await screen.findByRole("menuitem", { name: /View action/ }),
    ).toHaveAttribute("href", "/data-studio/actions/10-refund-order");
  });

  it.each([
    { name: "a folder", collectionId: FOLDER_ID, title: "Shop actions" },
    { name: "the top level", collectionId: null, title: "Data actions" },
  ])(
    "edits the permissions of $name in place",
    async ({ collectionId, title }) => {
      const { onPermissionsClose } = setup({
        actions: [
          createMockDataAppMissingAction({
            name: "Refund order",
            collection_id: collectionId,
          }),
        ],
      });

      await userEvent.click(screen.getByText("Refund order"));
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Change permissions/ }),
      );

      const dialog = await screen.findByRole("dialog");
      expect(
        await within(dialog).findByRole("heading", {
          name: `Permissions for ${title}`,
        }),
      ).toBeInTheDocument();

      await userEvent.click(
        within(dialog).getByRole("button", { name: "Cancel" }),
      );
      expect(onPermissionsClose).toHaveBeenCalledTimes(1);
    },
  );
});
