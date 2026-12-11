import { screen, within } from "__support__/ui";
import * as Urls from "metabase/urls";
import { createMockCollection } from "metabase-types/api/mocks";

import { TEST_COLLECTION, setup } from "./setup";

const LIBRARY_DATA_COLLECTION = createMockCollection({
  id: 21,
  name: "Data",
  type: "library-data",
  is_library_root: true,
  location: "/20/",
  here: ["table"],
});

const LIBRARY_COLLECTION = createMockCollection({
  id: 20,
  name: "Library",
  type: "library",
  is_library_root: true,
  location: "/",
  below: ["table"],
  children: [LIBRARY_DATA_COLLECTION],
});

describe("nav > components > MainNavbar > library", () => {
  it("should show library collections in library section instead of collections", async () => {
    await setup({
      enterprisePlugins: ["library"],
      collections: [TEST_COLLECTION, LIBRARY_COLLECTION],
    });

    const librarySection = screen.getByRole("section", { name: "Library" });
    expect(
      within(librarySection).getByRole("treeitem", { name: "Data" }),
    ).toBeInTheDocument();
    const collectionTree = screen.getByRole("tree", {
      name: "collection-tree",
    });
    expect(
      within(collectionTree).getByText(TEST_COLLECTION.name),
    ).toBeInTheDocument();
    expect(
      within(collectionTree).queryByText(LIBRARY_COLLECTION.name),
    ).not.toBeInTheDocument();
  });

  it("should expand synthetic library section to selected collection", async () => {
    const teamCollection = createMockCollection({
      id: 22,
      name: "Team metrics",
      type: "library-metrics",
      location: "/20/",
      here: ["metric"],
    });
    await setup({
      enterprisePlugins: ["library"],
      collections: [
        createMockCollection({
          ...LIBRARY_COLLECTION,
          below: ["metric"],
          children: [teamCollection],
        }),
      ],
      route: "/collection/:slug",
      pathname: Urls.collection(teamCollection),
    });

    const librarySection = screen.getByRole("section", { name: "Library" });
    expect(
      await within(librarySection).findByRole("treeitem", {
        name: teamCollection.name,
      }),
    ).toHaveAttribute("aria-selected", "true");
  });
});
