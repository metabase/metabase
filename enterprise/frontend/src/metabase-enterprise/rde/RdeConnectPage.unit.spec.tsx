import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupRdeSummaryEndpoint,
  setupRdeTicketEndpoint,
  setupStatefulApiKeyEndpoints,
  setupStatefulSettingsEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { Route } from "metabase/router";
import type {
  RdeConnectionSummary,
  RdeConnectionTicket,
} from "metabase-enterprise/api/rde";
import type { ApiKey } from "metabase-types/api";

import { RdeConnectPage } from "./RdeConnectPage";
import * as connection from "./connection";

jest.mock("./connection", () => ({
  ...jest.requireActual<typeof connection>("./connection"),
  launchConnection: jest.fn<void, [string]>(),
}));

const PATH = "/admin/settings/metabase-code";
const SUMMARY: RdeConnectionSummary = {
  site_url: "http://127.0.0.1:3101",
  site_name: "Production (demo)",
  user_email: "admin@prod.test",
  handoff_enabled: true,
  has_licence_token: true,
  llm_provider: { provider: "anthropic", model: "claude-sonnet-4-6" },
  git_sync: {
    enabled: true,
    url: "https://github.com/org/repo.git",
    branch: "main",
    has_token: true,
  },
  databases: [
    { id: 2, name: "deep_wh", engine: "postgres", workspaces: true },
    { id: 3, name: "analytics", engine: "postgres", workspaces: false },
  ],
  api_keys: [],
};

const TICKET: RdeConnectionTicket = {
  ticket: "ticket/value+",
  site_url: "http://127.0.0.1:3101",
  expires_in: 120,
};

interface SetupOpts {
  search?: string;
  summary?: () => RdeConnectionSummary;
}

function setup({ search = "", summary = () => SUMMARY }: SetupOpts = {}) {
  const user = userEvent.setup();
  setupRdeSummaryEndpoint(summary);
  setupRdeTicketEndpoint(TICKET);
  renderWithProviders(<Route path={PATH} element={<RdeConnectPage />} />, {
    withRouter: true,
    initialRoute: `${PATH}${search}`,
  });
  return user;
}

describe("RdeConnectPage", () => {
  beforeEach(() => {
    jest.mocked(connection.launchConnection).mockClear();
  });

  it("shows the assets an admin can share", async () => {
    setup();

    expect(await screen.findByText("Production (demo)")).toBeInTheDocument();
    expect(screen.getByText("http://127.0.0.1:3101")).toBeInTheDocument();
    expect(
      screen.getByText("Signed in as admin@prod.test"),
    ).toBeInTheDocument();
    expect(screen.getByText("Included")).toBeInTheDocument();
    expect(
      screen.getByText("Included (anthropic/claude-sonnet-4-6)"),
    ).toBeInTheDocument();
    expect(
      screen.getByText("Git sync: https://github.com/org/repo.git (main)"),
    ).toBeInTheDocument();
    expect(screen.getByText("2 databases")).toBeInTheDocument();
    expect(screen.getByText("deep_wh")).toBeInTheDocument();
    expect(screen.getByText("Workspace")).toBeInTheDocument();
    expect(screen.getByText("Direct connection")).toBeInTheDocument();
  });

  it("starts a desktop connection directly from Settings", async () => {
    const user = setup();

    await user.click(
      await screen.findByRole("button", { name: "Connect Metabase Code" }),
    );

    expect(
      await screen.findByRole("link", { name: "Open Metabase Code again" }),
    ).toHaveAttribute(
      "href",
      "rde://connect?url=http%3A%2F%2F127.0.0.1%3A3101&ticket=ticket%2Fvalue%2B",
    );
  });

  it.each([
    "https://external.example/callback",
    "http://localhost.external.example/callback",
    "http://localhost@external.example/callback",
    "https://localhost:1234/callback",
    "//localhost:1234/callback",
  ])("rejects callback %s", async (callback) => {
    const user = setup({ search: `?callback=${encodeURIComponent(callback)}` });

    expect(await screen.findByRole("alert")).toHaveTextContent(
      "invalid callback URL",
    );
    const connect = screen.getByRole("button", {
      name: "Connect Metabase Code",
    });
    expect(connect).toBeDisabled();
    await user.click(connect);
    expect(fetchMock.callHistory.called("path:/api/ee/rde/ticket")).toBe(false);
    expect(connection.launchConnection).not.toHaveBeenCalled();
  });

  it("launches a freshly minted desktop link and makes it available to copy", async () => {
    const user = setup({
      search: "?state=state%2Fvalue%2B&callback=rde%3A%2F%2Fconnect",
    });
    const expected =
      "rde://connect?url=http%3A%2F%2F127.0.0.1%3A3101&ticket=ticket%2Fvalue%2B&state=state%2Fvalue%2B";

    expect(
      await screen.findByText(
        "Metabase Code is requesting a connection to this instance.",
      ),
    ).toBeInTheDocument();
    await user.click(
      screen.getByRole("button", { name: "Connect Metabase Code" }),
    );

    expect(
      await screen.findByRole("heading", { name: "Launched Metabase Code" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Open Metabase Code again" }),
    ).toHaveAttribute("href", expected);
    expect(connection.launchConnection).toHaveBeenCalledTimes(1);
    expect(connection.launchConnection).toHaveBeenCalledWith(expected);
    expect(fetchMock.callHistory.calls("path:/api/ee/rde/ticket")).toHaveLength(
      1,
    );

    await user.click(
      screen.getByRole("button", { name: "Copy connection link" }),
    );
    await screen.findByRole("button", { name: "Copied" });
    expect(await navigator.clipboard.readText()).toBe(expected);
  });

  it.each(["localhost", "127.0.0.1"])(
    "returns a ticket to %s",
    async (hostname) => {
      const callback = `http://${hostname}:4321/ready?keep=1&ticket=stale`;
      const user = setup({
        search: `?connect=1&state=abc&callback=${encodeURIComponent(callback)}`,
      });

      await user.click(
        await screen.findByRole("button", { name: "Connect Metabase Code" }),
      );

      await waitFor(() => {
        expect(connection.launchConnection).toHaveBeenCalledWith(
          `http://${hostname}:4321/ready?keep=1&ticket=ticket%2Fvalue%2B&url=http%3A%2F%2F127.0.0.1%3A3101&state=abc`,
        );
      });
    },
  );

  it("enables connecting after the handoff setting is turned on", async () => {
    const settings = setupStatefulSettingsEndpoints({
      "metabase-code-handoff-enabled": false,
    });
    const user = setup({
      summary: () => ({
        ...SUMMARY,
        handoff_enabled: settings["metabase-code-handoff-enabled"] === true,
      }),
    });

    const connect = await screen.findByRole("button", {
      name: "Connect Metabase Code",
    });
    expect(connect).toBeDisabled();
    await user.click(
      screen.getByRole("switch", { name: "Enable Metabase Code handoff" }),
    );

    await waitFor(() => expect(connect).toBeEnabled());
    expect(settings["metabase-code-handoff-enabled"]).toBe(true);
  });

  it("revokes a key and refreshes the list", async () => {
    const name = "Metabase Code (abc)";
    const apiKey: ApiKey = {
      id: 42,
      name,
      group: { id: 1, name: "Administrators" },
      creator_id: 1,
      masked_key: "mb_1234****",
      created_at: "2026-12-07T15:00:00Z",
      updated_at: "2026-12-07T15:00:00Z",
      updated_by: { id: 1, common_name: "Admin" },
    };
    const keys = setupStatefulApiKeyEndpoints({
      apiKeys: [apiKey],
      groups: [],
    });
    const user = setup({
      summary: () => ({ ...SUMMARY, api_keys: keys.apiKeys }),
    });

    expect(await screen.findByText(name)).toBeInTheDocument();
    expect(screen.getByText(apiKey.masked_key)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Revoke" }));

    expect(
      await screen.findByText("No Metabase Code API keys yet."),
    ).toBeInTheDocument();
    expect(screen.queryByText(name)).not.toBeInTheDocument();
  });
});
