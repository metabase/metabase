import userEvent from "@testing-library/user-event";

import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { openInBlankWindow } from "metabase/utils/dom";
import type { Collection } from "metabase-types/api";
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

type SetupOpts = {
  collections: Collection[];
};

function setup({ collections }: SetupOpts) {
  mockGetBoundingClientRect();
  renderWithProviders(<OfficialCollectionsWarning collections={collections} />);
}

describe("OfficialCollectionsWarning", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it("shows warning when official collections exist", () => {
    setup({ collections: [OFFICIAL_COLLECTION] });

    expect(screen.getByText(TITLE)).toBeInTheDocument();
  });

  it("shows official collections under their ancestors", () => {
    setup({ collections: [OFFICIAL_CHILD_COLLECTION] });

    const table = screen.getByRole("treegrid", {
      name: "Official collections to move to git",
    });
    expect(
      within(table).getByRole("row", { name: /Marketing/ }),
    ).toHaveAttribute("aria-level", "1");
    expect(
      within(table).getByRole("row", { name: /Campaigns/ }),
    ).toHaveAttribute("aria-level", "2");
  });

  it("opens official collections in new tab", async () => {
    setup({ collections: [OFFICIAL_COLLECTION] });

    await userEvent.click(screen.getByText("Sales"));

    expect(openInBlankWindow).toHaveBeenCalledTimes(1);
    expect(openInBlankWindow).toHaveBeenCalledWith("/collection/1-sales");
  });

  it("collapses collections without opening them", async () => {
    setup({ collections: [OFFICIAL_CHILD_COLLECTION] });

    await userEvent.click(screen.getByRole("button", { name: "Collapse" }));

    expect(screen.queryByText("Campaigns")).not.toBeInTheDocument();
    expect(openInBlankWindow).not.toHaveBeenCalled();
  });

  it("hides warning without official collections", () => {
    setup({ collections: [] });

    expect(screen.queryByText(TITLE)).not.toBeInTheDocument();
  });

  it("leaves out official collections that are already synced", () => {
    setup({ collections: [OFFICIAL_COLLECTION, SYNCED_OFFICIAL_COLLECTION] });

    const table = screen.getByRole("treegrid", {
      name: "Official collections to move to git",
    });
    expect(
      within(table).getByRole("row", { name: /Sales/ }),
    ).toBeInTheDocument();
    expect(
      within(table).queryByRole("row", { name: /Finance/ }),
    ).not.toBeInTheDocument();
  });

  it("hides warning when every official collection is synced", () => {
    setup({ collections: [SYNCED_OFFICIAL_COLLECTION] });

    expect(screen.queryByText(TITLE)).not.toBeInTheDocument();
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
      screen.getByRole("treegrid", {
        name: "Official collections to move to git",
      }),
    ).getAllByRole("row");
    expect(
      rows
        .filter((row) => row.getAttribute("aria-level") === "1")
        .map((row) => row.textContent),
    ).toEqual(["Beta", "Zeta parent"]);
  });
});
