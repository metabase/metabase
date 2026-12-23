import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type { Collection, Settings } from "metabase-types/api";
import {
  createMockCollection,
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { SidebarCollectionLink } from "./SidebarCollectionLink";

type SetupOpts = {
  collection?: Collection;
  settings?: Settings;
  isSelected?: boolean;
};

function setup({
  collection = createMockCollection({ name: "Reports" }),
  settings = createMockSettings({
    "token-features": createMockTokenFeatures({ official_collections: true }),
    "git-sync-enabled": true,
    "git-sync-mark-official": false,
  }),
  isSelected = false,
}: SetupOpts = {}) {
  const settingsState = mockSettings(settings);
  setupEnterpriseOnlyPlugin("official_collections");
  const onToggleExpand = jest.fn<void, []>();
  renderWithProviders(
    <SidebarCollectionLink
      collection={collection}
      depth={0}
      hasChildren
      isExpanded={false}
      isSelected={isSelected}
      onSelect={jest.fn<void, []>()}
      onToggleExpand={onToggleExpand}
    />,
    {
      withDND: true,
      withRouter: true,
      storeInitialState: createMockState({ settings: settingsState }),
    },
  );

  return { onToggleExpand };
}

describe("SidebarCollectionLink", () => {
  it.each([{ isSelected: false }, { isSelected: true }])(
    "toggles collection once with chevron when isSelected is $isSelected",
    async ({ isSelected }) => {
      const { onToggleExpand } = setup({ isSelected });

      await userEvent.click(screen.getByRole("button", { name: "Expand" }));

      expect(onToggleExpand).toHaveBeenCalledTimes(1);
    },
  );

  it("shows the full name of a long collection on hover", async () => {
    const name = "Fifth collection with a very long name";
    setup({ collection: createMockCollection({ name }) });

    await userEvent.hover(screen.getByText(name));

    expect(await screen.findByRole("tooltip")).toHaveTextContent(name);
  });

  it("shows no tooltip for a short collection name on hover", async () => {
    const name = "Fourth collection";
    setup({ collection: createMockCollection({ name }) });

    await userEvent.hover(screen.getByText(name));

    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });

  it("shows the full name of a long collection when its link has focus (#85912)", async () => {
    const name = "A collection with a name long enough to be truncated";

    setup({ collection: createMockCollection({ name }) });

    await userEvent.tab(); // the expand toggle
    await userEvent.tab();

    expect(screen.getByRole("link", { name: new RegExp(name) })).toHaveFocus();
    expect(await screen.findByRole("tooltip")).toHaveTextContent(name);
  });

  it("shows official icon while synced content is not official", () => {
    setup({
      collection: createMockCollection({
        name: "Reports",
        authority_level: "official",
      }),
    });
    expect(
      screen.getByLabelText("official_collection icon"),
    ).toBeInTheDocument();
  });

  it("shows folder icon while synced content is official", () => {
    setup({
      collection: createMockCollection({
        name: "Reports",
        authority_level: "official",
      }),
      settings: createMockSettings({
        "token-features": createMockTokenFeatures({
          official_collections: true,
        }),
        "git-sync-enabled": true,
        "git-sync-mark-official": true,
      }),
    });
    expect(screen.getByLabelText("folder icon")).toBeInTheDocument();
    expect(
      screen.queryByLabelText("official_collection icon"),
    ).not.toBeInTheDocument();
  });
});
