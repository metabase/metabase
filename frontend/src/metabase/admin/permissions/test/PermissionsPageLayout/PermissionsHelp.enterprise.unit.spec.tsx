import userEvent from "@testing-library/user-event";

import { screen, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { DataPermissionValue } from "metabase-types/api";

import { ALL_USERS_GROUP, setup } from "./setup";

// Some help sections are only for instances with advanced permissions
const PRO_SELF_HOSTED_FEATURES = {
  advanced_permissions: true,
  sandboxes: true,
  audit_app: true,
};

const getHelpButton = () =>
  screen.queryByRole("button", { name: /Permissions help/ });

const waitForDataPermissions = () =>
  screen.findByText("Select a group to see its data permissions");

/**
 * The accordion control of a help section. Sections an edition does not offer
 * are `hidden`, so the role query does not find them.
 */
async function expandSection(help: HTMLElement, name: string | RegExp) {
  const control = within(help).getByRole("button", { name });
  expect(control).toBeVisible();
  await userEvent.click(control);
}

async function openHelp() {
  const button = await screen.findByRole("button", {
    name: /Permissions help/,
  });
  await userEvent.click(button);
  const help = await screen.findByRole("complementary", {
    name: "Permissions help reference",
  });
  expect(getHelpButton()).not.toBeInTheDocument();
  return help;
}

async function closeHelp(help: HTMLElement) {
  await userEvent.click(within(help).getByLabelText("Close"));
  expect(
    screen.queryByRole("complementary", { name: "Permissions help reference" }),
  ).not.toBeInTheDocument();
  expect(getHelpButton()).toBeInTheDocument();
}

describe("Permissions help (enterprise)", () => {
  afterEach(() => {
    reinitialize();
  });

  it("shows the data permissions help without the deprecated level", async () => {
    setup({
      initialRoute: "/admin/permissions",
      tokenFeatures: PRO_SELF_HOSTED_FEATURES,
    });

    // The help reads the loaded permissions graph
    await waitForDataPermissions();
    const help = await openHelp();
    expect(
      within(help).getByRole("heading", { name: "Data permissions" }),
    ).toBeInTheDocument();

    await expandSection(help, "Database ‘View data’ levels");
    const databaseLevels = within(help).getByTestId("database-view-data-level");
    expect(databaseLevels).toHaveTextContent("Can view");
    expect(databaseLevels).not.toHaveTextContent("No self-service");

    await expandSection(help, /Schema or table ‘View data’ levels/);
    const tableLevels = within(help).getByTestId("schema-table-level");
    expect(tableLevels).toHaveTextContent("Can view");
    expect(tableLevels).not.toHaveTextContent("No self-service");

    expect(
      within(help).getByRole("button", { name: "‘Create queries’ levels" }),
    ).toBeVisible();

    await closeHelp(help);
  });

  it("shows the deprecated level when the graph has it, and keeps the help open across tabs", async () => {
    setup({
      initialRoute: "/admin/permissions",
      tokenFeatures: PRO_SELF_HOSTED_FEATURES,
      permissionsByGroupId: {
        [ALL_USERS_GROUP.id]: {
          "view-data": DataPermissionValue.LEGACY_NO_SELF_SERVICE,
          "create-queries": DataPermissionValue.QUERY_BUILDER_AND_NATIVE,
          download: { schemas: DataPermissionValue.FULL },
        },
      },
    });

    await waitForDataPermissions();
    let help = await openHelp();
    await expandSection(help, "Database ‘View data’ levels");
    expect(
      within(help).getByTestId("database-view-data-level"),
    ).toHaveTextContent("No self-service");
    await closeHelp(help);

    await userEvent.click(screen.getByRole("tab", { name: "Collections" }));
    help = await openHelp();
    expect(
      within(help).getByRole("heading", { name: "Collection permissions" }),
    ).toBeInTheDocument();
    expect(
      within(help).getByText("Collections Permission Levels"),
    ).toBeInTheDocument();

    await userEvent.click(screen.getByRole("tab", { name: "Data" }));
    help = await screen.findByRole("complementary", {
      name: "Permissions help reference",
    });
    expect(
      await within(help).findByRole("heading", { name: "Data permissions" }),
    ).toBeInTheDocument();
    expect(getHelpButton()).not.toBeInTheDocument();
  });

  it("shows the application permissions help", async () => {
    setup({
      initialRoute: "/admin/permissions/application",
      tokenFeatures: PRO_SELF_HOSTED_FEATURES,
    });

    const help = await openHelp();
    expect(
      within(help).getAllByText("Applications permissions").length,
    ).toBeGreaterThan(0);
    expect(
      within(help).getByText(
        "Application settings are useful for granting groups access to some, but not all, of Metabase’s administrative features.",
      ),
    ).toBeInTheDocument();
    await closeHelp(help);
  });
});
