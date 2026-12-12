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
import { defer } from "metabase/utils/promise";
import { isUuid } from "metabase/utils/uuid";

import { renderReaders } from "./tests/setup";
import { useAction, useDataAppAction } from "./use-action";

const TEST_ACTION_ID = 42;
const EXECUTE_PATH = `path:/api/action/${TEST_ACTION_ID}/execute`;

const HTTP_EXECUTE_PATH = `path:/api/action/${REQUEST_DISCOUNT.entity_id}/execute`;
const CALLER_REQUEST_ID = "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed";

const SUCCESS: ExecuteResponse = {
  status: 200,
  body: { status: "granted" },
};

const TOO_MANY_REQUESTS: ExecuteResponse = {
  status: 429,
  body: {
    message: "Too many attempts",
    "error-code": "too-many-requests",
    "retry-after": 540,
  },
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

      await userEvent.click(screen.getByText("deal 1"));
      await waitFor(() =>
        expect(screen.getByTestId("result")).toHaveTextContent('"granted"'),
      );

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

    it("passes the seconds of Retry-After as retryAfter", async () => {
      setupHttpAction({ responses: [TOO_MANY_REQUESTS] });

      await userEvent.click(screen.getByText("deal 1"));

      await waitFor(() =>
        expect(screen.getByTestId("retry-after")).toHaveTextContent("540"),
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

    it("reuses the request id for a retry whose params only add a key without a value", async () => {
      setupHttpAction({ responses: [UPSTREAM_REJECTED, SUCCESS] });

      await userEvent.click(screen.getByText("deal 1"));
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
      ]);
      const [requestId, retryId] = getRequestIds(HTTP_EXECUTE_PATH);
      expect(retryId).toBe(requestId);
    });
  });
});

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
      <div data-testid="retry-after">{error?.retryAfter ?? "none"}</div>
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
