import userEvent from "@testing-library/user-event";

import {
  setupDatabaseListEndpoint,
  setupEnginesEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { Route } from "metabase/router";
import {
  createMockCollectionItem,
  createMockDatabase,
  createMockEngines,
  createMockUser,
} from "metabase-types/api/mocks";

import { GettingStartedSection } from "./GettingStartedSection";

const EXAMPLES_COLLECTION = createMockCollectionItem({
  id: 5,
  name: "Examples",
  model: "collection",
  is_sample: true,
});

type SetupOpts = {
  hasChildren?: boolean;
  canAddData?: boolean;
};

const setup = async ({
  hasChildren = true,
  canAddData = true,
}: SetupOpts = {}) => {
  const mockDbs = [createMockDatabase({ id: 1 })];
  setupDatabaseListEndpoint(mockDbs);
  setupEnginesEndpoint(createMockEngines());

  renderWithProviders(
    <Route
      path="/"
      element={
        <GettingStartedSection
          rootCollections={hasChildren ? [EXAMPLES_COLLECTION] : []}
          canAddData={canAddData}
          navbarSelection={{}}
          treeSelection={{ selectedId: undefined, ancestorIds: [] }}
        />
      }
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
      }),
      withRouter: true,
      withDND: true,
    },
  );

  await waitForRequestsToSettle();
};

describe("GettingStartedSection", () => {
  it("should render the section title", async () => {
    await setup();
    expect(screen.getByText("Getting Started")).toBeInTheDocument();
  });

  it("should render children if it has them", async () => {
    await setup();
    expect(screen.getByText("Getting Started")).toBeInTheDocument();
    expect(screen.getByText(EXAMPLES_COLLECTION.name)).toBeInTheDocument();
  });

  it("should not render children if there are none", async () => {
    await setup({ hasChildren: false });
    expect(screen.getByText("Getting Started")).toBeInTheDocument();
    expect(
      screen.queryByText(EXAMPLES_COLLECTION.name),
    ).not.toBeInTheDocument();
  });

  it("should render the onboarding link", async () => {
    await setup();
    expect(screen.getByText("How to use Metabase")).toBeInTheDocument();
  });

  it("should render the 'Add data' button", async () => {
    await setup();
    expect(screen.getByLabelText("Add your data")).toBeInTheDocument();
  });

  it("should not render 'Add data' button when user cannot add data", async () => {
    await setup({ canAddData: false });
    expect(screen.queryByLabelText("Add your data")).not.toBeInTheDocument();
  });

  it("should trigger the modal on 'Add data' click", async () => {
    await setup();
    await userEvent.click(screen.getByText("Add your data"));
    expect(
      await screen.findByRole("dialog", { name: "Add data" }),
    ).toBeInTheDocument();
  });
});
