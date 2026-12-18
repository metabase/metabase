import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useRef } from "react";

import { getRouteRequestBodies } from "__support__/server-mocks";
import { screen, waitFor } from "__support__/ui";
import { executeAction } from "embedding-sdk-bundle/lib/execute-action";
import { getLoginStatus } from "embedding-sdk-bundle/store/selectors";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import {
  type ExecuteResponse,
  REQUEST_DISCOUNT,
  getRequestIds,
  respondInOrder,
} from "embedding-sdk-bundle/test/mocks/http-action";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import type { SdkActionId } from "embedding-sdk-bundle/types/action";
import { ensureMetabaseProviderPropsStore } from "embedding-sdk-shared/lib/ensure-metabase-provider-props-store";
import { defer } from "metabase/utils/promise";
import { isUuid } from "metabase/utils/uuid";

import { renderReaders } from "./tests/setup";
import { useAction, useDataAppAction } from "./use-action";

const TEST_ACTION_ID = 42;
const EXECUTE_PATH = `path:/api/action/${TEST_ACTION_ID}/execute`;

const HTTP_EXECUTE_PATH = `path:/api/action/${REQUEST_DISCOUNT.entityId}/execute`;
const CALLER_REQUEST_ID = "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed";

const SUCCESS: ExecuteResponse = {
  status: 200,
  body: { status: "granted" },
};

const UPSTREAM_REJECTED: ExecuteResponse = {
  status: 400,
  body: {
    message: "Discount too large",
    "error-code": "upstream-rejected",
    "upstream-status": 422,
  },
};

const NO_ACCESS: ExecuteResponse = {
  status: 403,
  body: {
    message: "You don't have access to this action.",
    "error-code": "no-access",
  },
};

describe("useAction", () => {
  it("exposes the hook surface in its initial idle state", () => {
    setup();

    expect(screen.getByTestId("status")).toHaveTextContent("idle");
    expect(screen.getByTestId("result")).toHaveTextContent("null");
    expect(screen.getByTestId("error")).toHaveTextContent("null");
  });

  it("populates result on a successful execute", async () => {
    const { onResolved } = setup({ body: { "rows-affected": 7 } });

    await userEvent.click(screen.getByText("execute"));

    await waitFor(() =>
      expect(screen.getByTestId("result")).toHaveTextContent(
        '"rows-affected":7',
      ),
    );
    expect(screen.getByTestId("status")).toHaveTextContent("idle");
    expect(screen.getByTestId("error")).toHaveTextContent("null");
    expect(onResolved).toHaveBeenCalledWith({ "rows-affected": 7 });
    expect(fetchMock.callHistory.calls(EXECUTE_PATH)).toHaveLength(1);
  });

  it("populates error and leaves result null on failure", async () => {
    setup({ status: 403, body: { message: "denied" } });

    await userEvent.click(screen.getByText("execute"));

    await waitFor(() =>
      expect(screen.getByTestId("error")).toHaveTextContent("denied"),
    );
    expect(screen.getByTestId("result")).toHaveTextContent("null");
    expect(screen.getByTestId("status")).toHaveTextContent("idle");
  });

  it("clears result and error when reset is called", async () => {
    setup({ body: { "rows-affected": 7 } });

    await userEvent.click(screen.getByText("execute"));
    await waitFor(() =>
      expect(screen.getByTestId("result")).toHaveTextContent(
        '"rows-affected":7',
      ),
    );

    await userEvent.click(screen.getByText("reset"));

    expect(screen.getByTestId("result")).toHaveTextContent("null");
    expect(screen.getByTestId("error")).toHaveTextContent("null");
  });

  it("resolves to null and skips the request when actionId is null", async () => {
    const { onResolved } = setup({ actionId: null });

    await userEvent.click(screen.getByText("execute"));

    await waitFor(() => expect(onResolved).toHaveBeenCalledWith(null));
    expect(fetchMock.callHistory.calls(EXECUTE_PATH)).toHaveLength(0);
  });

  it("resolves to null when the SDK bundle has not loaded", async () => {
    const { onResolved } = setup({ bundleLoaded: false });

    await userEvent.click(screen.getByText("execute"));

    await waitFor(() => expect(onResolved).toHaveBeenCalledWith(null));
    expect(fetchMock.callHistory.calls(EXECUTE_PATH)).toHaveLength(0);
  });

  it("accepts an entity_id string as actionId and routes the call to /api/action/:eid/execute", async () => {
    const ENTITY_ID = "abc123def456abc123def";
    const eidPath = `path:/api/action/${ENTITY_ID}/execute`;
    fetchMock.post(eidPath, { status: 200, body: { "rows-affected": 1 } });

    const { onResolved } = setup({ actionId: ENTITY_ID });

    await userEvent.click(screen.getByText("execute"));

    await waitFor(() =>
      expect(onResolved).toHaveBeenCalledWith({ "rows-affected": 1 }),
    );
    expect(fetchMock.callHistory.calls(eidPath)).toHaveLength(1);
    expect(fetchMock.callHistory.calls(EXECUTE_PATH)).toHaveLength(0);
  });

  describe("an HTTP action", () => {
    it("reuses the request id for a double click and after a failure with equal params", async () => {
      const firstResponse = defer<ExecuteResponse>();
      setupHttpAction({
        responses: [firstResponse.promise, firstResponse.promise, SUCCESS],
      });

      await userEvent.click(screen.getByText("deal 1"));
      await userEvent.click(screen.getByText("deal 1"));
      await waitFor(() =>
        expect(getRequestIds(HTTP_EXECUTE_PATH)).toHaveLength(2),
      );
      expect(screen.getByTestId("status")).toHaveTextContent("executing");

      firstResponse.resolve(UPSTREAM_REJECTED);
      await waitFor(() =>
        expect(screen.getByTestId("error")).toHaveTextContent(
          "upstream-rejected",
        ),
      );

      await userEvent.click(screen.getByText("deal 1 without a note"));
      await waitFor(() =>
        expect(screen.getByTestId("result")).toHaveTextContent('"granted"'),
      );

      expect(getRouteRequestBodies(HTTP_EXECUTE_PATH)).toEqual([
        { parameters: { deal_id: 1 } },
        { parameters: { deal_id: 1 } },
        { parameters: { deal_id: 1 } },
      ]);
      const [requestId, ...retryIds] = getRequestIds(HTTP_EXECUTE_PATH);
      expect(isUuid(requestId)).toBe(true);
      expect(retryIds).toEqual([requestId, requestId]);
    });

    it("starts a new request id after success, reset() or changed params", async () => {
      setupHttpAction({
        responses: [
          SUCCESS,
          SUCCESS,
          UPSTREAM_REJECTED,
          UPSTREAM_REJECTED,
          SUCCESS,
        ],
      });

      await userEvent.click(screen.getByText("deal 1"));
      await waitFor(() =>
        expect(screen.getByTestId("result")).toHaveTextContent('"granted"'),
      );
      await userEvent.click(screen.getByText("deal 1"));
      await waitFor(() =>
        expect(getRequestIds(HTTP_EXECUTE_PATH)).toHaveLength(2),
      );
      await waitFor(() =>
        expect(screen.getByTestId("status")).toHaveTextContent("idle"),
      );
      await userEvent.click(screen.getByText("deal 2"));
      await waitFor(() =>
        expect(screen.getByTestId("error")).toHaveTextContent(
          "upstream-rejected",
        ),
      );
      await userEvent.click(screen.getByText("reset"));
      await userEvent.click(screen.getByText("deal 2"));
      await waitFor(() =>
        expect(getRequestIds(HTTP_EXECUTE_PATH)).toHaveLength(4),
      );
      await userEvent.click(screen.getByText("deal 1"));
      await waitFor(() =>
        expect(getRequestIds(HTTP_EXECUTE_PATH)).toHaveLength(5),
      );

      const requestIds = getRequestIds(HTTP_EXECUTE_PATH);
      expect(requestIds.every(isUuid)).toBe(true);
      expect(new Set(requestIds).size).toBe(5);
    });

    it("sends the request id the caller passes", async () => {
      setupHttpAction({ responses: [SUCCESS] });

      await userEvent.click(screen.getByText("deal 1 with own id"));

      await waitFor(() =>
        expect(getRequestIds(HTTP_EXECUTE_PATH)).toEqual([CALLER_REQUEST_ID]),
      );
    });

    it("starts a new request id when the app changes the params object it passed before", async () => {
      setupHttpAction({ responses: [UPSTREAM_REJECTED, SUCCESS] });

      await userEvent.click(screen.getByText("deal form"));
      await waitFor(() =>
        expect(screen.getByTestId("error")).toHaveTextContent(
          "upstream-rejected",
        ),
      );

      await userEvent.click(screen.getByText("set deal form to 2"));
      await userEvent.click(screen.getByText("deal form"));
      await waitFor(() =>
        expect(screen.getByTestId("result")).toHaveTextContent('"granted"'),
      );

      expect(getRouteRequestBodies(HTTP_EXECUTE_PATH)).toEqual([
        { parameters: { deal_id: 1 } },
        { parameters: { deal_id: 2 } },
      ]);
      const [requestId, nextRequestId] = getRequestIds(HTTP_EXECUTE_PATH);
      expect(nextRequestId).not.toBe(requestId);
    });
  });
});

describe("useAction canExecute", () => {
  beforeEach(() => {
    ensureMetabaseProviderPropsStore().updateInternalProps({ dataApp: null });
  });

  it("is true for an HTTP action that the bundle lists as runnable", () => {
    setupCanExecute({ runnableActions: [REQUEST_DISCOUNT.entityId] });

    expect(screen.getByTestId("first can execute")).toHaveTextContent("true");
  });

  it("is false for an HTTP action that the bundle doesn't list", () => {
    setupCanExecute({ runnableActions: ["otherAction000000001"] });

    expect(screen.getByTestId("first can execute")).toHaveTextContent("false");
  });

  it("is false for an HTTP action outside a data app", () => {
    setupCanExecute();

    expect(screen.getByTestId("first can execute")).toHaveTextContent("false");
  });

  it("is true for a query or implicit action, which the server checks when it runs", () => {
    setup();

    expect(screen.getByTestId("can execute")).toHaveTextContent("true");
  });

  it("turns false for every hook of the action after a no-access error", async () => {
    setupCanExecute({
      runnableActions: [REQUEST_DISCOUNT.entityId],
      responses: [NO_ACCESS],
    });

    await userEvent.click(screen.getByText("first execute"));

    await waitFor(() =>
      expect(screen.getByTestId("first can execute")).toHaveTextContent(
        "false",
      ),
    );
    expect(screen.getByTestId("second can execute")).toHaveTextContent("false");
  });

  it("stays true after another error", async () => {
    setupCanExecute({
      runnableActions: [REQUEST_DISCOUNT.entityId],
      responses: [UPSTREAM_REJECTED],
    });

    await userEvent.click(screen.getByText("first execute"));

    await waitFor(() =>
      expect(fetchMock.callHistory.calls(HTTP_EXECUTE_PATH)).toHaveLength(1),
    );
    expect(screen.getByTestId("first can execute")).toHaveTextContent("true");
  });
});

describe("useAction on the SDK bundle of Metabase 66", () => {
  beforeEach(() => {
    window.METABASE_EMBEDDING_SDK_BUNDLE_BUILD_INFO = { version: "v1.66.3" };
  });

  afterEach(() => {
    window.METABASE_EMBEDDING_SDK_BUNDLE_BUILD_INFO = undefined;
  });

  it("refuses a definition, naming the version it needs", async () => {
    const { executeAction } = setupDefinition(UPDATE_ORDER);

    await userEvent.click(screen.getByText("execute"));

    await waitFor(() =>
      expect(screen.getByTestId("error")).toHaveTextContent(
        "This app needs Metabase 67 or later. This instance serves v1.66.3.",
      ),
    );
    expect(executeAction).not.toHaveBeenCalled();
  });

  it("runs the table action of an app built for that version", async () => {
    const { executeAction } = setupDefinition(TABLE_UPDATE_ORDER);

    await userEvent.click(screen.getByText("execute"));

    await waitFor(() =>
      expect(screen.getByTestId("result")).toHaveTextContent(
        '"rows-updated":1',
      ),
    );
    expect(executeAction).toHaveBeenCalled();
  });
});

const UPDATE_ORDER = {
  entityId: "updateOrderEntity0001",
  kind: "row/update",
  parameters: { id: { jsType: "number", required: true } },
} as const;

const TABLE_UPDATE_ORDER = {
  entityId: "updateOrderEntity0001",
  kind: "row/update",
  table: {
    type: "table",
    id: 1,
    fields: {
      id: {
        type: "column",
        fieldId: 100,
        tableId: 1,
        name: "ID",
        slug: "id",
        jsType: "number",
      },
    },
  },
} as const;

type UpdateOrder = typeof UPDATE_ORDER | typeof TABLE_UPDATE_ORDER;

function setupDefinition(action: UpdateOrder) {
  const executeAction = jest.fn(() => async () => ({ "rows-updated": 1 }));
  const { state } = setupSdkState();

  renderWithSDKProviders(<DefinitionComponent action={action} />, {
    metabaseEmbeddingSdkBundleExports: { executeAction, getLoginStatus },
    storeInitialState: state,
    componentProviderProps: {
      authConfig: createMockSdkConfig(),
    },
  });

  return { executeAction };
}

const DefinitionComponent = ({ action }: { action: UpdateOrder }) => {
  const { execute, result, error } = useAction(action);

  const onExecute = async () => {
    try {
      await execute({ id: 1 });
    } catch {
      // captured into error state; the test reads from there
    }
  };

  return (
    <div>
      <button onClick={onExecute}>execute</button>
      <div data-testid="result">{result ? JSON.stringify(result) : "null"}</div>
      <div data-testid="error">{error ? (error.data.message ?? "") : ""}</div>
    </div>
  );
};

type CanExecuteSetupOpts = {
  runnableActions?: string[];
  responses?: ExecuteResponse[];
};

function setupCanExecute({
  runnableActions,
  responses = [],
}: CanExecuteSetupOpts = {}) {
  respondInOrder(HTTP_EXECUTE_PATH, responses);

  if (runnableActions !== undefined) {
    ensureMetabaseProviderPropsStore().updateInternalProps({
      dataApp: { name: "sales", runnableActions },
    });
  }

  renderReaders(
    <>
      <CanExecuteTestComponent label="first" />
      <CanExecuteTestComponent label="second" />
    </>,
    { bundleExports: { executeAction, getLoginStatus } },
  );
}

const CanExecuteTestComponent = ({ label }: { label: string }) => {
  const { execute, canExecute } = useDataAppAction(REQUEST_DISCOUNT);

  const submit = async () => {
    try {
      await execute({ deal_id: 1 });
    } catch {
      // the test reads canExecute
    }
  };

  return (
    <div>
      <button onClick={submit}>{`${label} execute`}</button>
      <div data-testid={`${label} can execute`}>{String(canExecute)}</div>
    </div>
  );
};

type HttpActionSetupOpts = {
  responses: (ExecuteResponse | Promise<ExecuteResponse>)[];
};

function setupHttpAction({ responses }: HttpActionSetupOpts) {
  respondInOrder(HTTP_EXECUTE_PATH, responses);
  renderReaders(<HttpActionTestComponent />, {
    bundleExports: { executeAction, getLoginStatus },
  });
}

const HttpActionTestComponent = () => {
  const { execute, isExecuting, result, error, reset } =
    useDataAppAction(REQUEST_DISCOUNT);
  const dealForm = useRef({ deal_id: 1 });

  const submit = async (...args: Parameters<typeof execute>) => {
    try {
      await execute(...args);
    } catch {
      // captured into error state; the test reads from there
    }
  };

  return (
    <div>
      <button onClick={() => submit({ deal_id: 1 })}>deal 1</button>
      <button onClick={() => submit({ deal_id: 2 })}>deal 2</button>
      <button onClick={() => submit({ deal_id: 1, note: undefined })}>
        deal 1 without a note
      </button>
      <button
        onClick={() => submit({ deal_id: 1 }, { requestId: CALLER_REQUEST_ID })}
      >
        deal 1 with own id
      </button>
      <button onClick={() => submit(dealForm.current)}>deal form</button>
      <button
        onClick={() => {
          dealForm.current.deal_id = 2;
        }}
      >
        set deal form to 2
      </button>
      <button onClick={reset}>reset</button>
      <div data-testid="status">{isExecuting ? "executing" : "idle"}</div>
      <div data-testid="result">{result ? JSON.stringify(result) : "null"}</div>
      <div data-testid="error">
        {error ? JSON.stringify(error.data) : "null"}
      </div>
    </div>
  );
};

type SetupProps = {
  actionId?: SdkActionId | null;
  status?: number;
  body?: Record<string, unknown>;
  bundleLoaded?: boolean;
};

function setup({
  actionId = TEST_ACTION_ID,
  status = 200,
  body = { "rows-affected": 7 },
  bundleLoaded = true,
}: SetupProps = {}) {
  fetchMock.post(EXECUTE_PATH, { status, body });

  const onResolved = jest.fn();
  const { state } = setupSdkState();

  renderWithSDKProviders(
    <TestComponent actionId={actionId} onResolved={onResolved} />,
    {
      metabaseEmbeddingSdkBundleExports: bundleLoaded
        ? { executeAction, getLoginStatus }
        : undefined,
      storeInitialState: state,
      componentProviderProps: {
        authConfig: createMockSdkConfig(),
      },
    },
  );

  return { onResolved };
}

const TestComponent = ({
  actionId,
  onResolved,
}: {
  actionId: SdkActionId | null;
  onResolved: (value: unknown) => void;
}) => {
  const { execute, isExecuting, result, error, reset, canExecute } = useAction<{
    amount: number;
  }>(actionId);

  const onExecute = async () => {
    try {
      onResolved(await execute({ amount: 1 }));
    } catch {
      // captured into error state; the test reads from there
    }
  };

  return (
    <div>
      <button onClick={onExecute}>execute</button>
      <button onClick={reset}>reset</button>
      <div data-testid="status">{isExecuting ? "executing" : "idle"}</div>
      <div data-testid="result">{result ? JSON.stringify(result) : "null"}</div>
      <div data-testid="error">
        {error ? (error.data.message ?? "") : "null"}
      </div>
      <div data-testid="can execute">{String(canExecute)}</div>
    </div>
  );
};
