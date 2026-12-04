import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { screen, waitFor } from "__support__/ui";
import { executeAction } from "embedding-sdk-bundle/lib/execute-action";
import { getLoginStatus } from "embedding-sdk-bundle/store/selectors";
import { renderWithSDKProviders } from "embedding-sdk-bundle/test/__support__/ui";
import { createMockSdkConfig } from "embedding-sdk-bundle/test/mocks/config";
import { setupSdkState } from "embedding-sdk-bundle/test/server-mocks/sdk-init";
import type { SdkActionId } from "embedding-sdk-bundle/types/action";
import { defer } from "metabase/utils/promise";
import { isUuid } from "metabase/utils/uuid";

import { useAction, useDataAppAction } from "./use-action";

const TEST_ACTION_ID = 42;
const EXECUTE_PATH = `path:/api/action/${TEST_ACTION_ID}/execute`;

// The data app schema's entry for an HTTP action, as the schema generator writes it.
const EVERY_TYPE = {
  type: "http-action",
  entityId: "httpAction00000000012",
  name: "everyType",
  parameters: {
    title: {
      type: "string",
      jsType: "string",
    },
    deal_id: {
      type: "integer",
      jsType: "number",
      required: true,
    },
    discount_pct: {
      type: "number",
      jsType: "number",
    },
    urgent: {
      type: "boolean",
      jsType: "boolean",
    },
    due_on: {
      type: "date",
      jsType: "string",
    },
    due_at: {
      type: "datetime",
      jsType: "string",
    },
    priority: {
      type: "enum",
      jsType: "string",
      required: true,
      values: ["low", "normal", "high"],
    },
  },
  result: {
    request_id: {
      type: "string",
      jsType: "string",
    },
    count: {
      type: "integer",
      jsType: "number",
    },
    ratio: {
      type: "number",
      jsType: "number",
    },
    approved: {
      type: "boolean",
      jsType: "boolean",
    },
    payload: {
      type: "json",
      jsType: "unknown",
    },
    status: {
      type: "enum",
      jsType: "string",
      values: ["approved", "pending"],
    },
  },
} as const;

const HTTP_EXECUTE_PATH = `path:/api/action/${EVERY_TYPE.entityId}/execute`;
const CALLER_REQUEST_ID = "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed";

type ExecuteResponse = { status: number; body: Record<string, unknown> };

const SUCCESS: ExecuteResponse = {
  status: 200,
  body: { request_id: "r-1", approved: true },
};

const UPSTREAM_REJECTED: ExecuteResponse = {
  status: 400,
  body: {
    message: "Discount too large",
    "error-code": "upstream-rejected",
    "upstream-status": 422,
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
      await waitFor(() => expect(getRequestIds()).toHaveLength(2));
      expect(screen.getByTestId("status")).toHaveTextContent("executing");

      firstResponse.resolve(UPSTREAM_REJECTED);
      await waitFor(() =>
        expect(screen.getByTestId("error")).toHaveTextContent(
          "upstream-rejected",
        ),
      );

      await userEvent.click(screen.getByText("deal 1"));
      await waitFor(() =>
        expect(screen.getByTestId("result")).toHaveTextContent('"r-1"'),
      );

      const [requestId, ...retryIds] = getRequestIds();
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
        expect(screen.getByTestId("result")).toHaveTextContent('"r-1"'),
      );
      await userEvent.click(screen.getByText("deal 1"));
      await waitFor(() => expect(getRequestIds()).toHaveLength(2));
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
      await waitFor(() => expect(getRequestIds()).toHaveLength(4));
      await userEvent.click(screen.getByText("deal 1"));
      await waitFor(() => expect(getRequestIds()).toHaveLength(5));

      const requestIds = getRequestIds();
      expect(requestIds.every(isUuid)).toBe(true);
      expect(new Set(requestIds).size).toBe(5);
    });

    it("sends the request id the caller passes", async () => {
      setupHttpAction({ responses: [SUCCESS] });

      await userEvent.click(screen.getByText("deal 1 with own id"));

      await waitFor(() => expect(getRequestIds()).toEqual([CALLER_REQUEST_ID]));
    });

    it("passes errorCode and upstreamStatus", async () => {
      setupHttpAction({ responses: [UPSTREAM_REJECTED] });

      await userEvent.click(screen.getByText("deal 1"));

      await waitFor(() =>
        expect(screen.getByTestId("error")).toHaveTextContent(
          JSON.stringify({
            message: "Discount too large",
            errorCode: "upstream-rejected",
            upstreamStatus: 422,
          }),
        ),
      );
    });

    it("types execute from the definition", () => {
      // tsc checks this function, and an `@ts-expect-error` fails the check when its line compiles; jest only
      // compiles it.
      function TypeContract() {
        const { execute, result } = useDataAppAction(EVERY_TYPE);

        void execute({ deal_id: 1, priority: "high" });
        void execute(
          {
            title: "Renewal",
            deal_id: 1,
            discount_pct: 12.5,
            urgent: true,
            due_on: "2026-12-02",
            due_at: "2026-12-02T10:00:00Z",
            priority: "low",
          },
          { requestId: CALLER_REQUEST_ID },
        );
        // @ts-expect-error `deal_id` is required
        void execute({ priority: "high" });
        // @ts-expect-error an `integer` parameter is a number
        void execute({ deal_id: "1", priority: "high" });
        // @ts-expect-error an `enum` parameter is one of its values
        void execute({ deal_id: 1, priority: "urgent" });
        // @ts-expect-error a key is a parameter's slug
        void execute({ deal_id: 1, priority: "high", source: "app" });
        // @ts-expect-error a request id is a string
        void execute({ deal_id: 1, priority: "high" }, { requestId: 1 });

        const requestId: string | undefined = result?.request_id;
        const count: number | undefined = result?.count;
        const ratio: number | undefined = result?.ratio;
        const approved: boolean | undefined = result?.approved;
        const status: "approved" | "pending" | undefined = result?.status;
        // @ts-expect-error a `string` field is not a number
        const requestIdAsNumber: number | undefined = result?.request_id;
        // @ts-expect-error a `json` field is unknown
        const payload: string | undefined = result?.payload;
        // @ts-expect-error a field the upstream didn't send is left out
        const presentRatio: number | null = result && result.ratio;
        // @ts-expect-error the result has only the declared fields
        void result?.missing;

        return [
          requestId,
          count,
          ratio,
          approved,
          status,
          requestIdAsNumber,
          payload,
          presentRatio,
        ];
      }

      function SdkTypeContract() {
        // @ts-expect-error only a data app runs an HTTP action
        return useAction(EVERY_TYPE);
      }

      expect([TypeContract, SdkTypeContract]).toHaveLength(2);
    });
  });
});

function getRequestIds() {
  return fetchMock.callHistory
    .calls(HTTP_EXECUTE_PATH)
    .map((call) =>
      new Headers(call.options.headers).get("x-metabase-request-id"),
    );
}

type HttpActionSetupOpts = {
  responses: (ExecuteResponse | Promise<ExecuteResponse>)[];
};

function setupHttpAction({ responses }: HttpActionSetupOpts) {
  const pendingResponses = [...responses];
  fetchMock.post(HTTP_EXECUTE_PATH, () => {
    const response = pendingResponses.shift();
    if (response === undefined) {
      throw new Error("No response left for the HTTP action");
    }
    return response;
  });

  const { state } = setupSdkState();

  renderWithSDKProviders(<HttpActionTestComponent />, {
    metabaseEmbeddingSdkBundleExports: { executeAction, getLoginStatus },
    storeInitialState: state,
    componentProviderProps: {
      authConfig: createMockSdkConfig(),
    },
  });
}

const HttpActionTestComponent = () => {
  const { execute, isExecuting, result, error, reset } =
    useDataAppAction(EVERY_TYPE);

  const submit = async (...args: Parameters<typeof execute>) => {
    try {
      await execute(...args);
    } catch {
      // captured into error state; the test reads from there
    }
  };

  return (
    <div>
      <button onClick={() => submit({ deal_id: 1, priority: "high" })}>
        deal 1
      </button>
      <button onClick={() => submit({ deal_id: 2, priority: "high" })}>
        deal 2
      </button>
      <button
        onClick={() =>
          submit(
            { deal_id: 1, priority: "high" },
            { requestId: CALLER_REQUEST_ID },
          )
        }
      >
        deal 1 with own id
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
  const { execute, isExecuting, result, error, reset } = useAction<{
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
    </div>
  );
};
