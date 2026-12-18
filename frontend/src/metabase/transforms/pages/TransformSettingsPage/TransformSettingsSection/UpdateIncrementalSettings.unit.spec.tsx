import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryMetadataEndpoint,
  setupFieldEndpoints,
  setupGetTransformEndpoint,
  setupUpdateTransformEndpoint,
} from "__support__/server-mocks";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { useGetTransformQuery } from "metabase/api";
import { type Deferred, defer } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type {
  CardQueryMetadata,
  Transform,
  TransformId,
} from "metabase-types/api";
import {
  createMockCardQueryMetadata,
  createMockTransform,
  createMockTransformTarget,
} from "metabase-types/api/mocks";
import {
  ORDERS,
  createOrdersTable,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { UpdateIncrementalSettings } from "./UpdateIncrementalSettings";

const DEBOUNCE_MS = 300;
const TOAST_MOUNT_DELAY_MS = 1;
const SUCCESS_MESSAGE = "Incremental transformation settings updated";
const ERROR_MESSAGE = "Failed to update incremental transformation settings";

type UpdateResponse =
  | Transform
  | { status: number; body: { message: string } }
  | { throws: Error };

type PendingUpdate = {
  body: Partial<Transform>;
  response: Deferred<UpdateResponse>;
};

const SERVER_ERROR_RESPONSE = {
  status: 500,
  body: { message: "Internal server error" },
};

const pendingUpdates: PendingUpdate[] = [];

function TransformIncrementalSettings({
  transformId,
}: {
  transformId: TransformId;
}) {
  const { data: transform } = useGetTransformQuery(transformId);
  return transform != null ? (
    <UpdateIncrementalSettings transform={transform} />
  ) : null;
}

const QUERY = Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY);

type SetupOpts = {
  transform?: Transform;
  holdQueryMetadata?: boolean;
};

async function setup({
  transform = createMockTransform({ source: { type: "query", query: QUERY } }),
  holdQueryMetadata = false,
}: SetupOpts = {}) {
  let serverTransform = transform;

  const queryMetadata = createMockCardQueryMetadata({
    databases: [createSampleDatabase()],
  });
  const queryMetadataResponse = defer<CardQueryMetadata>();
  if (holdQueryMetadata) {
    setupAdhocQueryMetadataEndpoint(() => queryMetadataResponse.promise);
  } else {
    setupAdhocQueryMetadataEndpoint(queryMetadata);
  }
  createOrdersTable().fields?.forEach((field) => setupFieldEndpoints(field));
  setupGetTransformEndpoint(transform, () => serverTransform);
  setupUpdateTransformEndpoint(transform.id, (call) => {
    const response = defer<UpdateResponse>();
    pendingUpdates.push({
      body: JSON.parse(String(call.options.body)),
      response,
    });
    return response.promise;
  });

  const user = userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
  renderWithProviders(
    <TransformIncrementalSettings transformId={transform.id} />,
    { withUndos: true },
  );

  const incrementalSwitch = await screen.findByRole("switch");
  if (!holdQueryMetadata) {
    await waitFor(() => expect(incrementalSwitch).toBeEnabled());
  }

  const settleNextUpdate = (
    getResponse: (body: Partial<Transform>) => UpdateResponse,
  ) =>
    act(async () => {
      const pendingUpdate = pendingUpdates.shift();
      expect(pendingUpdate).toBeDefined();
      if (pendingUpdate != null) {
        pendingUpdate.response.resolve(getResponse(pendingUpdate.body));
      }
      await jest.advanceTimersByTimeAsync(0);
    });

  return {
    transform,
    user,
    incrementalSwitch,
    releaseQueryMetadata: () =>
      act(async () => {
        queryMetadataResponse.resolve(queryMetadata);
        await jest.advanceTimersByTimeAsync(0);
      }),
    succeedNextUpdate: () =>
      settleNextUpdate((body) => {
        serverTransform = { ...serverTransform, ...body };
        return serverTransform;
      }),
    failNextUpdate: () => settleNextUpdate(() => SERVER_ERROR_RESPONSE),
    dropNextUpdate: () =>
      settleNextUpdate(() => ({ throws: new TypeError("Failed to fetch") })),
  };
}

function advanceTimers(ms: number) {
  return act(() => jest.advanceTimersByTimeAsync(ms));
}

function getUpdateRequestBodies(transformId: TransformId) {
  return fetchMock.callHistory
    .calls(`path:/api/transform/${transformId}`, { method: "PUT" })
    .map((call) => JSON.parse(String(call.options.body)));
}

function getCheckpointFieldInput() {
  return screen.getByRole("combobox", {
    name: "Field to check for new values",
  });
}

async function selectCheckpointField(
  user: ReturnType<typeof userEvent.setup>,
  name: string,
) {
  await user.click(getCheckpointFieldInput());
  await user.click(await screen.findByRole("option", { name }));
}

describe("UpdateIncrementalSettings", () => {
  beforeEach(() => {
    jest.useFakeTimers();
  });

  afterEach(() => {
    pendingUpdates
      .splice(0)
      .forEach(({ response }) => response.resolve(SERVER_ERROR_RESPONSE));
    jest.useRealTimers();
  });

  it("saves incremental settings with the first checkpoint field once the debounce delay elapses", async () => {
    const { transform, user, incrementalSwitch, succeedNextUpdate } =
      await setup();

    await user.click(incrementalSwitch);
    await advanceTimers(DEBOUNCE_MS - 1);
    expect(getUpdateRequestBodies(transform.id)).toHaveLength(0);

    await advanceTimers(1);
    expect(getUpdateRequestBodies(transform.id)).toEqual([
      expect.objectContaining({
        source: expect.objectContaining({
          "source-incremental-strategy": expect.objectContaining({
            type: "checkpoint",
            "checkpoint-filter-field-id": ORDERS.CREATED_AT,
          }),
        }),
        target: expect.objectContaining({
          type: "table-incremental",
          "target-incremental-strategy": { type: "append" },
        }),
      }),
    ]);

    await succeedNextUpdate();

    expect(await screen.findByText(SUCCESS_MESSAGE)).toBeInTheDocument();
    expect(incrementalSwitch).toBeChecked();
    expect(getCheckpointFieldInput()).toHaveValue("Created At");
  });

  it("shows the error toast and rolls back the switch together when the update fails", async () => {
    const { user, incrementalSwitch, failNextUpdate } = await setup();

    await user.click(incrementalSwitch);
    await advanceTimers(DEBOUNCE_MS);
    expect(incrementalSwitch).toBeChecked();
    expect(screen.queryByText(ERROR_MESSAGE)).not.toBeInTheDocument();

    await failNextUpdate();
    expect(incrementalSwitch).not.toBeChecked();

    await advanceTimers(TOAST_MOUNT_DELAY_MS);
    expect(screen.getByText(ERROR_MESSAGE)).toBeInTheDocument();
  });

  it("shows the error toast and rolls back the switch together when the network fails", async () => {
    const { user, incrementalSwitch, dropNextUpdate } = await setup();

    await user.click(incrementalSwitch);
    await advanceTimers(DEBOUNCE_MS);
    expect(incrementalSwitch).toBeChecked();
    expect(screen.queryByText(ERROR_MESSAGE)).not.toBeInTheDocument();

    await dropNextUpdate();
    expect(incrementalSwitch).not.toBeChecked();

    await advanceTimers(TOAST_MOUNT_DELAY_MS);
    expect(screen.getByText(ERROR_MESSAGE)).toBeInTheDocument();
  });

  it("does not save a checkpoint field picked while a failing update is in flight", async () => {
    const { transform, user, incrementalSwitch, failNextUpdate } =
      await setup();

    await user.click(incrementalSwitch);
    await advanceTimers(DEBOUNCE_MS);
    await selectCheckpointField(user, "Total");
    await advanceTimers(DEBOUNCE_MS);

    await failNextUpdate();
    await advanceTimers(DEBOUNCE_MS);

    expect(getUpdateRequestBodies(transform.id)).toHaveLength(1);
    expect(screen.getByText(ERROR_MESSAGE)).toBeInTheDocument();
    expect(incrementalSwitch).not.toBeChecked();
  });

  it("saves only the latest checkpoint field picked while an update is in flight", async () => {
    const { transform, user, incrementalSwitch, succeedNextUpdate } =
      await setup();

    await user.click(incrementalSwitch);
    await advanceTimers(DEBOUNCE_MS);
    await selectCheckpointField(user, "Total");
    await advanceTimers(DEBOUNCE_MS);
    await selectCheckpointField(user, "Tax");
    await advanceTimers(DEBOUNCE_MS);
    expect(getUpdateRequestBodies(transform.id)).toHaveLength(1);

    await succeedNextUpdate();
    expect(getUpdateRequestBodies(transform.id)).toHaveLength(2);
    expect(getUpdateRequestBodies(transform.id)[1]).toEqual(
      expect.objectContaining({
        source: expect.objectContaining({
          "source-incremental-strategy": expect.objectContaining({
            "checkpoint-filter-field-id": ORDERS.TAX,
          }),
        }),
      }),
    );

    await succeedNextUpdate();

    expect(getCheckpointFieldInput()).toHaveValue("Tax");
    expect(incrementalSwitch).toBeChecked();
  });

  it("enables the incremental switch only once the checkpoint options have loaded", async () => {
    const {
      transform,
      user,
      incrementalSwitch,
      releaseQueryMetadata,
      succeedNextUpdate,
    } = await setup({ holdQueryMetadata: true });

    expect(incrementalSwitch).toBeDisabled();
    expect(incrementalSwitch).not.toBeChecked();

    await releaseQueryMetadata();
    await waitFor(() => expect(incrementalSwitch).toBeEnabled());
    expect(screen.getByRole("switch", { name: /Only process new data/ })).toBe(
      incrementalSwitch,
    );

    await user.click(incrementalSwitch);
    await advanceTimers(DEBOUNCE_MS);
    expect(getUpdateRequestBodies(transform.id)).toEqual([
      expect.objectContaining({
        source: expect.objectContaining({
          "source-incremental-strategy": expect.objectContaining({
            type: "checkpoint",
          }),
        }),
        target: expect.objectContaining({ type: "table-incremental" }),
      }),
    ]);
    await succeedNextUpdate();
    expect(await screen.findByText(SUCCESS_MESSAGE)).toBeInTheDocument();
  });

  it("shows the incremental settings saved on the server with the field picker options (GDGT-1774)", async () => {
    const { transform, user, incrementalSwitch } = await setup({
      transform: createMockTransform({
        source: {
          type: "query",
          query: QUERY,
          "source-incremental-strategy": {
            type: "checkpoint",
            "checkpoint-filter-field-id": ORDERS.TAX,
          },
        },
        target: createMockTransformTarget({ type: "table-incremental" }),
      }),
    });

    expect(incrementalSwitch).toBeChecked();

    await user.click(getCheckpointFieldInput());
    const listbox = await screen.findByRole("listbox");
    expect(
      within(listbox).getByRole("option", { name: "Created At" }),
    ).toBeInTheDocument();
    expect(
      within(listbox).getByRole("option", { name: "Total" }),
    ).toBeInTheDocument();
    expect(
      within(listbox).getByRole("option", { name: "Tax" }),
    ).toBeInTheDocument();

    // the saved field is kept, not replaced by the first option
    await waitFor(() => expect(getCheckpointFieldInput()).toHaveValue("Tax"));
    await advanceTimers(DEBOUNCE_MS);
    expect(getCheckpointFieldInput()).toHaveValue("Tax");
    expect(getUpdateRequestBodies(transform.id)).toHaveLength(0);
  });

  it.each([
    { canRun: true, showsReset: true },
    { canRun: false, showsReset: false },
  ])(
    "shows checkpoint reset by can_run when user cannot change transform (can_run: $canRun)",
    async ({ canRun, showsReset }) => {
      const transform = createMockTransform({
        source: {
          type: "query",
          query: QUERY,
          "source-incremental-strategy": {
            type: "checkpoint",
            "checkpoint-filter-field-id": ORDERS.TAX,
          },
        },
        target: createMockTransformTarget({ type: "table-incremental" }),
        last_checkpoint_value: "10",
        can_write: false,
        can_run: canRun,
      });
      setupAdhocQueryMetadataEndpoint(
        createMockCardQueryMetadata({ databases: [createSampleDatabase()] }),
      );
      createOrdersTable().fields?.forEach((field) =>
        setupFieldEndpoints(field),
      );
      renderWithProviders(
        <UpdateIncrementalSettings transform={transform} readOnly />,
      );

      await waitFor(() => expect(getCheckpointFieldInput()).toHaveValue("Tax"));
      expect(
        screen.queryAllByRole("button", { name: /Reprocess all data/ }),
      ).toHaveLength(showsReset ? 1 : 0);
    },
  );
});
