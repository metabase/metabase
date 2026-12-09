import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupUpdateCollectionEndpoint,
  setupUpdateCollectionEndpointWithError,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type { Collection, RemoteSyncType } from "metabase-types/api";
import { createMockCollection } from "metabase-types/api/mocks";

import type { OfficialCollectionsTableRow } from "../types";

import { OfficialCollectionMenu } from "./OfficialCollectionMenu";

const COLLECTION = createMockCollection({
  id: 1,
  name: "Sales",
  authority_level: "official",
});

const UPDATE_URL = `path:/api/collection/${COLLECTION.id}`;

type SetupOpts = {
  isOfficial?: boolean;
  isRemoteSyncEnabled?: boolean;
  remoteSyncType?: RemoteSyncType;
  isBranchReadOnly?: boolean;
  updateResponse?: Promise<Collection>;
  updateError?: string;
};

function setup({
  isOfficial = true,
  isRemoteSyncEnabled = false,
  remoteSyncType = "read-write",
  isBranchReadOnly = false,
  updateResponse,
  updateError,
}: SetupOpts = {}) {
  const row: OfficialCollectionsTableRow = {
    id: COLLECTION.id,
    name: COLLECTION.name,
    isOfficial,
    children: [],
  };

  if (updateError != null) {
    setupUpdateCollectionEndpointWithError(COLLECTION.id, {
      error: updateError,
      status: 403,
    });
  } else {
    setupUpdateCollectionEndpoint(COLLECTION, updateResponse, {
      body: { authority_level: null },
    });
  }

  renderWithProviders(<OfficialCollectionMenu row={row} />, {
    storeInitialState: createMockState({
      settings: mockSettings({
        "remote-sync-enabled": isRemoteSyncEnabled,
        "remote-sync-type": remoteSyncType,
        "remote-sync-branch-read-only": isBranchReadOnly,
      }),
    }),
    withUndos: true,
  });
}

async function openMenu() {
  await userEvent.click(screen.getByRole("button", { name: "Sales options" }));
}

function getRemoveItem() {
  return screen.getByRole("menuitem", { name: /Remove Official badge/ });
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
    await userEvent.click(getRemoveItem());

    await waitFor(() =>
      expect(fetchMock.callHistory.called(UPDATE_URL)).toBe(true),
    );
  });

  it("shows loader while removing Official badge", async () => {
    const response = defer<Collection>();
    setup({ updateResponse: response.promise });
    await openMenu();
    await userEvent.click(getRemoveItem());

    expect(
      await within(getRemoveItem()).findByTestId("loading-indicator"),
    ).toBeInTheDocument();
    expect(getRemoveItem()).toBeDisabled();

    response.resolve(COLLECTION);
    await waitFor(() =>
      expect(
        within(getRemoveItem()).queryByTestId("loading-indicator"),
      ).not.toBeInTheDocument(),
    );
    expect(getRemoveItem()).toBeEnabled();
  });

  it("shows server error when removing Official badge fails", async () => {
    setup({ updateError: "You don't have permissions to do that." });
    await openMenu();
    await userEvent.click(getRemoveItem());

    expect(
      await screen.findByText("You don't have permissions to do that."),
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
    setup({
      isRemoteSyncEnabled: false,
      remoteSyncType: "read-only",
      isBranchReadOnly: true,
    });
    await openMenu();

    expect(getRemoveItem()).toBeEnabled();
  });

  it("allows removing Official badge with git-backed version control", async () => {
    setup({ isRemoteSyncEnabled: true, remoteSyncType: "read-write" });
    await openMenu();

    expect(getRemoveItem()).toBeEnabled();
  });

  it("disables removing Official badge while publishing from Git", async () => {
    setup({ isRemoteSyncEnabled: true, remoteSyncType: "read-only" });
    await openMenu();

    expect(getRemoveItem()).toBeDisabled();
    await userEvent.hover(getRemoveItem());
    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Official badges can't be removed while synced content is read-only here",
    );

    await userEvent.click(getRemoveItem());
    expect(getRemoveItem()).toBeInTheDocument();
    expect(fetchMock.callHistory.called(UPDATE_URL)).toBe(false);
  });

  it("disables removing Official badge while main branch is protected", async () => {
    setup({
      isRemoteSyncEnabled: true,
      remoteSyncType: "read-write",
      isBranchReadOnly: true,
    });
    await openMenu();

    expect(getRemoveItem()).toBeDisabled();
  });
});
