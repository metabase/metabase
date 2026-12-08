import userEvent from "@testing-library/user-event";

import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { openInBlankWindow } from "metabase/utils/dom";
import type {
  Collection,
  RegularCollectionId,
  RemoteSyncType,
} from "metabase-types/api";
import { createMockCollection } from "metabase-types/api/mocks";

import { OfficialCollectionsWarning } from "./OfficialCollectionsWarning";

jest.mock("metabase/utils/dom", () => ({
  ...jest.requireActual("metabase/utils/dom"),
  openInBlankWindow: jest.fn(),
}));

const TITLE = "Move your old Official collections to git";

const OFFICIAL_COLLECTION = createMockCollection({
  id: 1,
  name: "Sales",
  authority_level: "official",
});
const REGULAR_COLLECTION = createMockCollection({
  id: 2,
  name: "Marketing",
  authority_level: null,
});
const OFFICIAL_CHILD_COLLECTION = createMockCollection({
  id: 3,
  name: "Campaigns",
  authority_level: "official",
  effective_ancestors: [REGULAR_COLLECTION],
});
const SYNCED_OFFICIAL_COLLECTION = createMockCollection({
  id: 7,
  name: "Finance",
  authority_level: "official",
  is_remote_synced: true,
});
const TENANT_ROOT_COLLECTION = createMockCollection({
  id: 8,
  name: "Customer dashboards",
  authority_level: null,
  namespace: "shared-tenant-collection",
});
const OFFICIAL_TENANT_COLLECTION = createMockCollection({
  id: 9,
  name: "Usage",
  authority_level: "official",
  namespace: "shared-tenant-collection",
  effective_ancestors: [TENANT_ROOT_COLLECTION],
});

type SetupOpts = {
  syncType?: RemoteSyncType;
  protectMainBranch?: boolean;
  collectionIds?: Record<RegularCollectionId, boolean>;
  collections?: Collection[];
  tenantCollections?: Collection[];
};

function setup({
  syncType = "read-write",
  protectMainBranch = false,
  collectionIds = {},
  collections = [],
  tenantCollections = [],
}: SetupOpts) {
  mockGetBoundingClientRect();
  renderWithProviders(
    <OfficialCollectionsWarning
      syncType={syncType}
      protectMainBranch={protectMainBranch}
      collectionIds={collectionIds}
      collections={collections}
      tenantCollections={tenantCollections}
    />,
  );
}

describe("OfficialCollectionsWarning", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it("shows warning when official collections exist", () => {
    setup({ collections: [OFFICIAL_COLLECTION] });

    expect(screen.getByText(TITLE)).toBeInTheDocument();
  });

  it("shows top-level collections collapsed", () => {
    setup({ collections: [OFFICIAL_CHILD_COLLECTION] });

    const table = screen.getByRole("treegrid", { name: "Collections" });
    expect(
      within(table).getByRole("row", { name: /Marketing/ }),
    ).toHaveAttribute("aria-level", "1");
    expect(
      within(table).queryByRole("row", { name: /Campaigns/ }),
    ).not.toBeInTheDocument();
  });

  it("shows official collections under their ancestors when expanded", async () => {
    setup({ collections: [OFFICIAL_CHILD_COLLECTION] });

    await userEvent.click(screen.getByRole("button", { name: "Expand" }));

    const table = screen.getByRole("treegrid", { name: "Collections" });
    expect(
      within(table).getByRole("row", { name: /Campaigns/ }),
    ).toHaveAttribute("aria-level", "2");
    expect(openInBlankWindow).not.toHaveBeenCalled();
  });

  it("opens official collections in new tab", async () => {
    setup({ collections: [OFFICIAL_COLLECTION] });

    await userEvent.click(screen.getByText("Sales"));

    expect(openInBlankWindow).toHaveBeenCalledTimes(1);
    expect(openInBlankWindow).toHaveBeenCalledWith("/collection/1-sales");
  });

  it("hides warning without official collections", () => {
    setup({ collections: [] });

    expect(screen.queryByText(TITLE)).not.toBeInTheDocument();
  });

  it("leaves out official collections whose top-level collection is turned on", async () => {
    setup({
      collections: [OFFICIAL_COLLECTION, OFFICIAL_CHILD_COLLECTION],
      collectionIds: {
        [OFFICIAL_COLLECTION.id]: true,
        [REGULAR_COLLECTION.id]: false,
      },
    });

    await userEvent.click(screen.getByRole("button", { name: "Expand" }));

    const table = screen.getByRole("treegrid", { name: "Collections" });
    expect(
      within(table).getByRole("row", { name: /Campaigns/ }),
    ).toBeInTheDocument();
    expect(
      within(table).queryByRole("row", { name: /Sales/ }),
    ).not.toBeInTheDocument();
  });

  it("shows synced official collections whose top-level collection is turned off", () => {
    setup({
      collections: [SYNCED_OFFICIAL_COLLECTION],
      collectionIds: { [SYNCED_OFFICIAL_COLLECTION.id]: false },
    });

    expect(
      within(screen.getByRole("treegrid", { name: "Collections" })).getByRole(
        "row",
        { name: /Finance/ },
      ),
    ).toBeInTheDocument();
  });

  it("hides warning when every top-level collection is turned on", () => {
    setup({
      collections: [OFFICIAL_COLLECTION],
      tenantCollections: [OFFICIAL_TENANT_COLLECTION],
      collectionIds: {
        [OFFICIAL_COLLECTION.id]: true,
        [TENANT_ROOT_COLLECTION.id]: true,
      },
    });

    expect(screen.queryByText(TITLE)).not.toBeInTheDocument();
  });

  it.each([
    { name: "read-only sync", syncType: "read-only", protectMainBranch: false },
    {
      name: "protected main branch",
      syncType: "read-write",
      protectMainBranch: true,
    },
  ] as const)(
    "uses saved sync state with $name",
    ({ syncType, protectMainBranch }) => {
      setup({
        collections: [OFFICIAL_COLLECTION, SYNCED_OFFICIAL_COLLECTION],
        syncType,
        protectMainBranch,
        collectionIds: {
          [OFFICIAL_COLLECTION.id]: true,
          [SYNCED_OFFICIAL_COLLECTION.id]: false,
        },
      });

      const table = screen.getByRole("treegrid", { name: "Collections" });
      expect(
        within(table).getByRole("row", { name: /Sales/ }),
      ).toBeInTheDocument();
      expect(
        within(table).queryByRole("row", { name: /Finance/ }),
      ).not.toBeInTheDocument();
    },
  );

  it("shows shared tenant collections in their own table", async () => {
    setup({ tenantCollections: [OFFICIAL_TENANT_COLLECTION] });

    await userEvent.click(screen.getByRole("button", { name: "Expand" }));

    const table = screen.getByRole("treegrid", {
      name: "Shared tenant collections",
    });
    expect(
      within(table).getByRole("row", { name: /Usage/ }),
    ).toBeInTheDocument();
    expect(screen.getByText("Shared tenant collections")).toBeInTheDocument();
    expect(
      screen.queryByRole("treegrid", { name: "Collections" }),
    ).not.toBeInTheDocument();
    expect(screen.queryByText("Collections")).not.toBeInTheDocument();
  });

  it("hides shared tenant collections table without official shared tenant collections", () => {
    setup({ collections: [OFFICIAL_COLLECTION] });

    expect(
      screen.getByRole("treegrid", { name: "Collections" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Shared tenant collections"),
    ).not.toBeInTheDocument();
  });

  it("sorts collections by name", () => {
    const zetaParent = createMockCollection({
      id: 4,
      name: "Zeta parent",
      authority_level: null,
    });
    setup({
      collections: [
        createMockCollection({
          id: 5,
          name: "Alpha",
          authority_level: "official",
          effective_ancestors: [zetaParent],
        }),
        createMockCollection({
          id: 6,
          name: "Beta",
          authority_level: "official",
        }),
      ],
    });

    const rows = within(
      screen.getByRole("treegrid", { name: "Collections" }),
    ).getAllByRole("row");
    expect(
      rows
        .filter((row) => row.getAttribute("aria-level") === "1")
        .map((row) => row.textContent),
    ).toEqual(["Beta", "Zeta parent"]);
  });
});
