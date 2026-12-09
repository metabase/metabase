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

const ADD_DEAL = createMockCollectionItem({
  id: 21,
  model: "action",
  name: "addDeal",
});

const REQUEST_DISCOUNT = createMockHttpAction({
  id: 7,
  collection_id: 30,
  status: {
    status: "needs-setup",
    reasons: ["These secrets aren't set: crm_api_token."],
  },
});

const REFUND_ORDER = {
  id: 8,
  entity_id: "refundOrderAction0001",
  name: "refundOrder",
  type: "implicit" as const,
  collection_id: 30,
  archived: false,
};

const DEAL_DESK_APP = createMockDataApp({
  slug: "deal-desk",
  name: "Deal desk",
  resource_collection_id: 12,
  allowed_actions: [
    {
      id: REQUEST_DISCOUNT.id,
      entity_id: REQUEST_DISCOUNT.entity_id,
      name: REQUEST_DISCOUNT.name,
      type: "http_action",
      collection_id: 30,
      archived: false,
    },
    REFUND_ORDER,
    { ...REFUND_ORDER, id: 9, name: "oldRefund", archived: true },
  ],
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
    collectionItems: [ADD_DEAL],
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
  it("lists the app's own actions, opening under the app", async () => {
    const { router } = setup();

    const tableRow = await findRow(ADD_DEAL.name);
    expect(within(tableRow).getByText("Data action")).toBeInTheDocument();
    expect(within(tableRow).queryByText("Shared")).not.toBeInTheDocument();

    await userEvent.click(within(tableRow).getByText(ADD_DEAL.name));
    expect(router?.location.pathname).toBe(
      "/data-studio/apps/deal-desk/actions/21",
    );
  });

  it("lists the live shared actions the app lists, tagged Shared, opening under Data actions", async () => {
    const { router } = setup();

    const httpRow = await findRow(REQUEST_DISCOUNT.name);
    expect(await within(httpRow).findByText("CRM")).toBeInTheDocument();
    expect(within(httpRow).getByText("Needs setup")).toBeInTheDocument();
    expect(within(httpRow).getByText("Shared")).toBeInTheDocument();
    const refundRow = await findRow(REFUND_ORDER.name);
    expect(within(refundRow).getByText("Data action")).toBeInTheDocument();
    expect(within(refundRow).getByText("Shared")).toBeInTheDocument();
    expect(screen.queryByText("oldRefund")).not.toBeInTheDocument();

    await userEvent.click(within(httpRow).getByText(REQUEST_DISCOUNT.name));
    expect(router?.location.pathname).toBe("/data-studio/actions/7");
  });

  it("lists every row when the services can't be read, without naming a missing service", async () => {
    setup({ failingRequest: "http-services" });

    const httpRow = await findRow(REQUEST_DISCOUNT.name);
    expect(
      await within(httpRow).findByText("Unknown service"),
    ).toBeInTheDocument();
    expect(await findRow(ADD_DEAL.name)).toBeInTheDocument();
  });

  it("names each row's type from what the app lists, and says the HTTP actions' details are missing, when the HTTP actions can't be read", async () => {
    setup({ failingRequest: "http-actions" });

    const httpRow = await findRow(REQUEST_DISCOUNT.name);
    expect(
      await within(httpRow).findByText("Unknown service"),
    ).toBeInTheDocument();
    expect(within(httpRow).getByLabelText("network icon")).toBeInTheDocument();
    for (const name of [ADD_DEAL.name, REFUND_ORDER.name]) {
      const row = await findRow(name);
      expect(within(row).getByText("Data action")).toBeInTheDocument();
      expect(within(row).getByLabelText("bolt icon")).toBeInTheDocument();
    }
    expect(
      await screen.findByText(
        "The HTTP actions couldn't be loaded, so their services and statuses aren't shown.",
      ),
    ).toBeInTheDocument();
  });
});
