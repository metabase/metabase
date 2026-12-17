import userEvent from "@testing-library/user-event";

import {
  setupCollectionByIdEndpoint,
  setupRecentViewsEndpoints,
  setupSearchEndpoints,
  setupUserRecipientsEndpoint,
} from "__support__/server-mocks";
import { createMockDashboardState } from "__support__/state";
import {
  fireEvent,
  getIcon,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import * as iframeUtils from "metabase/utils/iframe";
import { registerVisualizations } from "metabase/visualizations/register";
import type {
  LinkCardSettings,
  Parameter,
  VirtualDashboardCard,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockCollectionItem,
  createMockDashboard,
  createMockLinkDashboardCard,
  createMockParameter,
  createMockRecentCollectionItem,
  createMockRecentTableItem,
  createMockUser,
} from "metabase-types/api/mocks";

import type { LinkVizProps } from "./LinkViz";
import { LinkViz } from "./LinkViz";

// The search debounce is idle time in these tests: they assert what a search
// returns, not that the input waits before it asks.
jest.mock("metabase/utils/constants", () => ({
  ...jest.requireActual("metabase/utils/constants"),
  SEARCH_DEBOUNCE_DURATION: 0,
}));

registerVisualizations();

type LinkCardVizSettings = VirtualDashboardCard["visualization_settings"] & {
  link: LinkCardSettings;
};

const linkDashcard = createMockLinkDashboardCard({
  url: "https://example23.com",
});

const emptyLinkDashcard = createMockLinkDashboardCard({ url: "" });

const questionLinkDashcard = createMockLinkDashboardCard({
  visualization_settings: {
    link: {
      entity: {
        id: 1,
        name: "Question Uno",
        model: "card",
        display: "pie",
      },
    },
  },
});

const restrictedLinkDashcard = createMockLinkDashboardCard({
  visualization_settings: {
    link: {
      entity: {
        restricted: true,
      },
    },
  },
});

const tableLinkDashcard = createMockLinkDashboardCard({
  visualization_settings: {
    link: {
      entity: {
        id: 1,
        db_id: 20,
        name: "Table Uno",
        model: "table",
      },
    },
  },
});

const searchingDashcard = createMockLinkDashboardCard({ url: "question" });

const searchCardCollection = createMockCollection();
const searchCardItem = createMockCollectionItem({
  id: 1,
  model: "card",
  name: "Question Uno",
  display: "pie",
  collection: searchCardCollection,
});

const setup = (options?: Partial<LinkVizProps>) => {
  const changeSpy = jest.fn();

  renderWithProviders(
    <LinkViz
      dashboard={createMockDashboard()}
      dashcard={linkDashcard}
      isEditing={true}
      onUpdateVisualizationSettings={changeSpy}
      // Unjustified type cast. FIXME
      settings={linkDashcard.visualization_settings as LinkCardVizSettings}
      {...options}
    />,
  );

  return { changeSpy };
};

describe("LinkViz", () => {
  describe("url links", () => {
    it("should render link input settings view", () => {
      setup({ isEditing: true });

      expect(screen.getByPlaceholderText("https://example.com")).toHaveValue(
        "https://example23.com",
      );
    });

    it("updates visualization settings with input value", () => {
      const { changeSpy } = setup({ isEditing: true });

      const linkInput = screen.getByPlaceholderText("https://example.com");
      fireEvent.change(linkInput, {
        target: { value: "https://example.com/123" },
      });

      expect(changeSpy).toHaveBeenCalledWith({
        link: {
          url: "https://example.com/123",
        },
      });
    });

    it("should render link display view", () => {
      setup({ isEditing: false });

      expect(screen.getByLabelText("link icon")).toBeInTheDocument();
      expect(screen.getByText("https://example23.com")).toBeInTheDocument();
    });

    it("should render empty state", () => {
      setup({
        isEditing: false,
        dashcard: emptyLinkDashcard,
        settings:
          // Unjustified type cast. FIXME
          emptyLinkDashcard.visualization_settings as LinkCardVizSettings,
      });

      expect(screen.queryByLabelText("link icon")).not.toBeInTheDocument();
      expect(screen.getByLabelText("question icon")).toBeInTheDocument();

      expect(screen.getByText("Choose a link")).toBeInTheDocument();
    });

    it("should have a link that loads the URL in a new page", () => {
      setup({ isEditing: false });

      expect(screen.getByText("https://example23.com")).toBeInTheDocument();
      expect(screen.getByRole("link")).toHaveAttribute("target", "_blank");
    });

    it("should open absolute links to question in the same tab", () => {
      const dashcard = createMockLinkDashboardCard({
        url: "http://localhost/question/1-example",
      });

      setup({
        isEditing: false,
        dashcard,
        // Unjustified type cast. FIXME
        settings: dashcard.visualization_settings as LinkCardVizSettings,
      });

      expect(window.location.origin).toBe("http://localhost");

      expect(
        screen.getByText("http://localhost/question/1-example"),
      ).toBeInTheDocument();

      expect(screen.getByRole("link")).toHaveAttribute("target", "_self");
    });

    it("should open relative links to question in the same tab", () => {
      const dashcard = createMockLinkDashboardCard({
        url: "question/2-example",
      });

      setup({
        isEditing: false,
        dashcard,
        // Unjustified type cast. FIXME
        settings: dashcard.visualization_settings as LinkCardVizSettings,
      });

      expect(screen.getByText("question/2-example")).toBeInTheDocument();
      expect(screen.getByRole("link")).toHaveAttribute("target", "_self");
    });
  });

  describe("entity links", () => {
    it("renders markdown in entity description tooltip", async () => {
      const markdownDescription =
        "**Bold text** and _italic text_ and [link](https://example.com)";

      // Unjustified type cast. FIXME
      const settings = {
        link: {
          entity: {
            id: 1,
            db_id: 20,
            name: "Table Une",
            model: "table",
            description: markdownDescription,
          },
        },
      } as LinkCardVizSettings;

      setup({
        isEditing: false,
        dashcard: createMockLinkDashboardCard({
          visualization_settings: settings,
        }),
        settings,
      });

      const infoIcon = screen.getByLabelText("info icon");
      await userEvent.hover(infoIcon);

      await waitFor(() => {
        expect(screen.getByText("Bold text")).toHaveStyle({
          "font-weight": "bold",
        });
      });

      await waitFor(() => {
        expect(screen.getByText("italic text")).toHaveStyle({
          "font-style": "italic",
        });
      });

      await waitFor(() => {
        expect(screen.getByText("link")).toHaveAttribute(
          "href",
          "https://example.com",
        );
      });
    });

    it("disallows headings in markdown tooltip", async () => {
      const markdownDescription = "# Heading\nRegular text";

      // Unjustified type cast. FIXME
      const settings = {
        link: {
          entity: {
            id: 1,
            db_id: 20,
            name: "Table Une",
            model: "table",
            description: markdownDescription,
          },
        },
      } as LinkCardVizSettings;

      setup({
        isEditing: false,
        dashcard: createMockLinkDashboardCard({
          visualization_settings: settings,
        }),
        settings,
      });

      const infoIcon = screen.getByLabelText("info icon");
      await userEvent.hover(infoIcon);

      const tooltip = await screen.findByTestId("icon-tooltip");
      expect(tooltip).not.toContainHTML("<h1>");
      expect(tooltip).toHaveTextContent("Heading");
    });

    it("shows a link to a pie chart question", () => {
      setup({
        isEditing: false,
        dashcard: questionLinkDashcard,
        settings:
          // Unjustified type cast. FIXME
          questionLinkDashcard.visualization_settings as LinkCardVizSettings,
      });

      expect(screen.getByLabelText("pie icon")).toBeInTheDocument();
      expect(screen.getByText("Question Uno")).toBeInTheDocument();
    });

    it("shows a link to a table", () => {
      setup({
        isEditing: false,
        dashcard: tableLinkDashcard,
        settings:
          // Unjustified type cast. FIXME
          tableLinkDashcard.visualization_settings as LinkCardVizSettings,
      });

      expect(screen.getByLabelText("database icon")).toBeInTheDocument();
      expect(screen.getByText("Table Uno")).toBeInTheDocument();
    });

    it("sets embedded links to open in new tabs", () => {
      setup({
        isEditing: false,
        dashcard: tableLinkDashcard,
        settings:
          // Unjustified type cast. FIXME
          tableLinkDashcard.visualization_settings as LinkCardVizSettings,
      });

      expect(screen.getByRole("link")).not.toHaveAttribute("target");
    });

    it("sets embedded entity links to not open in new tabs", () => {
      // here, we're mocking this appearing in an iframe
      jest.spyOn(iframeUtils, "isWithinIframe").mockReturnValue(true);

      setup({
        isEditing: false,
        dashcard: tableLinkDashcard,
        settings:
          // Unjustified type cast. FIXME
          tableLinkDashcard.visualization_settings as LinkCardVizSettings,
      });

      expect(screen.getByRole("link")).not.toHaveAttribute("target");
    });

    it("clicking a search item should update the entity", async () => {
      setupSearchEndpoints([searchCardItem]);
      setupUserRecipientsEndpoint({ users: [createMockUser()] });
      setupCollectionByIdEndpoint({
        collections: [searchCardCollection],
      });

      const { changeSpy } = setup({
        isEditing: true,
        dashcard: searchingDashcard,
        settings:
          // Unjustified type cast. FIXME
          searchingDashcard.visualization_settings as LinkCardVizSettings,
      });

      const searchInput = screen.getByPlaceholderText("https://example.com");

      await userEvent.click(searchInput);
      // There's a race here: as soon the search input is clicked into the text
      // "Loading..." appears and is then replaced by "Question Uno". On CI,
      // `findByText` was sometimes running while "Loading..." was still
      // visible, so the extra expectation ensures good timing
      await waitForLoaderToBeRemoved();

      await userEvent.click(await screen.findByText("Question Uno"));

      expect(changeSpy).toHaveBeenCalledWith({
        link: {
          entity: expect.objectContaining({
            id: 1,
            name: "Question Uno",
            model: "card",
            display: "pie",
          }),
        },
      });
    });

    it("should find Documents when searching (UXW-4440)", async () => {
      const documentSearchDashcard = createMockLinkDashboardCard({
        url: "Quarterly",
      });
      const searchDocumentItem = createMockCollectionItem({
        id: 2,
        model: "document",
        name: "Quarterly Plan Doc",
        collection: searchCardCollection,
      });
      setupSearchEndpoints([searchDocumentItem]);
      setupUserRecipientsEndpoint({ users: [createMockUser()] });
      setupCollectionByIdEndpoint({
        collections: [searchCardCollection],
      });

      const { changeSpy } = setup({
        isEditing: true,
        dashcard: documentSearchDashcard,
        settings:
          // Unjustified type cast. FIXME
          documentSearchDashcard.visualization_settings as LinkCardVizSettings,
      });

      const searchInput = screen.getByPlaceholderText("https://example.com");

      await userEvent.click(searchInput);
      await waitForLoaderToBeRemoved();

      await userEvent.click(await screen.findByText("Quarterly Plan Doc"));

      expect(changeSpy).toHaveBeenCalledWith({
        link: {
          entity: expect.objectContaining({
            id: 2,
            name: "Quarterly Plan Doc",
            model: "document",
          }),
        },
      });
    });

    it("finds product analyses when searching", async () => {
      const analysisSearchDashcard = createMockLinkDashboardCard({
        url: "Weekly",
      });
      const analysisSearchSettings: LinkCardVizSettings = {
        ...analysisSearchDashcard.visualization_settings,
        link: { url: "Weekly" },
      };
      const searchAnalysisItem = createMockCollectionItem({
        id: 3,
        model: "product-analysis",
        name: "Weekly habit",
        collection: searchCardCollection,
      });
      setupSearchEndpoints([searchAnalysisItem]);
      setupUserRecipientsEndpoint({ users: [createMockUser()] });
      setupCollectionByIdEndpoint({
        collections: [searchCardCollection],
      });

      const { changeSpy } = setup({
        isEditing: true,
        dashcard: analysisSearchDashcard,
        settings: analysisSearchSettings,
      });

      await userEvent.click(screen.getByPlaceholderText("https://example.com"));
      await waitForLoaderToBeRemoved();

      await userEvent.click(await screen.findByText("Weekly habit"));

      expect(changeSpy).toHaveBeenCalledWith({
        link: {
          entity: expect.objectContaining({
            id: 3,
            name: "Weekly habit",
            model: "product-analysis",
          }),
        },
      });
    });

    it("clicking a recent item should update the entity", async () => {
      const recentTableItem = createMockRecentTableItem({
        model: "table",
        id: 121,
        name: "Table Uno",
        display_name: "Table Uno",
        database: {
          id: 20,
          name: "Database Uno",
          initial_sync_status: "complete",
        },
      });

      const recentDashboardItem = createMockRecentCollectionItem({
        id: 131,
        name: "Dashboard Uno",
        model: "dashboard",
        parent_collection: {
          id: 1,
          name: "Collection Uno",
        },
      });

      setupRecentViewsEndpoints([recentTableItem, recentDashboardItem]);

      const { changeSpy } = setup({
        isEditing: true,
        dashcard: emptyLinkDashcard,
        settings:
          // Unjustified type cast. FIXME
          emptyLinkDashcard.visualization_settings as LinkCardVizSettings,
      });

      const searchInput = screen.getByPlaceholderText("https://example.com");

      await userEvent.click(searchInput);

      await screen.findByText("Dashboard Uno");
      await userEvent.click(await screen.findByText("Table Uno"));

      expect(changeSpy).toHaveBeenCalledWith({
        link: {
          entity: expect.objectContaining({
            id: 121,
            name: "Table Uno",
            model: "table",
          }),
        },
      });
    });

    it("shows a notice if the user doesn't have permissions to the entity", () => {
      setup({
        isEditing: false,
        dashcard: restrictedLinkDashcard,
        settings:
          // Unjustified type cast. FIXME
          restrictedLinkDashcard.visualization_settings as LinkCardVizSettings,
      });

      expect(getIcon("key")).toBeInTheDocument();
      expect(screen.getByText(/don't have permission/i)).toBeInTheDocument();
    });
  });

  describe("parameters", () => {
    const setupParameterTest = ({
      parameters,
      linkUrl,
      parameterValues,
    }: {
      parameters: Parameter[];
      linkUrl: string;
      parameterValues?: Record<string, string>;
    }) => {
      const dashboard = createMockDashboard({
        parameters,
      });

      const dashcard = createMockLinkDashboardCard({
        dashboard_id: dashboard.id,
        visualization_settings: {
          link: { url: linkUrl },
        },
        parameter_mappings: parameters.map((param) => ({
          parameter_id: param.id,
          target: ["text-tag", param.slug],
        })),
      });

      renderWithProviders(
        <LinkViz
          dashcard={dashcard}
          dashboard={dashboard}
          isEditing={false}
          onUpdateVisualizationSettings={jest.fn()}
          // Unjustified type cast. FIXME
          settings={dashcard.visualization_settings as LinkCardVizSettings}
        />,
        {
          storeInitialState: {
            dashboard: createMockDashboardState({
              dashboardId: dashboard.id,
              dashboards: {
                [dashboard.id]: {
                  ...dashboard,
                  dashcards: [dashcard.id],
                },
              },
              dashcards: {
                [dashcard.id]: dashcard,
              },
              parameterValues:
                dashboard.parameters?.reduce(
                  (acc, param) => ({
                    ...acc,
                    [param.id]: parameterValues?.[param.slug] ?? "",
                  }),
                  {},
                ) ?? {},
            }),
          },
        },
      );
    };

    it("should substitute single parameter value in URL", () => {
      const parameters = [
        createMockParameter({
          id: "1",
          name: "Parameter 1",
          slug: "param1",
        }),
      ];

      setupParameterTest({
        parameters,
        linkUrl: "https://example.com/{{param1}}",
        parameterValues: { param1: "foo" },
      });

      expect(screen.getByText("https://example.com/foo")).toBeInTheDocument();
    });

    it("should substitute multiple parameter values in URL", () => {
      const parameters = [
        createMockParameter({
          id: "1",
          name: "Parameter 1",
          slug: "param1",
        }),
        createMockParameter({
          id: "2",
          name: "Parameter 2",
          slug: "param2",
        }),
      ];

      setupParameterTest({
        parameters,
        linkUrl: "https://example.com/{{param1}}?q={{param2}}",
        parameterValues: { param1: "foo", param2: "bar" },
      });

      expect(
        screen.getByText("https://example.com/foo?q=bar"),
      ).toBeInTheDocument();
    });

    it("should URL-encode parameter values", () => {
      const parameters = [
        createMockParameter({
          id: "1",
          name: "Parameter 1",
          slug: "param1",
        }),
      ];

      setupParameterTest({
        parameters,
        linkUrl: "https://example.com/{{param1}}",
        parameterValues: { param1: "pb&j" },
      });

      expect(
        screen.getByText("https://example.com/pb%26j"),
      ).toBeInTheDocument();
    });
  });
});
