import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import { setupTestActionEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import type {
  ActionTestResult,
  HttpActionFailureCondition,
} from "metabase-types/api";
import { createMockActionTestResult } from "metabase-types/api/mocks";

import { getEffectiveFailureWhen } from "../../utils";

import { HttpActionTestPanel } from "./HttpActionTestPanel";
import type {
  HttpActionTestParameter,
  HttpActionTestState,
  HttpActionTestTarget,
} from "./types";

const DEAL: HttpActionTestParameter = {
  slug: "deal_id",
  name: "Deal",
  type: "integer",
  required: true,
  min: 1,
  max: 100,
};

const EVERY_PARAMETER_TYPE: HttpActionTestParameter[] = [
  DEAL,
  { slug: "tier", name: "Tier", type: "enum", values: ["gold", "silver"] },
  { slug: "note", name: "Note", type: "string", max_length: 1000 },
  { slug: "code", name: "Code", type: "string", max_length: 255 },
  { slug: "urgent", name: "Urgent", type: "boolean" },
  { slug: "notify", name: "Notify", type: "boolean", default: false },
  { slug: "due", name: "Due", type: "date" },
  { slug: "send_at", name: "Send at", type: "datetime" },
  {
    slug: "source",
    name: "Source",
    type: "string",
    hidden: true,
    default: "metabase",
  },
];

const LIST_PARAMETERS: HttpActionTestParameter[] = [
  { slug: "deal_ids", name: "Deals", type: "list", items: { type: "integer" } },
  {
    slug: "tiers",
    name: "Tiers",
    type: "list",
    items: { type: "enum", values: ["gold", "silver"] },
  },
];

const TARGET: HttpActionTestTarget = { action_id: 1 };

// a big integer and a decimal that JSON.parse would rewrite, so that a body shown as it arrived can be told apart
const RESPONSE_BODY = '{"data":{"n":12345678901234567890,"x":1.50}}';

const RUN = createMockActionTestResult({
  request: {
    method: "POST",
    url: "https://crm.acme.com/deals/5",
    headers: { Authorization: "Bearer ***" },
    body: '{"source":"metabase"}',
  },
  response: {
    status: 201,
    headers: { "x-request-id": "abc" },
    body: RESPONSE_BODY,
    truncated: false,
  },
  result: { request_id: "r_1" },
});

type SetupOpts = {
  parameters?: HttpActionTestParameter[];
  failureWhen?: readonly HttpActionFailureCondition[];
  run?: Parameters<typeof setupTestActionEndpoint>[0];
};

function setup({
  parameters = [DEAL],
  failureWhen = [],
  run = RUN,
}: SetupOpts = {}) {
  setupTestActionEndpoint(run);
  renderWithProviders(
    <TestPanel parameters={parameters} failureWhen={failureWhen} />,
  );
}

/** The panel with its state kept as the page keeps it. */
function TestPanel(
  props: Required<Pick<SetupOpts, "parameters" | "failureWhen">>,
) {
  const [state, setState] = useState<HttpActionTestState>({ values: {} });
  return (
    <HttpActionTestPanel
      {...props}
      target={TARGET}
      isCaching={false}
      state={state}
      onStateChange={setState}
    />
  );
}

function getForm() {
  return screen.getByRole("region", { name: "Parameters" });
}

async function send(deal = "5") {
  await userEvent.type(
    within(getForm()).getByRole("textbox", { name: /Deal/ }),
    deal,
  );
  await userEvent.click(screen.getByRole("button", { name: /Send/ }));
}

function getSentParameters(): unknown {
  const body = fetchMock.callHistory.lastCall("action-test")?.options.body;
  return JSON.parse(String(body)).parameters;
}

function getBodyText(region: HTMLElement) {
  return within(region).getByTestId("http-action-test-body").textContent;
}

function setupRun(run: Partial<ActionTestResult>) {
  setup({ run: createMockActionTestResult({ result: undefined, ...run }) });
}

describe("HttpActionTestPanel", () => {
  it("builds its form from the typed parameters, without the hidden ones", async () => {
    setup({ parameters: EVERY_PARAMETER_TYPE });

    const form = getForm();
    const deal = within(form).getByRole("textbox", { name: /Deal/ });
    expect(deal).toBeRequired();
    await userEvent.type(deal, "150");
    await userEvent.tab();
    expect(deal).toHaveValue("100");
    await userEvent.clear(deal);
    await userEvent.type(deal, "0");
    await userEvent.tab();
    expect(deal).toHaveValue("1");

    await userEvent.click(within(form).getByLabelText("Tier"));
    expect(
      await screen.findByRole("option", { name: "gold" }),
    ).toBeInTheDocument();
    expect(screen.getByRole("option", { name: "silver" })).toBeInTheDocument();
    expect(within(form).getByLabelText("Tier")).not.toBeRequired();

    expect(within(form).getByLabelText("Note").tagName).toBe("TEXTAREA");
    expect(within(form).getByLabelText("Code").tagName).toBe("INPUT");
    expect(
      within(form).getByRole("checkbox", { name: "Notify" }),
    ).not.toBeChecked();
    expect(
      within(form).queryByRole("checkbox", { name: "Urgent" }),
    ).not.toBeInTheDocument();
    expect(within(form).getByLabelText("Urgent")).toHaveValue("");
    expect(within(form).getByLabelText("Due")).toHaveAttribute("type", "date");
    expect(within(form).getByLabelText("Send at")).toHaveAttribute(
      "type",
      "datetime-local",
    );
    expect(within(form).queryByLabelText("Source")).not.toBeInTheDocument();
  });

  it("sends a boolean and a date, and leaves out an optional boolean that isn't set", async () => {
    setup({ parameters: EVERY_PARAMETER_TYPE });

    await userEvent.click(
      within(getForm()).getByRole("checkbox", { name: "Notify" }),
    );
    await userEvent.type(within(getForm()).getByLabelText("Due"), "2026-01-31");
    await send();
    await waitFor(() =>
      expect(getSentParameters()).toEqual({
        deal_id: 5,
        notify: true,
        due: "2026-01-31",
      }),
    );

    await userEvent.click(within(getForm()).getByLabelText("Urgent"));
    await userEvent.click(await screen.findByRole("option", { name: "False" }));
    await userEvent.click(screen.getByRole("button", { name: /Send/ }));
    await waitFor(() =>
      expect(getSentParameters()).toEqual({
        deal_id: 5,
        urgent: false,
        notify: true,
        due: "2026-01-31",
      }),
    );
  });

  it("sends a list, and leaves out an empty one", async () => {
    setup({ parameters: LIST_PARAMETERS });

    await userEvent.type(
      within(getForm()).getByLabelText("Deals"),
      "1{enter}2{enter}",
    );
    await userEvent.click(screen.getByRole("button", { name: /Send/ }));
    await waitFor(() =>
      expect(getSentParameters()).toEqual({ deal_ids: [1, 2] }),
    );

    await userEvent.click(within(getForm()).getByLabelText("Tiers"));
    await userEvent.click(await screen.findByRole("option", { name: "gold" }));
    await userEvent.click(screen.getByRole("button", { name: /Send/ }));
    await waitFor(() =>
      expect(getSentParameters()).toEqual({
        deal_ids: [1, 2],
        tiers: ["gold"],
      }),
    );
  });

  it.each([
    { field: /^Deal\b/, text: "-", message: "Enter a number." },
    {
      field: "Deals",
      text: "1{enter}abc{enter}",
      message: "Item 2: Enter a whole number.",
    },
  ])(
    "doesn't send while a number field's or a list item's text isn't a number: $message",
    async ({ field, text, message }) => {
      setup({ parameters: [DEAL, ...LIST_PARAMETERS] });

      await userEvent.type(
        within(getForm()).getByRole("textbox", { name: field }),
        text,
      );

      expect(within(getForm()).getByText(message)).toBeInTheDocument();
      expect(
        screen.getByText("Enter a number in each number field."),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: /Send/ })).toBeDisabled();
    },
  );

  it("shows the request, the raw response and what the app gets", async () => {
    setup();

    await send();

    const request = await screen.findByRole("region", { name: "Request" });
    expect(
      within(request).getByText("POST https://crm.acme.com/deals/5"),
    ).toBeInTheDocument();
    expect(within(request).getByText("Authorization")).toBeInTheDocument();
    expect(within(request).getByText("Bearer ***")).toBeInTheDocument();
    expect(getBodyText(request)).toBe('{"source":"metabase"}');

    const response = screen.getByRole("region", { name: "Raw response" });
    expect(within(response).getByText("201")).toBeInTheDocument();
    expect(within(response).getByText("x-request-id")).toBeInTheDocument();
    expect(within(response).getByText("abc")).toBeInTheDocument();
    expect(getBodyText(response)).toBe(RESPONSE_BODY);
    expect(within(response).queryByText(/1 MB/)).not.toBeInTheDocument();

    const app = screen.getByRole("region", { name: "What the app gets" });
    expect(getBodyText(app)).toBe(
      JSON.stringify({ request_id: "r_1" }, null, 2),
    );
  });

  it("shows the normalized error that the app gets", async () => {
    const error = {
      message: "The deal is closed",
      "error-code": "upstream-rejected",
    };
    setupRun({
      response: {
        status: 422,
        headers: {},
        body: '{"error":{"message":"The deal is closed"}}',
        truncated: false,
      },
      error,
    });

    await send();

    const app = await screen.findByRole("region", {
      name: "What the app gets",
    });
    expect(getBodyText(app)).toBe(JSON.stringify(error, null, 2));
  });

  it.each([
    {
      conditions: [{ path: "ok", equals: false }],
      label: "ok equals false",
    },
    {
      conditions: getEffectiveFailureWhen("graphql", undefined),
      label: "errors has a value",
    },
  ])(
    "names the condition that failed the test: $label",
    async ({ conditions, label }) => {
      setup({
        failureWhen: conditions,
        run: createMockActionTestResult({
          result: undefined,
          error: {
            message: "Rejected",
            "error-code": "upstream-rejected",
            "failure-condition": { index: 0, path: conditions[0].path },
          },
        }),
      });

      await send();

      const app = await screen.findByRole("region", {
        name: "What the app gets",
      });
      expect(
        within(app).getByText(`Failed: condition 1, ${label}`),
      ).toBeInTheDocument();
    },
  );

  it("shows the error a test is refused with, without saying the app gets it", async () => {
    const error = {
      message: "The parameters are invalid: deal_id: This value must be.",
      "error-code": "invalid-parameters",
    };
    setup({ run: { status: 400, body: error } });

    await send();

    const refusal = await screen.findByRole("region", { name: "Error" });
    expect(getBodyText(refusal)).toBe(JSON.stringify(error, null, 2));
    expect(
      within(refusal).getByText("The test endpoint refused the test."),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "What the app gets" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Request" }),
    ).not.toBeInTheDocument();
  });

  it("shows a raw body that isn't JSON as text, and says when it was cut", async () => {
    setupRun({
      response: {
        status: 502,
        headers: {},
        body: "<html>Bad gateway",
        truncated: true,
      },
      error: {
        message: "The CRM is unavailable.",
        "error-code": "upstream-unavailable",
      },
    });

    await send();

    const response = await screen.findByRole("region", {
      name: "Raw response",
    });
    expect(getBodyText(response)).toBe("<html>Bad gateway");
    expect(
      within(response).getByText(
        "The response is over 1 MB, so only its first 1 MB shows.",
      ),
    ).toBeInTheDocument();
  });
});
