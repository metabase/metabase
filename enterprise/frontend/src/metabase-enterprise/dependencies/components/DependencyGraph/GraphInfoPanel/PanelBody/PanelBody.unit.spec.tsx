import { renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import type { DependencyEntry, DependencyNode } from "metabase-types/api";
import {
  createMockActionDependencyNode,
  createMockActionDependencyNodeData,
  createMockActionParameter,
  createMockCardDependencyNode,
  createMockCardDependencyNodeData,
  createMockDatabase,
  createMockLastEditInfo,
  createMockSandboxDependencyNode,
  createMockSandboxDependencyNodeData,
  createMockTable,
  createMockTableDependencyNode,
  createMockTableDependencyNodeData,
  createMockTransformDependencyNode,
  createMockTransformDependencyNodeData,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import { PanelBody } from "./PanelBody";

type SetupOpts = {
  node?: DependencyNode;
};

function setup({ node = createMockCardDependencyNode() }: SetupOpts = {}) {
  renderWithProviders(
    <Route
      path="/"
      element={<PanelBody node={node} getGraphUrl={getGraphUrl} />}
    />,
    { withRouter: true, initialRoute: "/" },
  );
}

function getGraphUrl(entry: DependencyEntry) {
  return Urls.dependencyGraph({ entry });
}

describe("PanelBody", () => {
  it("should display the description", () => {
    setup({
      node: createMockCardDependencyNode({
        data: createMockCardDependencyNodeData({
          description: "My card description",
        }),
      }),
    });
    expect(screen.getByText("My card description")).toBeInTheDocument();
  });

  it("should display 'No description' when description is empty", () => {
    setup({
      node: createMockCardDependencyNode({
        data: createMockCardDependencyNodeData({
          description: "",
        }),
      }),
    });
    expect(screen.getByText("No description")).toBeInTheDocument();
  });

  it("should display the owner for tables", () => {
    setup({
      node: createMockTableDependencyNode({
        data: createMockTableDependencyNodeData({
          owner: createMockUserInfo({
            id: 1,
            first_name: "Alice",
            last_name: "Smith",
          }),
        }),
      }),
    });
    expect(screen.getByText("Owner")).toBeInTheDocument();
    expect(screen.getByText("Alice Smith")).toBeInTheDocument();
  });

  it("should display 'No owner' when owner is not set for tables", () => {
    setup({
      node: createMockTableDependencyNode({
        data: createMockTableDependencyNodeData({
          owner: undefined,
        }),
      }),
    });
    expect(screen.getByText("Owner")).toBeInTheDocument();
    expect(screen.getByText("No owner")).toBeInTheDocument();
  });

  it("should display the owner for transforms", () => {
    setup({
      node: createMockTransformDependencyNode({
        data: createMockTransformDependencyNodeData({
          owner: createMockUserInfo({
            id: 2,
            first_name: "Dan",
            last_name: "Lee",
          }),
        }),
      }),
    });
    expect(screen.getByText("Owner")).toBeInTheDocument();
    expect(screen.getByText("Dan Lee")).toBeInTheDocument();
  });

  it("should not display fields section for transforms", () => {
    setup({ node: createMockTransformDependencyNode() });
    expect(screen.queryByText(/fields?$/)).not.toBeInTheDocument();
  });

  it("should not display owner section for cards", () => {
    setup({
      node: createMockCardDependencyNode({
        data: createMockCardDependencyNodeData({
          description: "Some description",
        }),
      }),
    });
    expect(screen.queryByText("Owner")).not.toBeInTheDocument();
  });

  it("should not display owner section for sandboxes", () => {
    setup({
      node: createMockSandboxDependencyNode(),
    });
    expect(screen.queryByText("Owner")).not.toBeInTheDocument();
  });

  it("should link only database for restricted table without schema", () => {
    setup({
      node: createMockSandboxDependencyNode({
        data: createMockSandboxDependencyNodeData({
          table: createMockTable({
            schema: "",
            db: createMockDatabase({ name: "Sample Database" }),
          }),
        }),
      }),
    });
    expect(
      screen.getByRole("link", { name: "Sample Database" }),
    ).toBeInTheDocument();
    expect(screen.queryByText("/")).not.toBeInTheDocument();
  });

  it("should display creator info", () => {
    setup({
      node: createMockCardDependencyNode({
        data: createMockCardDependencyNodeData({
          creator: createMockUserInfo({
            first_name: "Bob",
            last_name: "Jones",
            common_name: "Bob Jones",
          }),
          created_at: "2024-01-15T10:00:00Z",
        }),
      }),
    });
    expect(
      screen.getByTestId("entity-creation-info-created"),
    ).toHaveTextContent(/Bob Jones/);
  });

  it("should display last edited info", () => {
    setup({
      node: createMockCardDependencyNode({
        data: createMockCardDependencyNodeData({
          "last-edit-info": createMockLastEditInfo({
            id: 2,
            first_name: "Carol",
            last_name: "White",
            timestamp: "2024-02-20T15:00:00Z",
          }),
        }),
      }),
    });
    expect(screen.getByTestId("entity-creation-info-edited")).toHaveTextContent(
      /Carol White/,
    );
  });

  it("should display the parameters of an action", () => {
    setup({
      node: createMockActionDependencyNode({
        data: createMockActionDependencyNodeData({
          parameters: [
            createMockActionParameter({
              id: "price",
              name: "Price",
              type: "number/=",
            }),
            createMockActionParameter({
              id: "day",
              name: "Day",
              type: "date/single",
            }),
          ],
        }),
      }),
    });
    expect(screen.getByText("Parameters")).toBeInTheDocument();
    expect(screen.getByText("Price")).toBeInTheDocument();
    expect(screen.getByText("Day")).toBeInTheDocument();
    expect(screen.queryByText("No parameters")).not.toBeInTheDocument();
  });

  it("should display 'No parameters' for an action without parameters", () => {
    setup({
      node: createMockActionDependencyNode({
        data: createMockActionDependencyNodeData({ parameters: [] }),
      }),
    });
    expect(screen.getByText("No parameters")).toBeInTheDocument();
  });

  it("should not display parameters section for cards", () => {
    setup({ node: createMockCardDependencyNode() });
    expect(screen.queryByText("Parameters")).not.toBeInTheDocument();
  });

  it("should render description as markdown", () => {
    setup({
      node: createMockCardDependencyNode({
        data: createMockCardDependencyNodeData({
          description: "Some **bold** words",
        }),
      }),
    });
    expect(screen.getByText("bold").tagName).toBe("STRONG");
  });
});
