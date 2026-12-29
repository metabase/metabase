import userEvent from "@testing-library/user-event";

import { setupDatabaseEndpoints } from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { getIcon, renderWithProviders, screen } from "__support__/ui";
import type { State } from "metabase/redux/store";
import { createMockDatabase, createMockUser } from "metabase-types/api/mocks";

import {
  DestinationDatabasesList,
  type DestinationDatabasesListProps,
} from "./DestinationDatabasesList";

interface SetupOpts {
  mockDbCount: number;
  props?: Partial<DestinationDatabasesListProps>;
  mockState?: State;
  isAdmin?: boolean;
}

function setup({ mockDbCount, props, isAdmin = true }: SetupOpts) {
  const mockDbs = new Array(mockDbCount)
    .fill(null)
    .map((_, i) => createMockDatabase({ id: i + 2 }));
  mockDbs.forEach((db) => setupDatabaseEndpoints(db));

  renderWithProviders(
    <DestinationDatabasesList
      primaryDatabaseId={1}
      destinationDatabases={mockDbs}
      {...props}
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );
}

describe("DestinationDatabasesList", () => {
  it("should render empty state when no databases found", async () => {
    setup({ mockDbCount: 0 });
    expect(
      await screen.findByText("No destination databases added yet"),
    ).toBeInTheDocument();
  });

  it("should not limit by default", async () => {
    setup({ mockDbCount: 6 });

    expect(
      await screen.findAllByTestId("destination-db-list-item"),
    ).toHaveLength(6);
    expect(screen.queryByText(/View all/)).not.toBeInTheDocument();
  });

  it("should limit results by preview count", async () => {
    setup({ mockDbCount: 6, props: { previewCount: 5 } });

    expect(
      await screen.findAllByTestId("destination-db-list-item"),
    ).toHaveLength(5);
    expect(await screen.findByText("View all 6")).toBeInTheDocument();
  });

  it("should show edit and remove action for admins", async () => {
    setup({ mockDbCount: 1 });

    expect(
      await screen.findAllByTestId("destination-db-list-item"),
    ).toHaveLength(1);
    await userEvent.click(getIcon("ellipsis"));
    expect(await screen.findByText("Edit")).toBeInTheDocument();
    expect(await screen.findByText("Remove")).toBeInTheDocument();
  });

  it("should only show edit action for non-admins", async () => {
    setup({ mockDbCount: 1, isAdmin: false });

    expect(
      await screen.findAllByTestId("destination-db-list-item"),
    ).toHaveLength(1);
    await userEvent.click(getIcon("ellipsis"));
    expect(await screen.findByText("Edit")).toBeInTheDocument();
    expect(screen.queryByText("Remove")).not.toBeInTheDocument();
  });
});
