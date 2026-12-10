import userEvent from "@testing-library/user-event";

import {
  setupDatabaseListEndpoint,
  setupEnginesEndpoint,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  getIcon,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import { Route } from "metabase/router";
import {
  createMockDatabase,
  createMockEngines,
  createMockUser,
} from "metabase-types/api/mocks";

import type { DataLinks } from "../types";

import { DataSection } from "./DataSection";

const ALL_LINKS: DataLinks = {
  hasDatabasesLink: true,
  hasModelsLink: true,
  hasMetricsLink: true,
  hasAddDataButton: true,
};

describe("DataSection", () => {
  it("should render a section title and an 'Add data' button", async () => {
    await setup();

    const section = screen.getByRole("section", { name: "Data" });

    expect(section).toBeInTheDocument();
    expect(
      within(section).getByRole("heading", { name: "Data" }),
    ).toBeInTheDocument();
    expect(
      await within(section).findByRole("button", { name: "Add data" }),
    ).toBeInTheDocument();
  });

  it("should not render 'Add data' button without its link", async () => {
    await setup({ links: { ...ALL_LINKS, hasAddDataButton: false } });

    const section = screen.getByRole("section", { name: "Data" });

    expect(section).toBeInTheDocument();
    expect(
      within(section).getByRole("heading", { name: "Data" }),
    ).toBeInTheDocument();
    expect(
      within(section).queryByRole("button", { name: "Add data" }),
    ).not.toBeInTheDocument();
  });

  it("should be expanded by default but collapsible", async () => {
    await setup();

    const section = screen.getByRole("section", { name: "Data" });
    const addDataButton = within(section).getByRole("button", {
      name: "Add data",
    });
    const toggle = within(section).getByRole("button", { name: /Data/ });

    expect(toggle).toHaveAttribute("aria-expanded", "true");
    expect(within(section).getByRole("region")).toBeInTheDocument();

    expect(addDataButton).toBeInTheDocument();
    expect(getIcon("chevrondown")).toBeInTheDocument();
    expect(screen.getByText("Models")).toBeInTheDocument();
    expect(screen.getByText("Databases")).toBeInTheDocument();
    expect(screen.getByText("Metrics")).toBeInTheDocument();

    await userEvent.click(toggle);
    expect(toggle).toHaveAttribute("aria-expanded", "false");
    expect(within(section).queryByRole("region")).not.toBeInTheDocument();

    expect(addDataButton).toBeInTheDocument();
    expect(getIcon("chevronright")).toBeInTheDocument();
    expect(screen.queryByText("Models")).not.toBeInTheDocument();
    expect(screen.queryByText("Databases")).not.toBeInTheDocument();
    expect(screen.queryByText("Metrics")).not.toBeInTheDocument();
  });

  it("clicking the 'Add data' button triggers the modal", async () => {
    await setup();

    await userEvent.click(screen.getByRole("button", { name: "Add data" }));
    expect(
      await screen.findByRole("dialog", { name: "Add data" }),
    ).toBeInTheDocument();
  });

  it("should render Models, Databases, and Metrics when given every link", async () => {
    await setup();

    expect(
      screen.getByRole("listitem", { name: "Browse models" }),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("listitem", { name: "Browse databases" }),
    ).toBeInTheDocument();
    expect(
      within(
        screen.getByRole("listitem", { name: "Browse metrics" }),
      ).getByRole("link", { name: /Metrics/ }),
    ).toHaveAttribute("href", "/browse/metrics");
  });

  it.each<{ link: string; links: DataLinks }>([
    { link: "Browse models", links: { ...ALL_LINKS, hasModelsLink: false } },
    {
      link: "Browse databases",
      links: { ...ALL_LINKS, hasDatabasesLink: false },
    },
    { link: "Browse metrics", links: { ...ALL_LINKS, hasMetricsLink: false } },
  ])("should not render $link without its link", async ({ link, links }) => {
    await setup({ links });

    expect(
      screen.queryByRole("listitem", { name: link }),
    ).not.toBeInTheDocument();
  });
});

type SetupOpts = {
  links?: DataLinks;
};

async function setup({ links = ALL_LINKS }: SetupOpts = {}) {
  setupDatabaseListEndpoint([
    createMockDatabase({ uploads_enabled: true, can_upload: true }),
  ]);
  setupEnginesEndpoint(createMockEngines());
  setupUpdateSettingEndpoint();

  renderWithProviders(
    <Route
      path="/"
      element={<DataSection links={links} navbarSelection={{}} />}
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: true }),
      }),
      withRouter: true,
    },
  );

  await waitForRequestsToSettle();
  await waitFor(() =>
    expect(screen.queryByRole("tooltip")).not.toBeInTheDocument(),
  );
}
