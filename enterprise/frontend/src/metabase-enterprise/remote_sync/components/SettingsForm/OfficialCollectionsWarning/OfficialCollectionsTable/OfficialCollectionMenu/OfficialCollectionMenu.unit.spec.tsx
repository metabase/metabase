import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupUpdateCollectionEndpoint,
  setupUpdateCollectionEndpointWithError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { RemoteSyncType } from "metabase-types/api";
import { createMockCollection } from "metabase-types/api/mocks";

import type { OfficialCollectionsTableRow } from "../types";

import { OfficialCollectionMenu } from "./OfficialCollectionMenu";

const COLLECTION = createMockCollection({
  id: 1,
  name: "Sales",
  authority_level: "official",
});

type SetupOpts = {
  isOfficial?: boolean;
  isRemoteSyncEnabled?: boolean;
  remoteSyncType?: RemoteSyncType;
  hasUpdateError?: boolean;
};

function setup({
  isOfficial = true,
  isRemoteSyncEnabled = false,
  remoteSyncType = "read-write",
  hasUpdateError = false,
}: SetupOpts = {}) {
  const row: OfficialCollectionsTableRow = {
    id: COLLECTION.id,
    name: COLLECTION.name,
    isOfficial,
    children: [],
  };

  if (hasUpdateError) {
    setupUpdateCollectionEndpointWithError(COLLECTION.id);
  } else {
    setupUpdateCollectionEndpoint(COLLECTION);
  }

  renderWithProviders(<OfficialCollectionMenu row={row} />, {
    storeInitialState: createMockState({
      settings: mockSettings({
        "remote-sync-enabled": isRemoteSyncEnabled,
        "remote-sync-type": remoteSyncType,
      }),
    }),
    withUndos: true,
  });
}

async function openMenu() {
  await userEvent.click(screen.getByRole("button", { name: "Sales options" }));
}

function getUpdateRequestBodies(): unknown[] {
  return fetchMock.callHistory
    .calls(`update-collection-${COLLECTION.id}`)
    .map((call) => JSON.parse(String(call.options.body)));
}

describe("OfficialCollectionMenu", () => {
  it("links to collection in new tab", async () => {
    setup();
    await openMenu();

    const openItem = screen.getByRole("menuitem", { name: /Open/ });
    expect(openItem).toHaveAttribute("href", "/collection/1-sales");
    expect(openItem).toHaveAttribute("target", "_blank");
  });

  it("removes Official badge", async () => {
    setup();
    await openMenu();
    await userEvent.click(
      screen.getByRole("menuitem", { name: /Remove Official badge/ }),
    );

    await waitFor(() =>
      expect(getUpdateRequestBodies()).toEqual([{ authority_level: null }]),
    );
  });

  it("shows error when removing Official badge fails", async () => {
    setup({ hasUpdateError: true });
    await openMenu();
    await userEvent.click(
      screen.getByRole("menuitem", { name: /Remove Official badge/ }),
    );

    expect(
      await screen.findByText("Failed to remove the Official badge from Sales"),
    ).toBeInTheDocument();
  });

  it("does not offer to remove Official badge for collection that isn't official", async () => {
    setup({ isOfficial: false });
    await openMenu();

    expect(screen.getByRole("menuitem", { name: /Open/ })).toBeInTheDocument();
    expect(
      screen.queryByRole("menuitem", { name: /Remove Official badge/ }),
    ).not.toBeInTheDocument();
  });

  it("allows removing Official badge while remote sync is off", async () => {
    setup({ isRemoteSyncEnabled: false, remoteSyncType: "read-only" });
    await openMenu();

    expect(
      screen.getByRole("menuitem", { name: /Remove Official badge/ }),
    ).toBeEnabled();
  });

  it("allows removing Official badge with git-backed version control", async () => {
    setup({ isRemoteSyncEnabled: true, remoteSyncType: "read-write" });
    await openMenu();

    expect(
      screen.getByRole("menuitem", { name: /Remove Official badge/ }),
    ).toBeEnabled();
  });

  it("disables removing Official badge while publishing from Git", async () => {
    setup({ isRemoteSyncEnabled: true, remoteSyncType: "read-only" });
    await openMenu();
    const removeItem = screen.getByRole("menuitem", {
      name: /Remove Official badge/,
    });

    expect(removeItem).toBeDisabled();
    await userEvent.hover(removeItem);
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Official badges can't be removed while publishing from Git",
    );

    await userEvent.click(removeItem);
    expect(
      screen.getByRole("menuitem", { name: /Remove Official badge/ }),
    ).toBeInTheDocument();
    expect(getUpdateRequestBodies()).toEqual([]);
  });
});
