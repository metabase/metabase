import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  LIST_OAUTH_GRANTS_ROUTE,
  setupListOAuthGrantsEndpoint,
  setupListOAuthGrantsForbiddenEndpoint,
  setupRevokeOAuthGrantEndpoint,
  setupRevokeOAuthGrantErrorEndpoint,
  setupRevokeOAuthGrantNetworkErrorEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { Api } from "metabase/api";
import { listTag } from "metabase/api/tags";
import { defer } from "metabase/utils/promise";
import type { OAuthGrant, RevokeOAuthGrantResponse } from "metabase-types/api";
import {
  createMockOAuthGrant,
  createMockRevokeOAuthGrantResponse,
} from "metabase-types/api/mocks";

import { ConnectedAppsPage } from "./ConnectedAppsPage";

const CLI = createMockOAuthGrant();

const MCP_CLIENT = createMockOAuthGrant({
  client_id: "mcp-client",
  client_name: "Heron Assistant",
  redirects_to: { local_app: false, web_hosts: ["heron.example"] },
  scopes: [
    {
      scope: "agent:content:read",
      description: "Read your content",
      full_access: false,
    },
    {
      scope: "agent:sql:run",
      description: "Run SQL queries",
      full_access: false,
    },
  ],
});

type SetupOpts = {
  grants?: OAuthGrant[];
};

function setup({ grants = [CLI, MCP_CLIENT] }: SetupOpts = {}) {
  setupListOAuthGrantsEndpoint(grants);
  return renderWithProviders(<ConnectedAppsPage />, { withUndos: true });
}

async function getCard(name: string) {
  const cards = await screen.findAllByTestId("connected-app");
  const card = cards.find((element) => within(element).queryByText(name));
  if (!card) {
    throw new Error(`No card for ${name}`);
  }
  return card;
}

async function confirmRevoke(name: string) {
  await userEvent.click(
    await screen.findByRole("button", { name: `Revoke access for ${name}` }),
  );
  const modal = await screen.findByTestId("confirm-modal");
  await userEvent.click(within(modal).getByRole("button", { name: "Revoke" }));
}

describe("ConnectedAppsPage", () => {
  it("shows each connected app with where it redirects and what it may do", async () => {
    setup();

    const cli = await getCard("Heron CLI");
    expect(within(cli).getByText("Redirects to")).toBeInTheDocument();
    expect(within(cli).getByText("An app on your device")).toBeInTheDocument();
    expect(within(cli).getByText("Access")).toBeInTheDocument();
    expect(
      within(cli).getByText("Full access as your user account"),
    ).toBeInTheDocument();
    expect(
      within(cli).getByRole("img", { name: "warning icon" }),
    ).toBeInTheDocument();
    expect(within(cli).getByText(/Connected/)).toBeInTheDocument();

    const mcp = await getCard("Heron Assistant");
    expect(within(mcp).getByText("heron.example")).toBeInTheDocument();
    expect(within(mcp).getByText("Read your content")).not.toBeVisible();
    await userEvent.click(
      within(mcp).getByRole("button", {
        name: "2 permissions for Heron Assistant",
      }),
    );
    await waitFor(() => {
      expect(within(mcp).getByText("Read your content")).toBeVisible();
    });
    expect(within(mcp).getByText("Run SQL queries")).toBeVisible();
  });

  it("shows a single permission behind a count, like several", async () => {
    setup({
      grants: [
        createMockOAuthGrant({
          client_name: "Heron Reader",
          scopes: [MCP_CLIENT.scopes[0]],
        }),
      ],
    });

    const card = await getCard("Heron Reader");
    expect(within(card).getByText("Read your content")).not.toBeVisible();
    await userEvent.click(
      within(card).getByRole("button", {
        name: "1 permission for Heron Reader",
      }),
    );
    await waitFor(() => {
      expect(within(card).getByText("Read your content")).toBeVisible();
    });
  });

  it("shows the day an app connected in the viewer's timezone, whatever offset the server wrote", async () => {
    // One instant near midnight UTC, written in the two zones furthest apart, which fall on different days
    const connectedAt = new Date("2026-05-01T23:30:00Z");
    setup({
      grants: [
        createMockOAuthGrant({
          client_id: "east",
          client_name: "East",
          connected_at: "2026-05-02T13:30:00+14:00",
        }),
        createMockOAuthGrant({
          client_id: "west",
          client_name: "West",
          connected_at: "2026-05-01T11:30:00-12:00",
        }),
      ],
    });

    const viewersDay = connectedAt.toLocaleDateString("en-US", {
      dateStyle: "long",
    });
    for (const name of ["East", "West"]) {
      expect(
        within(await getCard(name)).getByText(/Connected/),
      ).toHaveTextContent(`Connected ${viewersDay}`);
    }
  });

  it("shows a placeholder for an app that registered no name", async () => {
    setup({ grants: [createMockOAuthGrant({ client_name: null })] });

    expect(await screen.findByText("Unnamed app")).toBeInTheDocument();
    await userEvent.click(
      screen.getByRole("button", { name: "Revoke access for Unnamed app" }),
    );
    expect(
      await screen.findByText("Revoke access for Unnamed app?"),
    ).toBeInTheDocument();
  });

  it("names the app on each revoke button", async () => {
    setup();

    expect(
      await screen.findByRole("button", {
        name: "Revoke access for Heron CLI",
      }),
    ).toHaveTextContent("Revoke access");
    expect(
      screen.getByRole("button", { name: "Revoke access for Heron Assistant" }),
    ).toBeInTheDocument();
  });

  it("explains how apps get here when none is connected", async () => {
    setup({ grants: [] });

    expect(await screen.findByText("No connected apps")).toBeInTheDocument();
    expect(
      screen.getByText(/from a command line tool or an AI assistant/),
    ).toBeInTheDocument();
  });

  it("explains where to manage apps when the session may not, instead of an error", async () => {
    setupListOAuthGrantsForbiddenEndpoint();
    renderWithProviders(<ConnectedAppsPage />);

    expect(
      await screen.findByText("Connected apps aren't available here"),
    ).toBeInTheDocument();
    expect(screen.getByText(/not inside another app/)).toBeInTheDocument();
    expect(screen.queryByText(/error/i)).not.toBeInTheDocument();
  });

  it("revokes an app's access once confirmed and removes its card", async () => {
    setup();
    setupRevokeOAuthGrantEndpoint(
      CLI.client_id,
      createMockRevokeOAuthGrantResponse(),
    );

    await userEvent.click(
      await screen.findByRole("button", {
        name: "Revoke access for Heron CLI",
      }),
    );
    const modal = await screen.findByTestId("confirm-modal");
    expect(
      within(modal).getByText("Revoke access for Heron CLI?"),
    ).toBeInTheDocument();
    expect(
      within(modal).getByText("An app on your device"),
    ).toBeInTheDocument();
    expect(within(modal).getByText("Connected")).toBeInTheDocument();
    expect(within(modal).getByText("May 1, 2026")).toBeInTheDocument();
    expect(
      within(modal).getByText(
        "Heron CLI will lose access to your account. It will need your approval to connect again.",
      ),
    ).toBeInTheDocument();
    expect(
      fetchMock.callHistory.called(`path:/api/oauth/grants/${CLI.client_id}`),
    ).toBe(false);

    fetchMock.modifyRoute(LIST_OAUTH_GRANTS_ROUTE, { response: [MCP_CLIENT] });
    await userEvent.click(
      within(modal).getByRole("button", { name: "Revoke" }),
    );

    expect(
      await screen.findByText("Revoked access for Heron CLI"),
    ).toBeInTheDocument();
    await waitFor(() => {
      expect(screen.queryByText("Heron CLI")).not.toBeInTheDocument();
    });
    expect(screen.getByText("Heron Assistant")).toBeInTheDocument();
  });

  it("shows which app is being revoked and disables every revoke button while it runs", async () => {
    setup();
    const response = defer<RevokeOAuthGrantResponse>();
    setupRevokeOAuthGrantEndpoint(CLI.client_id, response.promise);

    await confirmRevoke("Heron CLI");

    const revoking = await screen.findByRole("button", {
      name: "Revoke access for Heron CLI",
    });
    await waitFor(() => {
      expect(revoking).toHaveAttribute("data-loading", "true");
    });
    expect(revoking).toBeDisabled();
    const other = screen.getByRole("button", {
      name: "Revoke access for Heron Assistant",
    });
    expect(other).toBeDisabled();
    expect(other).not.toHaveAttribute("data-loading");

    response.resolve(createMockRevokeOAuthGrantResponse());

    expect(
      await screen.findByText("Revoked access for Heron CLI"),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "Revoke access for Heron Assistant" }),
    ).toBeEnabled();
    expect(
      fetchMock.callHistory.calls(`path:/api/oauth/grants/${CLI.client_id}`),
    ).toHaveLength(1);
  });

  it("reports a failed revoke", async () => {
    setup();
    setupRevokeOAuthGrantErrorEndpoint(CLI.client_id, "Something broke");

    await confirmRevoke("Heron CLI");

    expect(await screen.findByText("Something broke")).toBeInTheDocument();
    expect(screen.getByText("Heron CLI")).toBeInTheDocument();
  });

  it("names the app when a revoke fails without reaching the server", async () => {
    setup();
    setupRevokeOAuthGrantNetworkErrorEndpoint(CLI.client_id);

    await confirmRevoke("Heron CLI");

    expect(
      await screen.findByText("Could not revoke access for Heron CLI."),
    ).toBeInTheDocument();
    expect(screen.queryByText("Failed to fetch")).not.toBeInTheDocument();
  });

  describe("focus", () => {
    const getRevokeButton = (name: string) =>
      screen.findByRole("button", { name: `Revoke access for ${name}` });

    it("returns to the revoke button when the dialog is dismissed", async () => {
      setup();
      const button = await getRevokeButton("Heron CLI");

      await userEvent.click(button);
      await screen.findByTestId("confirm-modal");
      await userEvent.keyboard("{Escape}");

      await waitFor(() => expect(button).toHaveFocus());
    });

    it("moves to the next app's revoke button once a revoked app is gone", async () => {
      setup();
      setupRevokeOAuthGrantEndpoint(
        CLI.client_id,
        createMockRevokeOAuthGrantResponse(),
      );
      await screen.findAllByTestId("connected-app");
      fetchMock.modifyRoute(LIST_OAUTH_GRANTS_ROUTE, {
        response: [MCP_CLIENT],
      });

      await confirmRevoke("Heron CLI");

      await waitFor(() => {
        expect(screen.queryByText("Heron CLI")).not.toBeInTheDocument();
      });
      await waitFor(async () =>
        expect(await getRevokeButton("Heron Assistant")).toHaveFocus(),
      );
    });

    it("moves to the previous app's revoke button when the last app in the list is gone", async () => {
      setup();
      setupRevokeOAuthGrantEndpoint(
        MCP_CLIENT.client_id,
        createMockRevokeOAuthGrantResponse(),
      );
      await screen.findAllByTestId("connected-app");
      fetchMock.modifyRoute(LIST_OAUTH_GRANTS_ROUTE, { response: [CLI] });

      await confirmRevoke("Heron Assistant");

      await waitFor(() => {
        expect(screen.queryByText("Heron Assistant")).not.toBeInTheDocument();
      });
      await waitFor(async () =>
        expect(await getRevokeButton("Heron CLI")).toHaveFocus(),
      );
    });

    it("moves to the empty state once the only app is gone", async () => {
      setup({ grants: [CLI] });
      setupRevokeOAuthGrantEndpoint(
        CLI.client_id,
        createMockRevokeOAuthGrantResponse(),
      );
      await screen.findAllByTestId("connected-app");
      fetchMock.modifyRoute(LIST_OAUTH_GRANTS_ROUTE, { response: [] });

      await confirmRevoke("Heron CLI");

      const emptyState = await screen.findByRole("group", {
        name: "No connected apps",
      });
      await waitFor(() => expect(emptyState).toHaveFocus());
    });

    it("returns to the revoke button after a failed revoke", async () => {
      setup();
      setupRevokeOAuthGrantErrorEndpoint(CLI.client_id, "Something broke");

      await confirmRevoke("Heron CLI");

      await screen.findByText("Something broke");
      await waitFor(async () =>
        expect(await getRevokeButton("Heron CLI")).toHaveFocus(),
      );
    });

    it("stays put when an app whose revoke failed leaves the list later", async () => {
      const { store } = setup();
      setupRevokeOAuthGrantErrorEndpoint(CLI.client_id, "Something broke");
      await confirmRevoke("Heron CLI");
      await screen.findByText("Something broke");

      fetchMock.modifyRoute(LIST_OAUTH_GRANTS_ROUTE, {
        response: [MCP_CLIENT],
      });
      store.dispatch(Api.util.invalidateTags([listTag("oauth-grant")]));

      await waitFor(() => {
        expect(screen.queryByText("Heron CLI")).not.toBeInTheDocument();
      });
      expect(await getRevokeButton("Heron Assistant")).not.toHaveFocus();
    });
  });
});
