import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type { CollectionAuthorityLevel } from "metabase-types/api";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { SidebarCollectionLink } from "./SidebarCollectionLink";

type SetupOpts = {
  name?: string;
  authorityLevel?: CollectionAuthorityLevel;
  isRemoteSyncMarkOfficial?: boolean;
  isSelected?: boolean;
};

function setup({
  name = "Reports",
  authorityLevel = null,
  isRemoteSyncMarkOfficial = false,
  isSelected = false,
}: SetupOpts = {}) {
  const settings = mockSettings({
    "token-features": createMockTokenFeatures({ official_collections: true }),
    "git-sync-enabled": true,
    "git-sync-mark-official": isRemoteSyncMarkOfficial,
  });
  setupEnterpriseOnlyPlugin("official_collections");
  const onToggleExpand = jest.fn<void, []>();
  renderWithProviders(
    <SidebarCollectionLink
      collection={{ id: 1, name, authority_level: authorityLevel }}
      depth={0}
      hasChildren
      isExpanded={false}
      isSelected={isSelected}
      onSelect={jest.fn<void, []>()}
      onToggleExpand={onToggleExpand}
    />,
    { withDND: true, storeInitialState: createMockState({ settings }) },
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
    setup({ name });

    await userEvent.hover(screen.getByText(name));

    expect(await screen.findByRole("tooltip")).toHaveTextContent(name);
  });

  it("shows no tooltip for a short collection name on hover", async () => {
    const name = "Fourth collection";
    setup({ name });

    await userEvent.hover(screen.getByText(name));

    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
  });

  it("shows the full name of a long collection when its link has focus (#85912)", async () => {
    const name = "A collection with a name long enough to be truncated";

    renderWithProviders(
      <SidebarCollectionLink
        collection={{ id: 1, name }}
        depth={0}
        hasChildren
        isExpanded={false}
        isSelected={false}
        onSelect={jest.fn<void, []>()}
        onToggleExpand={jest.fn<void, []>()}
      />,
      { withDND: true },
    );

    await userEvent.tab(); // the expand toggle
    await userEvent.tab();

    expect(screen.getByRole("link", { name: new RegExp(name) })).toHaveFocus();
    expect(await screen.findByRole("tooltip")).toHaveTextContent(name);
  });

  it("shows official icon while synced content is not official", () => {
    setup({ authorityLevel: "official", isRemoteSyncMarkOfficial: false });
    expect(
      screen.getByLabelText("official_collection icon"),
    ).toBeInTheDocument();
  });

  it("shows folder icon while synced content is official", () => {
    setup({ authorityLevel: "official", isRemoteSyncMarkOfficial: true });
    expect(screen.getByLabelText("folder icon")).toBeInTheDocument();
    expect(
      screen.queryByLabelText("official_collection icon"),
    ).not.toBeInTheDocument();
  });
});
