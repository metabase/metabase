import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupActionsEndpoints,
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupConvertActionEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  fireEvent,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { Card, WritebackAction } from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockImplicitQueryAction,
  createMockQueryAction,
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
  model: MODEL,
  collection: ROOT_COLLECTION,
});

const IMPLICIT_ACTION = createMockImplicitQueryAction({
  id: 2,
  name: "Update order",
  model_id: MODEL.id,
  model: MODEL,
  collection: ROOT_COLLECTION,
  kind: "row/update",
});

const DATA_ACTION = createMockQueryAction({
  id: 3,
  name: "Data action",
  model_id: null,
  model: null,
});

type SetupOpts = {
  model?: Card;
  queryAction?: WritebackAction;
};

function setup({ model = MODEL, queryAction = QUERY_ACTION }: SetupOpts = {}) {
  setupActionsEndpoints([queryAction, IMPLICIT_ACTION, DATA_ACTION]);
  setupConvertActionEndpoint(QUERY_ACTION);
  setupConvertActionEndpoint(IMPLICIT_ACTION);
  setupCardEndpoints(model);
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

async function findMoveButton(name: string) {
  await userEvent.click(
    await screen.findByRole("row", { name: new RegExp(name) }),
  );
  const sidebar = await screen.findByTestId("model-action-sidebar");
  return within(sidebar).findByRole("button", {
    name: /Convert to a data action/,
  });
}

async function openConvertModal(name: string) {
  await userEvent.click(await findMoveButton(name));
  return screen.findByRole("dialog", {
    name: "Convert this action to a data action?",
  });
}

async function moveAction(name: string) {
  const modal = await openConvertModal(name);
  await userEvent.click(
    within(modal).getByRole("button", { name: /Convert to a data action/ }),
  );
}

async function getConvertBody(actionId: number): Promise<unknown> {
  await waitFor(() => {
    expect(
      fetchMock.callHistory.calls(`action-${actionId}-convert`),
    ).toHaveLength(1);
  });
  const call = fetchMock.callHistory.lastCall(`action-${actionId}-convert`);
  return JSON.parse(String(call?.options.body));
}

describe("MigrateModelActionsPage", () => {
  it("lists the actions of models only", async () => {
    setup();

    expect(
      await screen.findByRole("row", { name: /Refund order/ }),
    ).toBeInTheDocument();
    const row = screen.getByRole("row", { name: /Update order/ });
    expect(row).toHaveTextContent("Orders model");
    expect(row).toHaveTextContent("Our analytics");
    expect(screen.queryByText("Data action")).not.toBeInTheDocument();
  });

  it("converts a query action into the chosen folder", async () => {
    setup();

    await moveAction("Refund order");

    expect(await getConvertBody(QUERY_ACTION.id)).toEqual({
      collection_id: null,
    });
  });

  it("converts an implicit action into the chosen folder", async () => {
    setup();

    await moveAction("Update order");

    expect(await getConvertBody(IMPLICIT_ACTION.id)).toEqual({
      collection_id: null,
    });
  });

  it("disables moving an implicit action whose model has no table", async () => {
    setup({ model: createMockCard({ ...MODEL, table_id: undefined }) });

    const button = await findMoveButton("Update order");
    expect(button).toBeDisabled();
    fireEvent.mouseEnter(button);
    expect(
      await screen.findByRole("tooltip", {
        name: "This action's model isn't based on a table, so the action can't be converted to a data action.",
      }),
    ).toBeInTheDocument();
  });

  it("allows moving a query action whose model has no table", async () => {
    setup({ model: createMockCard({ ...MODEL, table_id: undefined }) });

    expect(await findMoveButton("Refund order")).toBeEnabled();
  });

  it("says that a public action's link keeps working", async () => {
    setup({ queryAction: { ...QUERY_ACTION, public_uuid: "public-uuid" } });

    const modal = await openConvertModal("Refund order");
    expect(
      within(modal).getByText("The action's public link keeps working."),
    ).toBeInTheDocument();
  });

  it("says nothing about a public link for an action without one", async () => {
    setup();

    const modal = await openConvertModal("Refund order");
    expect(
      within(modal).queryByText("The action's public link keeps working."),
    ).not.toBeInTheDocument();
  });

  it("drops a converted action from the list", async () => {
    setup();

    const modal = await openConvertModal("Refund order");
    fetchMock.modifyRoute("actions-list", {
      response: [IMPLICIT_ACTION, DATA_ACTION],
    });
    await userEvent.click(
      within(modal).getByRole("button", { name: /Convert to a data action/ }),
    );

    await waitFor(() => {
      expect(
        screen.queryByRole("row", { name: /Refund order/ }),
      ).not.toBeInTheDocument();
    });
    expect(
      screen.getByRole("row", { name: /Update order/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByTestId("model-action-sidebar"),
    ).not.toBeInTheDocument();
  });
});
