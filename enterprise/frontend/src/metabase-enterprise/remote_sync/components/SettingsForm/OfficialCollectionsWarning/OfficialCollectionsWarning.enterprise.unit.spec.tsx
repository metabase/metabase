import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupCollectionsEndpoints } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { openInBlankWindow } from "metabase/utils/dom";
import type { Collection } from "metabase-types/api";
import {
  createMockCollection,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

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

type SetupOpts = {
  collections: Collection[];
};

function setup({ collections }: SetupOpts) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ official_collections: true }),
  });
  setupEnterpriseOnlyPlugin("official_collections");
  setupCollectionsEndpoints({ collections });
  mockGetBoundingClientRect();
  renderWithProviders(<OfficialCollectionsWarning />, {
    storeInitialState: createMockState({ settings }),
  });
}

describe("OfficialCollectionsWarning (enterprise)", () => {
  beforeEach(() => {
    jest.clearAllMocks();
  });

  it("shows warning when official collections exist", async () => {
    setup({ collections: [REGULAR_COLLECTION, OFFICIAL_COLLECTION] });

    expect(await screen.findByText(TITLE)).toBeInTheDocument();
  });

  it("shows official collections under their ancestors", async () => {
    const officialChild = createMockCollection({
      id: 3,
      name: "Campaigns",
      authority_level: "official",
      effective_ancestors: [REGULAR_COLLECTION],
    });
    setup({ collections: [officialChild] });

    const table = await screen.findByRole("treegrid", {
      name: "Official collections",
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

    await userEvent.click(await screen.findByText("Sales"));

    expect(openInBlankWindow).toHaveBeenCalledTimes(1);
    expect(openInBlankWindow).toHaveBeenCalledWith("/collection/1-sales");
  });

  it("collapses collections without opening them", async () => {
    const officialChild = createMockCollection({
      id: 3,
      name: "Campaigns",
      authority_level: "official",
      effective_ancestors: [REGULAR_COLLECTION],
    });
    setup({ collections: [officialChild] });

    await userEvent.click(
      await screen.findByRole("button", { name: "Collapse" }),
    );

    expect(screen.queryByText("Campaigns")).not.toBeInTheDocument();
    expect(openInBlankWindow).not.toHaveBeenCalled();
  });

  it("hides warning without official collections", async () => {
    setup({ collections: [REGULAR_COLLECTION] });

    await waitFor(() =>
      expect(fetchMock.callHistory.called("collection-list")).toBe(true),
    );
    await fetchMock.callHistory.flush(true);
    expect(screen.queryByText(TITLE)).not.toBeInTheDocument();
  });
});
