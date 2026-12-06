import userEvent from "@testing-library/user-event";

import { setupActionProvidersEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, within } from "__support__/ui";
import {
  createMockActionProvider,
  createMockActionProviderTemplate,
} from "metabase-types/api/mocks";

import { TemplatePickerModal } from "./TemplatePickerModal";

const LINEAR = createMockActionProvider({
  id: "linear",
  name: "Linear",
  icon: "linear",
  templates: [
    createMockActionProviderTemplate({
      id: "list_projects",
      name: "List projects",
      description: "A page of the workspace's projects",
    }),
    createMockActionProviderTemplate({
      id: "list_project_updates",
      name: "List project updates",
      description: "A page of the workspace's project updates",
    }),
    createMockActionProviderTemplate({
      id: "list_issues",
      name: "List issues",
      description: "A page of the workspace's issues",
    }),
  ],
});

const SLACK = createMockActionProvider();

function setup() {
  // the API lists providers by id
  setupActionProvidersEndpoint([LINEAR, SLACK]);
  renderWithProviders(
    <TemplatePickerModal onSelect={jest.fn()} onClose={jest.fn()} />,
  );
}

describe("TemplatePickerModal", () => {
  it("lists each provider's templates under one tab of its own", async () => {
    setup();

    expect(
      (await screen.findAllByRole("tab")).map((tab) => tab.textContent),
    ).toEqual(["Linear", "Slack"]);
    const linearPanel = screen.getByRole("tabpanel", { name: /Linear/ });
    expect(within(linearPanel).getAllByRole("link")).toHaveLength(3);
    expect(within(linearPanel).getByText("List projects")).toBeInTheDocument();
    expect(
      within(linearPanel).getByText("List project updates"),
    ).toBeInTheDocument();
    expect(within(linearPanel).getByText("List issues")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("tab", { name: /Slack/ }));

    const slackPanel = screen.getByRole("tabpanel", { name: /Slack/ });
    expect(within(slackPanel).getAllByRole("link")).toHaveLength(1);
    expect(within(slackPanel).getByText("Post a message")).toBeInTheDocument();
  });
});
