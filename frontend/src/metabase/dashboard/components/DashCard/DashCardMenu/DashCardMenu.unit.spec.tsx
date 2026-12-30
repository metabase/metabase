import userEvent from "@testing-library/user-event";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { createMockMetadataFromState } from "__support__/metadata";
import {
  setupCardQueryDownloadEndpoint,
  setupLastDownloadFormatEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  createMockDashboardState,
  createMockState,
  createMockStoreDashboard,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { getIcon, renderWithProviders, screen } from "__support__/ui";
import { MockDashboardContext } from "metabase/dashboard/context/mock-context";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import {
  type Card,
  DataPermissionValue,
  type Dataset,
} from "metabase-types/api";
import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockDataset,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { DashCardMenu } from "./DashCardMenu";
import type { DashboardCardMenu } from "./dashcard-menu";

const ORDERS_QUERY = Lib.toJsQuery(
  Lib.createTestQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  }),
);

const TEST_CARD = createMockCard({
  can_write: true,
  dataset_query: ORDERS_QUERY,
});

const TEST_CARD_SLUG = `${TEST_CARD.id}-${TEST_CARD.name.toLocaleLowerCase()}`;

const TEST_CARD_NATIVE = createMockCard({
  dataset_query: Lib.toJsQuery(
    Lib.createTestNativeQuery(SAMPLE_PROVIDER, {
      query: "SELECT * FROM ORDERS",
    }),
  ),
});

const TEST_CARD_MODEL = createMockCard({
  can_write: true,
  type: "model",
  dataset_query: ORDERS_QUERY,
});

const TEST_CARD_METRIC = createMockCard({
  can_write: true,
  type: "metric",
  dataset_query: ORDERS_QUERY,
});

const TEST_CARD_NO_COLLECTION_WRITE_ACCESS = createMockCard({
  can_write: false,
  dataset_query: ORDERS_QUERY,
});

const TEST_RESULT = createMockDataset();

const TEST_RESULT_ERROR = createMockDataset({
  error: {
    status: 500,
    data: "An error occurred",
  },
});

interface SetupOpts {
  card?: Card;
  result?: Dataset;
}

const setup = ({
  card = TEST_CARD,
  result = TEST_RESULT,
  canEdit = true,
  onEditVisualization,
}: SetupOpts & {
  canEdit?: boolean;
  onEditVisualization?: () => void;
} = {}) => {
  const mockDashboard = createMockDashboard();

  const storeInitialState = createMockState({
    entities: createMockEntitiesState({
      databases: [createSampleDatabase()],
      questions: [card],
    }),
    dashboard: createMockDashboardState({
      dashboardId: mockDashboard.id,
      dashboards: {
        [mockDashboard.id]: createMockStoreDashboard({
          id: mockDashboard.id,
          name: mockDashboard.name,
        }),
      },
    }),
  });

  const metadata = createMockMetadataFromState(storeInitialState);
  const question = new Question(card, metadata);
  const dashcard = createMockDashboardCard({
    ...card,
    dashboard_id: card.dashboard_id ?? undefined,
    parameter_mappings: [],
  });

  setupCardQueryDownloadEndpoint(card, "json");

  setupLastDownloadFormatEndpoints();
  const { router } = renderWithProviders(
    <>
      <Route
        path="dashboard/:slug"
        element={
          <MockDashboardContext
            dashboardId={mockDashboard.id}
            dashboard={mockDashboard}
            navigateToNewCardFromDashboard={null}
          >
            <DashCardMenu
              question={question}
              result={result}
              dashcard={dashcard}
              canEdit={canEdit}
              onEditVisualization={onEditVisualization}
            />
          </MockDashboardContext>
        }
      />
      <Route path="question/:slug" element={<div />} />
      <Route path="question/:slug/notebook" element={<div />} />
    </>,
    {
      storeInitialState,
      withRouter: true,
      initialRoute: "/dashboard/1",
    },
  );

  return { router };
};

describe("DashCardMenu", () => {
  it("supports opening and closing the menu with the keyboard", async () => {
    setup();

    const menuButton = screen.getByRole("button", { name: "More options" });
    menuButton.focus();

    await userEvent.keyboard("{Enter}");

    expect(await screen.findByText("Edit question")).toBeInTheDocument();
    expect(menuButton).toHaveAttribute("aria-expanded", "true");

    await userEvent.keyboard("{Escape}");

    expect(menuButton).toHaveAttribute("aria-expanded", "false");
    expect(menuButton).toHaveFocus();
  });

  it("should display a link to the notebook editor", async () => {
    const { router } = setup();

    await userEvent.click(getIcon("ellipsis"));
    await userEvent.click(await screen.findByText("Edit question"));

    const pathname = router?.location.pathname;
    expect(pathname).toBe(`/question/${TEST_CARD_SLUG}/notebook`);
  });

  it("should display a link to the query builder for native questions", async () => {
    const { router } = setup({ card: TEST_CARD_NATIVE });

    await userEvent.click(getIcon("ellipsis"));
    await userEvent.click(await screen.findByText("Edit question"));

    const pathname = router?.location.pathname;
    expect(pathname).toBe(`/question/${TEST_CARD_SLUG}`);
  });

  it("should display a link to the editor for models", async () => {
    const { router } = setup({ card: TEST_CARD_MODEL });

    await userEvent.click(getIcon("ellipsis"));
    await userEvent.click(await screen.findByText("Edit model"));

    const pathname = router?.location.pathname;
    expect(pathname).toBe(`/model/${TEST_CARD_SLUG}/query`);
  });

  it("should display a link to the editor for metrics", async () => {
    const { router } = setup({ card: TEST_CARD_METRIC });

    await userEvent.click(getIcon("ellipsis"));
    await userEvent.click(await screen.findByText("Edit metric"));

    const pathname = router?.location.pathname;
    expect(pathname).toBe(`/metric/${TEST_CARD_SLUG}/query`);
  });

  it("should not display a link to the notebook editor if the user does not have the collection write permission (metabase#35077)", async () => {
    setup({ card: TEST_CARD_NO_COLLECTION_WRITE_ACCESS });

    await userEvent.click(getIcon("ellipsis"));

    expect(await screen.findByText("Download results")).toBeInTheDocument();
    expect(screen.queryByText("Edit question")).not.toBeInTheDocument();
  });

  it("should display query export options", async () => {
    setup();

    await userEvent.click(getIcon("ellipsis"));
    await userEvent.click(await screen.findByText("Download results"));

    expect(
      await screen.findByRole("heading", { name: /download/i }),
    ).toBeInTheDocument();
  });

  it("should not display query export options when query is running", async () => {
    // Unjustified type cast. FIXME
    setup({ result: {} as any });

    await userEvent.click(getIcon("ellipsis"));

    expect(await screen.findByText("Edit question")).toBeInTheDocument();
    expect(screen.queryByText("Download results")).not.toBeInTheDocument();
  });

  it("should not display query export options when there is a query error", async () => {
    setup({ result: TEST_RESULT_ERROR });

    await userEvent.click(getIcon("ellipsis"));

    expect(await screen.findByText("Edit question")).toBeInTheDocument();
    expect(screen.queryByText("Download results")).not.toBeInTheDocument();
  });

  it("should not display Edit question when canEdit is false", async () => {
    setup({ canEdit: false });

    await userEvent.click(getIcon("ellipsis"));

    expect(await screen.findByText("Download results")).toBeInTheDocument();
    expect(screen.queryByText("Edit question")).not.toBeInTheDocument();
  });

  it("should not display Edit visualization when canEdit is false", async () => {
    const onEditVisualization = jest.fn();
    setup({ canEdit: false, onEditVisualization });

    await userEvent.click(getIcon("ellipsis"));

    expect(await screen.findByText("Download results")).toBeInTheDocument();
    expect(screen.queryByText("Edit visualization")).not.toBeInTheDocument();
  });

  it("should support keyboard navigation in download popover", async () => {
    setup();

    await userEvent.click(getIcon("ellipsis"));
    await userEvent.click(await screen.findByText("Download results"));

    // Verify format options are keyboard accessible (as radio buttons)
    const csvButton = screen.getByRole("radio", { name: ".csv" });
    expect(csvButton).toBeInTheDocument();

    // Verify that format options can receive focus
    csvButton.focus();
    expect(csvButton).toHaveFocus();

    // Test navigation between format options using arrow keys
    await userEvent.keyboard("{ArrowRight}");
    // After arrow right, a format option should still have focus (exact option may vary)
    const xlsxButton = screen.getByRole("radio", { name: ".png" });
    expect(xlsxButton).toHaveFocus();

    // Esc should close the popover
    await userEvent.keyboard("{Esc}");
    expect(screen.queryByText("Download results")).not.toBeInTheDocument();
  });
});

describe("DashCardMenu.shouldRender", () => {
  const dashboard = createMockDashboard();
  const metadata = createMockMetadataFromState(
    createMockState({
      entities: createMockEntitiesState({
        databases: [createSampleDatabase()],
        questions: [TEST_CARD],
      }),
    }),
  );
  const question = new Question(TEST_CARD, metadata);

  it("should render when the question is editable", () => {
    expect(
      DashCardMenu.shouldRender({
        question,
        dashboard,
        result: TEST_RESULT_ERROR,
        canEdit: true,
      }),
    ).toBe(true);
  });

  it("should not render when the edit link is hidden and results cannot be downloaded", () => {
    expect(
      DashCardMenu.shouldRender({
        question,
        dashboard,
        dashcardMenu: { withEditLink: false },
        result: TEST_RESULT_ERROR,
        canEdit: true,
      }),
    ).toBe(false);
  });

  describe("custom content", () => {
    const customItemsMenu: DashboardCardMenu = {
      customItems: [
        { iconName: "pencil", label: "Custom", onClick: jest.fn() },
      ],
    };
    const resultWithoutDownloadPermission = createMockDataset({
      data: { download_perms: DataPermissionValue.NONE },
    });

    beforeEach(() => {
      mockSettings({
        "token-features": createMockTokenFeatures({
          advanced_permissions: true,
        }),
      });
      setupEnterpriseOnlyPlugin("feature_level_permissions");
    });

    afterEach(() => {
      reinitialize();
    });

    it("should render custom items for a user who can edit, with a failed query and a hidden edit link", () => {
      expect(
        DashCardMenu.shouldRender({
          question,
          dashboard,
          dashcardMenu: { ...customItemsMenu, withEditLink: false },
          result: TEST_RESULT_ERROR,
          canEdit: true,
        }),
      ).toBe(true);
    });

    it("should render custom items for a user who can neither edit nor download", () => {
      expect(
        DashCardMenu.shouldRender({
          question,
          dashboard,
          dashcardMenu: customItemsMenu,
          result: resultWithoutDownloadPermission,
          canEdit: false,
        }),
      ).toBe(true);
    });

    it("should not render custom items for a user who cannot edit when the query failed", () => {
      expect(
        DashCardMenu.shouldRender({
          question,
          dashboard,
          dashcardMenu: customItemsMenu,
          result: TEST_RESULT_ERROR,
          canEdit: false,
        }),
      ).toBe(false);
    });

    it("should render a menu function for a user who can neither edit nor download", () => {
      expect(
        DashCardMenu.shouldRender({
          question,
          dashboard,
          dashcardMenu: () => null,
          result: resultWithoutDownloadPermission,
          canEdit: false,
        }),
      ).toBe(true);
    });
  });

  it("should not render when editing is disabled and results cannot be downloaded (#64333)", () => {
    expect(
      DashCardMenu.shouldRender({
        question,
        dashboard,
        result: TEST_RESULT_ERROR,
        canEdit: false,
      }),
    ).toBe(false);
  });

  it("should render when editing is disabled but underlying questions can be opened", () => {
    expect(
      DashCardMenu.shouldRender({
        question,
        dashboard,
        result: TEST_RESULT_ERROR,
        canEdit: false,
        openUnderlyingQuestionItems: [<div key="question" />],
      }),
    ).toBe(true);
  });

  it("should not render when there are no underlying questions to open", () => {
    expect(
      DashCardMenu.shouldRender({
        question,
        dashboard,
        result: TEST_RESULT_ERROR,
        canEdit: false,
        openUnderlyingQuestionItems: [],
      }),
    ).toBe(false);
  });
});
