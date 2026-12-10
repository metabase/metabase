import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  findRequestBodies,
  setupBookmarksEndpoints,
  setupCardEndpoints,
  setupDeleteCardEndpoint,
  setupUpdateCardEndpointWithError,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { useListBookmarksQuery } from "metabase/api";
import type {
  CollectionPickerModalProps,
  CollectionPickerValueItem,
} from "metabase/common/components/Pickers/CollectionPicker";
import { Route } from "metabase/router";
import type { Card } from "metabase-types/api";

import { createMockAnalysisCard } from "../test-utils";

import { ArchivedAnalysisBanner } from "./ArchivedAnalysisBanner";

const DESTINATIONS: CollectionPickerValueItem[] = [
  { id: 11, name: "Growth", model: "collection" },
  { id: "trash", name: "Trash", model: "collection", type: "trash" },
];

jest.mock("metabase/common/components/Pickers/CollectionPicker", () => ({
  CollectionPickerModal: ({ onChange }: CollectionPickerModalProps) => (
    <>
      {DESTINATIONS.map((destination) => (
        <button key={destination.name} onClick={() => onChange(destination)}>
          {destination.name}
        </button>
      ))}
    </>
  ),
}));

const createTrashedCard = (opts: Partial<Card> = {}) =>
  createMockAnalysisCard({
    archived: true,
    can_restore: true,
    can_delete: true,
    ...opts,
  });

const Bookmarks = () => {
  useListBookmarksQuery();
  return null;
};

type SetupOpts = {
  card?: Card;
  hasUpdateError?: boolean;
  hasDeleteError?: boolean;
};

const setup = ({
  card = createTrashedCard(),
  hasUpdateError = false,
  hasDeleteError = false,
}: SetupOpts = {}) => {
  if (hasUpdateError) {
    setupUpdateCardEndpointWithError(card.id);
  }
  setupCardEndpoints(card);
  setupBookmarksEndpoints([]);
  if (hasDeleteError) {
    fetchMock.delete(`path:/api/card/${card.id}`, 500);
  } else {
    setupDeleteCardEndpoint(card.id);
  }

  const { router } = renderWithProviders(
    <Route
      path="/"
      element={
        <>
          <Bookmarks />
          <ArchivedAnalysisBanner card={card} />
        </>
      }
    />,
    { withRouter: true, withUndos: true },
  );

  return { card, router };
};

const getBookmarkFetches = () =>
  fetchMock.callHistory.calls("path:/api/bookmark");

const deletePermanently = async () => {
  await userEvent.click(screen.getByText("Delete permanently"));
  await userEvent.click(
    await screen.findByRole("button", { name: "Delete permanently" }),
  );
};

describe("ArchivedAnalysisBanner", () => {
  it("says the analysis is in the trash, and offers what the user can do", () => {
    setup();

    expect(
      screen.getByText("This analysis is in the trash."),
    ).toBeInTheDocument();
    expect(screen.getByText("Restore")).toBeInTheDocument();
    expect(screen.getByText("Move")).toBeInTheDocument();
    expect(screen.getByText("Delete permanently")).toBeInTheDocument();
  });

  it("offers nothing to a user who can only view the analysis", () => {
    setup({
      card: createTrashedCard({
        can_write: false,
        can_restore: false,
        can_delete: false,
      }),
    });

    expect(
      screen.getByText("This analysis is in the trash."),
    ).toBeInTheDocument();
    expect(screen.queryByText("Restore")).not.toBeInTheDocument();
    expect(screen.queryByText("Move")).not.toBeInTheDocument();
    expect(screen.queryByText("Delete permanently")).not.toBeInTheDocument();
  });

  it("restores the analysis, and reloads the bookmarks", async () => {
    const { card } = setup();
    await waitFor(() => expect(getBookmarkFetches()).toHaveLength(1));

    await userEvent.click(screen.getByText("Restore"));

    await waitFor(async () =>
      expect(
        await findRequestBodies({
          method: "PUT",
          urlSuffix: `/api/card/${card.id}`,
        }),
      ).toEqual([{ archived: false }]),
    );
    await waitFor(() => expect(getBookmarkFetches()).toHaveLength(2));
  });

  it.each([
    {
      name: "to a collection, out of the trash",
      destination: "Growth",
      update: { collection_id: 11, dashboard_id: null, archived: false },
    },
    {
      name: "to the trash, where it stays trashed",
      destination: "Trash",
      update: { collection_id: null, dashboard_id: null, archived: true },
    },
  ])("moves the analysis $name", async ({ destination, update }) => {
    const { card } = setup();

    await userEvent.click(screen.getByText("Move"));
    await userEvent.click(
      await screen.findByRole("button", { name: destination }),
    );

    await waitFor(async () =>
      expect(
        await findRequestBodies({
          method: "PUT",
          urlSuffix: `/api/card/${card.id}`,
        }),
      ).toEqual([update]),
    );
    expect(await screen.findByText("Moved analysis")).toBeInTheDocument();
    await waitFor(() => expect(getBookmarkFetches()).toHaveLength(2));
  });

  it("says so when the analysis can't be restored", async () => {
    setup({ hasUpdateError: true });
    await waitFor(() => expect(getBookmarkFetches()).toHaveLength(1));

    await userEvent.click(screen.getByText("Restore"));

    expect(
      await screen.findByText("Couldn't restore this analysis"),
    ).toBeInTheDocument();
    expect(getBookmarkFetches()).toHaveLength(1);
  });

  it("says so when the analysis can't be moved", async () => {
    setup({ hasUpdateError: true });

    await userEvent.click(screen.getByText("Move"));
    await userEvent.click(
      await screen.findByRole("button", { name: "Growth" }),
    );

    expect(
      await screen.findByText("Couldn't move this analysis"),
    ).toBeInTheDocument();
    expect(screen.queryByText("Moved analysis")).not.toBeInTheDocument();
  });

  it("deletes the analysis for good, and goes to the trash", async () => {
    const { card, router } = setup();

    await deletePermanently();

    await waitFor(() => expect(router?.location.pathname).toBe("/trash"));
    expect(
      fetchMock.callHistory.called(`path:/api/card/${card.id}`, {
        method: "DELETE",
      }),
    ).toBe(true);
    expect(
      screen.getByText("This item has been permanently deleted."),
    ).toBeInTheDocument();
  });

  it("stays and says so when the analysis can't be deleted", async () => {
    const { router } = setup({ hasDeleteError: true });

    await deletePermanently();

    expect(
      await screen.findByText(
        "There was an error permanently deleting this item.",
      ),
    ).toBeInTheDocument();
    expect(router?.location.pathname).toBe("/");
  });
});
