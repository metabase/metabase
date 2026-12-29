import userEvent from "@testing-library/user-event";
import fetchMock, { type RouteResponse } from "fetch-mock";

import { findRequests } from "__support__/server-mocks";
import {
  setupAIControlsTenantSettingsEndpoint,
  setupAIControlsTenantToolsEndpoint,
  setupUpdateAIControlsTenantSettingsEndpoint,
} from "__support__/server-mocks/metabot";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { defer, delay } from "metabase/utils/promise";
import type {
  MetabotTenantSettings,
  MetabotToolInfo,
} from "metabase-types/api";
import {
  createMockMetabotTenantSettings,
  createMockTenant,
} from "metabase-types/api/mocks";

import { TenantToolsTable } from "./TenantToolsTable";

const ACME = createMockTenant({ id: 1, name: "Acme", slug: "acme" });

const TOOLS: MetabotToolInfo[] = [
  { name: "create_chart", description: "Create a chart." },
  { name: "run_query", description: "Run a query and read its rows." },
  { name: "search", description: "Search for content." },
];

type SetupOpts = {
  tools?: MetabotToolInfo[] | number;
  tenantSettings?:
    | MetabotTenantSettings[]
    | number
    | Promise<MetabotTenantSettings[]>;
  updateResponse?: RouteResponse;
};

function setup({
  tools = TOOLS,
  tenantSettings = [],
  updateResponse = 500,
}: SetupOpts = {}) {
  setupAIControlsTenantToolsEndpoint(tools);
  setupAIControlsTenantSettingsEndpoint(tenantSettings);
  setupUpdateAIControlsTenantSettingsEndpoint(updateResponse);

  renderWithProviders(<TenantToolsTable tenant={ACME} />, { withUndos: true });
}

/** The settings of Acme. Other settings than the tools are set too, to see that they are not sent. */
const acmeSettings = (disabledTools: string[] | null) =>
  createMockMetabotTenantSettings({
    tenant_id: ACME.id,
    default_model: "eu/large",
    chat_system_prompt: "Be brief",
    disabled_tools: disabledTools,
  });

/** Makes the next save succeed with `disabledTools` as the stored list. */
function setupSave(disabledTools: string[] | null) {
  const saved = acmeSettings(disabledTools);
  setupUpdateAIControlsTenantSettingsEndpoint(saved);
  setupAIControlsTenantSettingsEndpoint([saved]);
}

const getCheckbox = (toolName: string) =>
  screen.getByRole("checkbox", { name: `Allow ${toolName} for Acme` });
const findCheckbox = (toolName: string) =>
  screen.findByRole("checkbox", { name: `Allow ${toolName} for Acme` });

const findSaves = async () =>
  (await findRequests("PUT")).map(({ url, body }) => ({
    tenantId: Number(url.split("/").at(-1)),
    body,
  }));

describe("TenantToolsTable", () => {
  it("shows every tool, and which of them the tenant may use", async () => {
    setup({
      tenantSettings: [
        acmeSettings(["run_query"]),
        createMockMetabotTenantSettings({
          tenant_id: 2,
          disabled_tools: ["search"],
        }),
      ],
    });

    expect(await findCheckbox("run_query")).not.toBeChecked();
    expect(getCheckbox("create_chart")).toBeChecked();
    expect(getCheckbox("search")).toBeChecked();
    expect(
      screen.getAllByRole("columnheader").map(({ textContent }) => textContent),
    ).toEqual(["Tool", "Allowed"]);
    expect(screen.getAllByRole("checkbox")).toHaveLength(TOOLS.length);
  });

  it("allows every tool for a tenant without settings", async () => {
    setup();

    await findCheckbox("search");
    for (const checkbox of screen.getAllByRole("checkbox")) {
      expect(checkbox).toBeChecked();
    }
  });

  it("shows the description of a tool in a tooltip", async () => {
    setup();
    await findCheckbox("search");

    await userEvent.hover(
      screen.getByRole("button", { name: "About run_query" }),
    );

    expect(await screen.findByRole("tooltip")).toHaveTextContent(
      "Run a query and read its rows.",
    );
  });

  it("disables a tool, and sends only the list of tools", async () => {
    setup({ tenantSettings: [acmeSettings(["run_query"])] });
    await findCheckbox("search");
    setupSave(["run_query", "search"]);

    await userEvent.click(getCheckbox("search"));

    await waitFor(() => expect(getCheckbox("search")).toBeEnabled());
    expect(getCheckbox("search")).not.toBeChecked();
    expect(getCheckbox("run_query")).not.toBeChecked();
    expect(getCheckbox("create_chart")).toBeChecked();
    expect(await findSaves()).toEqual([
      { tenantId: ACME.id, body: { disabled_tools: ["run_query", "search"] } },
    ]);
  });

  it("allows a tool again", async () => {
    setup({ tenantSettings: [acmeSettings(["run_query", "search"])] });
    await findCheckbox("search");
    setupSave(["search"]);

    await userEvent.click(getCheckbox("run_query"));

    await waitFor(() => expect(getCheckbox("run_query")).toBeEnabled());
    expect(getCheckbox("run_query")).toBeChecked();
    expect(getCheckbox("search")).not.toBeChecked();
    expect(await findSaves()).toEqual([
      { tenantId: ACME.id, body: { disabled_tools: ["search"] } },
    ]);
  });

  it("keeps the stored name of a tool that no longer exists, without a checkbox for it", async () => {
    setup({ tenantSettings: [acmeSettings(["removed_tool", "search"])] });
    await findCheckbox("search");
    expect(screen.queryByText("removed_tool")).not.toBeInTheDocument();
    setupSave(["removed_tool"]);

    await userEvent.click(getCheckbox("search"));

    await waitFor(() => expect(getCheckbox("search")).toBeEnabled());
    expect(getCheckbox("search")).toBeChecked();
    expect(await findSaves()).toEqual([
      { tenantId: ACME.id, body: { disabled_tools: ["removed_tool"] } },
    ]);
  });

  it("shows the new state and takes no other change while saving", async () => {
    const { promise, resolve } = defer<MetabotTenantSettings>();
    setup({ updateResponse: promise });

    await userEvent.click(await findCheckbox("search"));

    await waitFor(() => expect(getCheckbox("search")).toBeDisabled());
    expect(getCheckbox("search")).not.toBeChecked();
    expect(getCheckbox("run_query")).toBeDisabled();
    expect(getCheckbox("run_query")).toBeChecked();

    const saved = acmeSettings(["search"]);
    setupAIControlsTenantSettingsEndpoint([saved]);
    resolve(saved);

    await waitFor(() => expect(getCheckbox("search")).toBeEnabled());
    expect(getCheckbox("search")).not.toBeChecked();
    expect(getCheckbox("run_query")).toBeEnabled();
  });

  it("shows the server's message and the old state when a save fails", async () => {
    setup({
      tenantSettings: [acmeSettings(["run_query"])],
      updateResponse: { status: 400, body: { message: "Unknown tool" } },
    });

    await userEvent.click(await findCheckbox("search"));

    expect(await screen.findByText("Unknown tool")).toBeInTheDocument();
    expect(getCheckbox("search")).toBeEnabled();
    expect(getCheckbox("search")).toBeChecked();
    expect(getCheckbox("run_query")).not.toBeChecked();
  });

  it("shows no checkbox before the settings have loaded", async () => {
    const { promise, resolve } = defer<MetabotTenantSettings[]>();
    setup({ tenantSettings: promise });

    // the tools are there, and only the settings are missing
    await waitFor(() =>
      expect(
        fetchMock.callHistory.lastCall(
          "path:/api/ee/ai-controls/tenant-settings/tools",
        )?.response,
      ).toBeDefined(),
    );
    await act(() => delay(0));
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();

    resolve([acmeSettings(["run_query"])]);

    expect(await findCheckbox("run_query")).not.toBeChecked();
  });

  it.each([
    { what: "the tools", opts: { tools: 500 } },
    { what: "the settings", opts: { tenantSettings: 500 } },
  ])("shows an error and no checkbox when $what do not load", async (page) => {
    setup(page.opts);

    expect(await screen.findByText("An error occurred")).toBeInTheDocument();
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
  });
});
