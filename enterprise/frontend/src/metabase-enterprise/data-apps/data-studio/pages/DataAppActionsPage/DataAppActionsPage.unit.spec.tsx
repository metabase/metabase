import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCollectionItemsEndpoint,
  setupHttpActionsEndpoints,
  setupHttpServicesEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import {
  createMockCollectionItem,
  createMockDataApp,
  createMockHttpAction,
  createMockHttpService,
  createMockUser,
} from "metabase-types/api/mocks";

import { DataAppActionsPage } from "./DataAppActionsPage";

const DEAL_DESK_APP = createMockDataApp({
  slug: "deal-desk",
  name: "Deal desk",
  resource_collection_id: 12,
});

const ADD_DEAL = createMockCollectionItem({
  id: 21,
  model: "action",
  name: "addDeal",
});

const REQUEST_DISCOUNT = createMockHttpAction({
  id: 7,
  collection_id: DEAL_DESK_APP.resource_collection_id,
  status: {
    status: "needs-setup",
    reasons: ["These secrets aren't set: crm_api_token."],
  },
});

const REQUEST_DISCOUNT_ITEM = createMockCollectionItem({
  id: REQUEST_DISCOUNT.id,
  model: "action",
  name: REQUEST_DISCOUNT.name,
});

const SERVER_ERROR = { status: 500, body: { message: "Server error" } };

type SetupOpts = {
  failingRequest?: "http-actions" | "http-services";
};

function setup({ failingRequest }: SetupOpts = {}) {
  mockGetBoundingClientRect({ width: 1000, height: 1000 });
  // the first route that matches answers
  if (failingRequest === "http-actions") {
    fetchMock.get("path:/api/action", SERVER_ERROR);
  }
  if (failingRequest === "http-services") {
    fetchMock.get("path:/api/ee/http-service", SERVER_ERROR);
  }
  setupHttpActionsEndpoints([REQUEST_DISCOUNT]);
  setupHttpServicesEndpoints([createMockHttpService()]);
  setupCollectionItemsEndpoint({
    collection: { id: DEAL_DESK_APP.resource_collection_id },
    collectionItems: [ADD_DEAL, REQUEST_DISCOUNT_ITEM],
  });
  fetchMock.get(`path:/api/ee/apps/${DEAL_DESK_APP.slug}`, DEAL_DESK_APP);

  return renderWithProviders(
    <>
      <Route
        path="/data-studio/apps/:slug/actions"
        element={<DataAppActionsPage />}
      />
      {/* The pages the rows open. */}
      <Route path="*" element={null} />
    </>,
    {
      withRouter: true,
      initialRoute: `/data-studio/apps/${DEAL_DESK_APP.slug}/actions`,
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
      }),
    },
  );
}

const findRow = (name: string) =>
  screen.findByRole("row", { name: new RegExp(name) });

describe("DataAppActionsPage", () => {
  it("lists the app's table actions and HTTP actions from its collection", async () => {
    const { router } = setup();

    const httpRow = await findRow(REQUEST_DISCOUNT.name);
    expect(await within(httpRow).findByText("CRM")).toBeInTheDocument();
    expect(within(httpRow).getByText("Needs setup")).toBeInTheDocument();
    const tableRow = await findRow(ADD_DEAL.name);
    expect(within(tableRow).getByText("Data action")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Allow HTTP action" }),
    ).not.toBeInTheDocument();

    await userEvent.click(within(httpRow).getByText(REQUEST_DISCOUNT.name));
    expect(router?.location.pathname).toBe(
      "/data-studio/apps/deal-desk/actions/7",
    );
  });

  it("opens a table action's page under the app from its row", async () => {
    const { router } = setup();

    await userEvent.click(
      within(await findRow(ADD_DEAL.name)).getByText(ADD_DEAL.name),
    );
    expect(router?.location.pathname).toBe(
      "/data-studio/apps/deal-desk/actions/21",
    );
  });

  it("still lists every row when the services can't be read", async () => {
    setup({ failingRequest: "http-services" });

    expect(await findRow(REQUEST_DISCOUNT.name)).toBeInTheDocument();
    expect(await findRow(ADD_DEAL.name)).toBeInTheDocument();
  });

  it("lists every row, and says the HTTP actions' details are missing, when the HTTP actions can't be read", async () => {
    setup({ failingRequest: "http-actions" });

    expect(await findRow(REQUEST_DISCOUNT.name)).toBeInTheDocument();
    expect(await findRow(ADD_DEAL.name)).toBeInTheDocument();
    expect(
      await screen.findByText(
        "The HTTP actions couldn't be loaded, so their services and statuses aren't shown.",
      ),
    ).toBeInTheDocument();
  });
});
