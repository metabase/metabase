import fetchMock, { type RouteResponse } from "fetch-mock";

import {
  setupGenerateCustomExpressionEndpoint,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, renderHookWithProviders, waitFor } from "__support__/ui";
import { FIXED_METABOT_ENTITY_IDS } from "metabase/metabot/constants";
import type {
  FormulaGenerationRequest,
  FormulaGenerationResult,
} from "metabase/querying/notebook/components/FormulaGeneratorProvider";
import { createMockUserMetabotPermissions } from "metabase-types/api/mocks";

import { useNotebookFormulaGenerator } from "./use-notebook-formula-generator";

const GENERATE_ROUTE = "path:/api/metabot/custom-expression/generate";

const REQUEST: FormulaGenerationRequest = {
  mode: "expression",
  prompt: "add tax to the subtotal",
  columns: [{ name: "[Subtotal]", type: "number" }],
  source: "[Subtotal]",
  database_id: 1,
};

type SetupOpts = {
  hasNlqAccess?: boolean;
  isMiniModelConfigured?: boolean;
  response?: RouteResponse;
};

async function setup({
  hasNlqAccess = true,
  isMiniModelConfigured = true,
  response,
}: SetupOpts = {}) {
  setupUserMetabotPermissionsEndpoint(
    createMockUserMetabotPermissions({
      "metabot-nlq": hasNlqAccess ? "yes" : "no",
    }),
  );
  setupGenerateCustomExpressionEndpoint(response);
  const { result } = renderHookWithProviders(
    () => useNotebookFormulaGenerator(),
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "metabot-enabled?": true,
          "llm-metabot-configured?": true,
          "llm-mini-model-configured?": isMiniModelConfigured,
        }),
      }),
    },
  );
  await waitFor(() => expect(result.current.access).not.toBe("loading"));

  const generate = (signal = new AbortController().signal) =>
    act(() => result.current.generate(REQUEST, signal));

  return { result, generate };
}

function getRequestBody(): unknown {
  const body = fetchMock.callHistory.lastCall(GENERATE_ROUTE)?.options.body;
  return typeof body === "string" ? JSON.parse(body) : undefined;
}

describe("useNotebookFormulaGenerator", () => {
  it("generates a formula and its name with the request and the Metabot id", async () => {
    const { result, generate } = await setup({
      response: { expression: "[Subtotal] + [Tax]", name: "Total" },
    });
    expect(result.current.access).toBe("available");

    const response = await generate();

    expect(response).toEqual({
      status: "generated",
      expression: "[Subtotal] + [Tax]",
      name: "Total",
    });
    expect(getRequestBody()).toEqual({
      ...REQUEST,
      metabot_id: FIXED_METABOT_ENTITY_IDS.DEFAULT,
    });
  });

  it("returns the error message of a failed request", async () => {
    const { generate } = await setup({
      response: {
        status: 403,
        body: { message: "You don't have access to AI features." },
      },
    });

    const response = await generate();

    expect(response).toEqual({
      status: "error",
      message: "You don't have access to AI features.",
    });
  });

  it("cancels a request that the signal aborts while it runs", async () => {
    const { result } = await setup({ response: new Promise(() => {}) });
    const controller = new AbortController();

    let response: Promise<FormulaGenerationResult> | undefined;
    await act(async () => {
      response = result.current.generate(REQUEST, controller.signal);
    });
    await waitFor(() =>
      expect(fetchMock.callHistory.called(GENERATE_ROUTE)).toBe(true),
    );
    await act(async () => controller.abort());

    expect(await response).toEqual({ status: "cancelled" });
  });

  it("cancels an aborted request", async () => {
    const { generate } = await setup({
      response: new Promise(() => {}),
    });
    const controller = new AbortController();
    controller.abort();

    expect(await generate(controller.signal)).toEqual({ status: "cancelled" });
  });

  it.each([
    { hasNlqAccess: false, isMiniModelConfigured: true },
    { hasNlqAccess: true, isMiniModelConfigured: false },
  ])(
    "is unavailable without NLQ access or a mini model ($hasNlqAccess, $isMiniModelConfigured)",
    async (opts) => {
      const { result } = await setup(opts);

      expect(result.current.access).toBe("unavailable");
    },
  );
});
