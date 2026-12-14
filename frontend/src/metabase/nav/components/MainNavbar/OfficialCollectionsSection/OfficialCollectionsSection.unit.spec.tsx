import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupUpdateSettingEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { Route } from "metabase/router";
import {
  createMockCollectionItem,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { OfficialCollectionsSection } from "./OfficialCollectionsSection";

type SetupOpts = {
  isExpanded?: boolean;
};

function setup({ isExpanded }: SetupOpts = {}) {
  setupUpdateSettingEndpoint();
  const settings = mockSettings({
    "git-sync-enabled": true,
    "expand-official-collections-in-nav": isExpanded,
    "token-features": createMockTokenFeatures({ remote_sync: true }),
  });
  setupEnterpriseOnlyPlugin("remote_sync");

  renderWithProviders(
    <Route
      path="/"
      element={
        <OfficialCollectionsSection
          rootCollections={[
            createMockCollectionItem({
              id: 10,
              name: "Synced reports",
              model: "collection",
              is_remote_synced: true,
            }),
          ]}
          treeSelection={{ selectedId: undefined, ancestorIds: [] }}
        />
      }
    />,
    {
      storeInitialState: createMockState({ settings }),
      withRouter: true,
      withDND: true,
    },
  );
}

describe("OfficialCollectionsSection", () => {
  it("should be expanded by default and save collapsed state", async () => {
    setup();
    expect(
      screen.getByRole("treeitem", { name: "Synced reports" }),
    ).toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: /Official collections/ }),
    );

    expect(
      screen.queryByRole("treeitem", { name: "Synced reports" }),
    ).not.toBeInTheDocument();
    await waitFor(() =>
      expect(
        fetchMock.callHistory
          .calls("path:/api/setting/expand-official-collections-in-nav")
          .map(({ options }): unknown => JSON.parse(String(options.body))),
      ).toEqual([{ value: false }]),
    );
  });

  it("should restore collapsed state", () => {
    setup({ isExpanded: false });

    expect(
      screen.getByRole("button", { name: /Official collections/ }),
    ).toHaveAttribute("aria-expanded", "false");
    expect(
      screen.queryByRole("treeitem", { name: "Synced reports" }),
    ).not.toBeInTheDocument();
  });
});
