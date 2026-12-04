import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupGroupsEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import type { Group, StructuredUserAttributes, User } from "metabase-types/api";
import { createMockUser } from "metabase-types/api/mocks";

import { PreviewedUserName } from "./PreviewedUserName";

const USER = createMockUser({
  id: 2,
  common_name: "Sandy Sales",
  email: "sandy@example.com",
});

const GROUPS: Omit<Group, "members">[] = [
  { id: 1, name: "All Users", magic_group_type: "all-internal-users" },
  { id: 9, name: "Sales", magic_group_type: null },
  { id: 10, name: "Support", magic_group_type: null },
];

interface SetupOpts {
  attributes?: Record<string, string>;
}

function setup({ attributes = {} }: SetupOpts = {}) {
  const structuredAttributes: StructuredUserAttributes = Object.fromEntries(
    Object.entries(attributes).map(([name, value]) => [
      name,
      { source: "user", frozen: false, value },
    ]),
  );
  const details: User = {
    ...USER,
    structured_attributes: structuredAttributes,
    user_group_memberships: [
      { id: 1, is_group_manager: false },
      { id: 9, is_group_manager: false },
    ],
  };

  setupGroupsEndpoint(GROUPS);
  fetchMock.get("path:/api/user/2", details);
  renderWithProviders(<PreviewedUserName user={USER} />);
}

function getName() {
  return screen.getByRole("button", { name: "Sandy Sales" });
}

describe("PreviewedUserName", () => {
  it("shows the name, and nothing of the card until the name is hovered, then who the person is without the system attributes", async () => {
    setup({
      attributes: { state: "TX", team: "Sales", "@tenant.slug": "acme" },
    });

    expect(getName()).toBeInTheDocument();
    expect(screen.queryByText("sandy@example.com")).not.toBeInTheDocument();

    await userEvent.hover(getName());

    expect(await screen.findByText("sandy@example.com")).toBeVisible();
    expect(await screen.findByText("All Users, Sales")).toBeVisible();
    expect(screen.getByText("User attributes")).toBeVisible();
    expect(screen.getByText("state:")).toBeVisible();
    expect(screen.getByText("TX")).toBeVisible();
    expect(screen.getByText("team:")).toBeVisible();
    expect(screen.getByText("Sales", { selector: "span" })).toBeVisible();
    expect(screen.queryByText("@tenant.slug")).not.toBeInTheDocument();
    expect(screen.queryByText("acme")).not.toBeInTheDocument();
  });

  it("says no attributes for a tenant user whose only attribute is the tenant's", async () => {
    setup({ attributes: { "@tenant.slug": "acme" } });

    await userEvent.hover(getName());

    expect(await screen.findByText("No user attributes")).toBeVisible();
  });

  it("leaves 8px under the Groups and User attributes labels, as core's read-only labels do", async () => {
    setup({ attributes: { "@tenant.slug": "acme" } });

    await userEvent.hover(getName());

    expect(await screen.findByText("All Users, Sales")).toHaveStyle({
      marginTop: "var(--mantine-spacing-sm)",
    });
    expect(screen.getByText("No user attributes")).toHaveStyle({
      marginTop: "var(--mantine-spacing-sm)",
    });
  });

  it("opens on keyboard focus, not only on hover", async () => {
    setup();

    await userEvent.tab();

    expect(await screen.findByText("sandy@example.com")).toBeVisible();
  });
});
