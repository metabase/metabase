import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupActionsEndpoints,
  setupCollectionsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import type { DataActionListItem } from "metabase-types/api";
import {
  createMockCollection,
  createMockHttpAction,
  createMockQueryAction,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { ArchivedActionListPage } from "./ArchivedActionListPage";

type SetupOpts = {
  actions: DataActionListItem[];
  isAdmin?: boolean;
  hasDataAppsFeature?: boolean;
};

const ARCHIVED_HTTP_ACTION = createMockHttpAction({
  id: 21,
  name: "requestDiscount",
  collection_id: null,
  archived: true,
  can_write: false,
});

function getRow(name: string): HTMLElement {
  return screen.getByRole("row", { name: new RegExp(name) });
}

function setup({
  actions,
  isAdmin = false,
  hasDataAppsFeature = false,
}: SetupOpts) {
  setupActionsEndpoints(actions);
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({
      "data-apps": hasDataAppsFeature,
    }),
  });
  if (hasDataAppsFeature) {
    setupEnterpriseOnlyPlugin("data-apps");
  }
  setupCollectionsEndpoints({
    collections: [
      createMockCollection({
        id: "root",
        name: "Root",
        namespace: "data-actions",
      }),
    ],
  });

  renderWithProviders(<Route path="/" element={<ArchivedActionListPage />} />, {
    withRouter: true,
    storeInitialState: createMockState({
      currentUser: createMockUser({ is_superuser: isAdmin }),
      settings,
    }),
  });
}

describe("ArchivedActionListPage", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  afterEach(() => {
    reinitialize();
  });

  it("lists an archived HTTP action, linking to its page, with no Unarchive", async () => {
    setup({
      actions: [ARCHIVED_HTTP_ACTION],
      isAdmin: true,
      hasDataAppsFeature: true,
    });

    expect(await screen.findByText("requestDiscount")).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: /requestDiscount/ }),
    ).toHaveAttribute("href", "/data-studio/actions/21");
    expect(
      within(getRow("requestDiscount")).queryByRole("button", {
        name: "Unarchive action",
      }),
    ).not.toBeInTheDocument();
  });

  it("shows an archived HTTP action without the feature as a locked row, with no link and no Unarchive", async () => {
    const { http_action: _definition, ...lockedAction } = ARCHIVED_HTTP_ACTION;
    setup({ actions: [lockedAction], isAdmin: true });

    expect(await screen.findByText("requestDiscount")).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: /requestDiscount/ }),
    ).not.toBeInTheDocument();
    const row = getRow("requestDiscount");
    expect(
      within(row).queryByRole("button", { name: "Unarchive action" }),
    ).not.toBeInTheDocument();
  });

  it("offers unarchiving an archived action the user can write", async () => {
    setup({
      actions: [
        createMockQueryAction({
          id: 1,
          name: "Refund order",
          collection_id: null,
          archived: true,
          can_write: true,
        }),
      ],
    });

    expect(await screen.findByText("Refund order")).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "Unarchive action" }),
    ).toBeInTheDocument();
  });

  it("doesn't offer unarchiving an archived action the user can't write", async () => {
    setup({
      actions: [
        createMockQueryAction({
          id: 1,
          name: "Refund order",
          collection_id: null,
          archived: true,
          can_write: false,
        }),
      ],
    });

    expect(await screen.findByText("Refund order")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Unarchive action" }),
    ).not.toBeInTheDocument();
  });
});
