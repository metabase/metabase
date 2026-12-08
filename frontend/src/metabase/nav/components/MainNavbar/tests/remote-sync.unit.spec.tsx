import { screen, within } from "__support__/ui";
import type { Collection } from "metabase-types/api";
import { createMockCollection } from "metabase-types/api/mocks";

import { TEST_COLLECTION, setup } from "./setup";

const METRICS_COLLECTION = createMockCollection({
  id: 21,
  name: "Metrics",
  type: "library-metrics",
  location: "/20/",
  is_remote_synced: true,
  here: ["metric"],
});

const LIBRARY_COLLECTION = createMockCollection({
  id: 20,
  name: "Library",
  type: "library",
  location: "/",
  is_remote_synced: true,
  here: ["collection"],
  below: ["metric"],
  children: [METRICS_COLLECTION],
});

const SYNCED_COLLECTION = createMockCollection({
  id: 30,
  name: "Synced reports",
  location: "/",
  is_remote_synced: true,
});

type SetupOpts = {
  isRemoteSyncEnabled: boolean;
  libraryCollection?: Collection;
};

function setupRemoteSync({
  isRemoteSyncEnabled,
  libraryCollection = LIBRARY_COLLECTION,
}: SetupOpts) {
  return setup({
    enterprisePlugins: ["library", "remote_sync"],
    isRemoteSyncEnabled,
    collections: [TEST_COLLECTION, SYNCED_COLLECTION, libraryCollection],
  });
}

describe("nav > components > MainNavbar > remote sync", () => {
  it("should show synced collections in official collections section and keep library section while remote sync is enabled", async () => {
    await setupRemoteSync({ isRemoteSyncEnabled: true });

    const librarySection = screen.getByRole("section", { name: "Library" });
    expect(within(librarySection).getByText("Metrics")).toBeInTheDocument();

    const officialSection = screen.getByRole("section", {
      name: "Official collections",
    });
    expect(
      within(officialSection).getByText("Synced reports"),
    ).toBeInTheDocument();
    expect(
      within(officialSection).queryByText("Library"),
    ).not.toBeInTheDocument();
    expect(
      within(officialSection).queryByText(TEST_COLLECTION.name),
    ).not.toBeInTheDocument();

    const collectionsSection = screen.getByRole("section", {
      name: "Collections",
    });
    expect(
      within(collectionsSection).getByText(TEST_COLLECTION.name),
    ).toBeInTheDocument();
    expect(
      within(collectionsSection).queryByText("Synced reports"),
    ).not.toBeInTheDocument();
  });

  it("should show library section for library that is not synced while remote sync is enabled", async () => {
    await setupRemoteSync({
      isRemoteSyncEnabled: true,
      libraryCollection: createMockCollection({
        ...LIBRARY_COLLECTION,
        is_remote_synced: false,
        children: [
          createMockCollection({
            ...METRICS_COLLECTION,
            is_remote_synced: false,
          }),
        ],
      }),
    });

    const librarySection = screen.getByRole("section", { name: "Library" });
    expect(within(librarySection).getByText("Metrics")).toBeInTheDocument();
    expect(
      within(
        screen.getByRole("section", { name: "Official collections" }),
      ).queryByText("Library"),
    ).not.toBeInTheDocument();
    expect(
      within(screen.getByRole("section", { name: "Collections" })).queryByText(
        "Library",
      ),
    ).not.toBeInTheDocument();
  });

  it("should show synced collections in collections section and keep library section while remote sync is disabled", async () => {
    await setupRemoteSync({ isRemoteSyncEnabled: false });

    expect(
      screen.queryByRole("section", { name: "Official collections" }),
    ).not.toBeInTheDocument();
    const librarySection = screen.getByRole("section", { name: "Library" });
    expect(within(librarySection).getByText("Metrics")).toBeInTheDocument();
    const collectionsSection = screen.getByRole("section", {
      name: "Collections",
    });
    expect(
      within(collectionsSection).getByText("Synced reports"),
    ).toBeInTheDocument();
  });
});
