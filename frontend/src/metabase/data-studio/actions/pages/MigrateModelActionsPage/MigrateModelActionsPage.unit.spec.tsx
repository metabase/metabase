import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupActionEndpoints,
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { WritebackAction } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockImplicitQueryAction,
  createMockQueryAction,
  createMockSearchResult,
  createMockUser,
} from "metabase-types/api/mocks";

import { MigrateModelActionsPage } from "./MigrateModelActionsPage";

const ROOT_COLLECTION = createMockCollection({
  id: "root",
  name: "Our analytics",
});

const MODEL = createMockCard({
  id: 101,
  name: "Orders model",
  type: "model",
  table_id: 7,
  collection: ROOT_COLLECTION,
});

const QUERY_ACTION = createMockQueryAction({
  id: 1,
  name: "Refund order",
  model_id: MODEL.id,
});

const IMPLICIT_ACTION = createMockImplicitQueryAction({
  id: 2,
  name: "Update order",
  model_id: MODEL.id,
  kind: "row/update",
});

function createActionSearchResult(
  action: WritebackAction,
  modelId: number | null,
) {
  return createMockSearchResult({
    id: action.id,
    model: "action",
    name: action.name,
    model_id: modelId,
    model_name: modelId != null ? MODEL.name : null,
    collection: ROOT_COLLECTION,
  });
}

function setup() {
  setupSearchEndpoints([
    createActionSearchResult(QUERY_ACTION, MODEL.id),
    createActionSearchResult(IMPLICIT_ACTION, MODEL.id),
    createMockSearchResult({
      id: 3,
      model: "action",
      name: "Data action",
      model_id: null,
    }),
  ]);
  setupActionEndpoints(QUERY_ACTION);
  setupActionEndpoints(IMPLICIT_ACTION);
  setupCardEndpoints(MODEL);
  setupCollectionByIdEndpoint({ collections: [ROOT_COLLECTION] });
  mockGetBoundingClientRect();

  renderWithProviders(
    <Route
      path={Urls.dataStudioMigrateModelActions()}
      element={<MigrateModelActionsPage />}
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
      }),
      withRouter: true,
      initialRoute: Urls.dataStudioMigrateModelActions(),
    },
  );
}

async function moveAction(name: string) {
  await userEvent.click(
    await screen.findByRole("row", { name: new RegExp(name) }),
  );
  const sidebar = await screen.findByTestId("model-action-sidebar");
  await userEvent.click(
    await within(sidebar).findByRole("button", {
      name: /Move to data actions/,
    }),
  );
  const modal = await screen.findByRole("dialog", {
    name: "Move this action to data actions?",
  });
  await userEvent.click(
    within(modal).getByRole("button", { name: /Move to data actions/ }),
  );
}

async function getPutBody(actionId: number): Promise<unknown> {
  await waitFor(() => {
    expect(fetchMock.callHistory.calls(`action-${actionId}-put`)).toHaveLength(
      1,
    );
  });
  const call = fetchMock.callHistory.lastCall(`action-${actionId}-put`);
  return JSON.parse(String(call?.options.body));
}

describe("MigrateModelActionsPage", () => {
  it("lists the actions of models only", async () => {
    setup();

    expect(
      await screen.findByRole("row", { name: /Refund order/ }),
    ).toBeInTheDocument();
    expect(screen.getByRole("row", { name: /Update order/ })).toHaveTextContent(
      "Orders model",
    );
    expect(screen.queryByText("Data action")).not.toBeInTheDocument();
  });

  it("moves a query action out of its model", async () => {
    setup();

    await moveAction("Refund order");

    expect(await getPutBody(QUERY_ACTION.id)).toEqual({
      id: QUERY_ACTION.id,
      model_id: null,
      collection_id: null,
    });
  });

  it("moves an implicit action out of its model onto the model's table", async () => {
    setup();

    await moveAction("Update order");

    expect(await getPutBody(IMPLICIT_ACTION.id)).toEqual({
      id: IMPLICIT_ACTION.id,
      model_id: null,
      collection_id: null,
      table_id: MODEL.table_id,
    });
  });
});
