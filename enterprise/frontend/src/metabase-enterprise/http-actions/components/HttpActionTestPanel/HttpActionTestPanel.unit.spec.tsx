import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { useState } from "react";

import { setupTestActionEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { createMockActionTestResult } from "metabase-types/api/mocks";

import type { HttpActionParameterFields } from "../../utils";

import { HttpActionTestPanel } from "./HttpActionTestPanel";
import type { HttpActionTestState } from "./types";

const DEAL: HttpActionParameterFields = {
  slug: "deal_id",
  name: "Deal",
  type: "integer",
  required: true,
  min: 1,
  max: 100,
};

const EVERY_PARAMETER_TYPE: HttpActionParameterFields[] = [
  DEAL,
  { slug: "tier", name: "Tier", type: "enum", values: ["gold", "silver"] },
  { slug: "urgent", name: "Urgent", type: "boolean" },
  { slug: "notify", name: "Notify", type: "boolean", default: false },
  { slug: "due", name: "Due", type: "date" },
  {
    slug: "source",
    name: "Source",
    type: "string",
    hidden: true,
    default: "metabase",
  },
];

const LIST_PARAMETERS: HttpActionParameterFields[] = [
  { slug: "deal_ids", name: "Deals", type: "list", items: { type: "integer" } },
  {
    slug: "tiers",
    name: "Tiers",
    type: "list",
    items: { type: "enum", values: ["gold", "silver"] },
  },
];

const RUN = createMockActionTestResult();

type SetupOpts = {
  parameters?: HttpActionParameterFields[];
  run?: Parameters<typeof setupTestActionEndpoint>[0];
};

function setup({ parameters = [DEAL], run = RUN }: SetupOpts = {}) {
  setupTestActionEndpoint(run);
  renderWithProviders(<TestPanel parameters={parameters} />);
}

/** The panel with its state kept as the page keeps it. */
function TestPanel(props: Required<Pick<SetupOpts, "parameters">>) {
  const [state, setState] = useState<HttpActionTestState>({ values: {} });
  return (
    <HttpActionTestPanel
      {...props}
      failureWhen={[]}
      isCaching={false}
      actionId={1}
      state={state}
      onStateChange={setState}
    />
  );
}

function getForm() {
  return screen.getByRole("region", { name: "Parameters" });
}

async function send() {
  await userEvent.type(
    within(getForm()).getByRole("textbox", { name: /Deal/ }),
    "5",
  );
  await userEvent.click(screen.getByRole("button", { name: /Send/ }));
}

function getSentParameters(): unknown {
  const body = fetchMock.callHistory.lastCall("action-test")?.options.body;
  return JSON.parse(String(body)).parameters;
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

    expect(
      within(form).getByRole("checkbox", { name: "Notify" }),
    ).not.toBeChecked();
    expect(
      within(form).queryByRole("checkbox", { name: "Urgent" }),
    ).not.toBeInTheDocument();
    expect(within(form).getByLabelText("Urgent")).toHaveValue("");
    expect(within(form).queryByLabelText("Source")).not.toBeInTheDocument();
  });

  it("sends an enum value, a boolean and a date, and leaves out an optional boolean that isn't set", async () => {
    setup({ parameters: EVERY_PARAMETER_TYPE });

    await userEvent.click(within(getForm()).getByLabelText("Tier"));
    await userEvent.click(
      await screen.findByRole("option", { name: "silver" }),
    );
    await userEvent.click(
      within(getForm()).getByRole("checkbox", { name: "Notify" }),
    );
    await userEvent.type(within(getForm()).getByLabelText("Due"), "2026-01-31");
    await send();
    await waitFor(() =>
      expect(getSentParameters()).toEqual({
        deal_id: 5,
        tier: "silver",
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
        tier: "silver",
        urgent: false,
        notify: true,
        due: "2026-01-31",
      }),
    );
  });

  it("sends a list, an item that isn't a number as typed for the server to refuse, and leaves out an empty one", async () => {
    setup({ parameters: LIST_PARAMETERS });

    await userEvent.type(
      within(getForm()).getByLabelText("Deals"),
      "1{enter}2{enter}",
    );
    await userEvent.click(screen.getByRole("button", { name: /Send/ }));
    await waitFor(() =>
      expect(getSentParameters()).toEqual({ deal_ids: [1, 2] }),
    );

    await userEvent.type(within(getForm()).getByLabelText("Deals"), "x{enter}");
    await userEvent.click(screen.getByRole("button", { name: /Send/ }));
    await waitFor(() =>
      expect(getSentParameters()).toEqual({ deal_ids: [1, 2, "x"] }),
    );

    await userEvent.click(within(getForm()).getByLabelText("Tiers"));
    await userEvent.click(await screen.findByRole("option", { name: "gold" }));
    await userEvent.click(screen.getByRole("button", { name: /Send/ }));
    await waitFor(() =>
      expect(getSentParameters()).toEqual({
        deal_ids: [1, 2, "x"],
        tiers: ["gold"],
      }),
    );
  });

  it("doesn't send while a number field's text isn't a number", async () => {
    setup({ parameters: [DEAL] });

    await userEvent.type(
      within(getForm()).getByRole("textbox", { name: /^Deal\b/ }),
      "-",
    );

    expect(within(getForm()).getByText("Enter a number.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /Send/ })).toBeDisabled();
  });

  it("shows the request and response headers and status of a run", async () => {
    setup();

    await send();

    const request = await screen.findByRole("region", { name: "Request" });
    expect(within(request).getByText("Authorization")).toBeInTheDocument();
    expect(within(request).getByText("Bearer ***")).toBeInTheDocument();

    const response = screen.getByRole("region", { name: "Raw response" });
    expect(within(response).getByText("201")).toBeInTheDocument();
    expect(within(response).getByText("x-request-id")).toBeInTheDocument();
    expect(within(response).getByText("abc")).toBeInTheDocument();

    expect(
      screen.getByRole("region", { name: "What the app gets" }),
    ).toBeInTheDocument();
  });

  it("shows a refused test as an error, without the request or what the app gets", async () => {
    const error = {
      message: "The parameters are invalid: deal_id: This value must be.",
      "error-code": "invalid-parameters",
    };
    setup({ run: { status: 400, body: error } });

    await send();

    expect(
      await screen.findByRole("region", { name: "Error" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "What the app gets" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("region", { name: "Request" }),
    ).not.toBeInTheDocument();
  });
});
