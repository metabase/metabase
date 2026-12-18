import { createMockMetadata } from "__support__/metadata";
import { createMockDashboardState, createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card, DashboardCard } from "metabase-types/api";
import {
  createMockActionDashboardCard,
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockHeadingDashboardCard,
  createMockLinkDashboardCard,
  createMockProductAnalysis,
  createMockSingleSeries,
  createMockTextDashboardCard,
} from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { DashCardActionsPanel } from "./DashCardActionsPanel";

registerVisualizations();

const metadata = createMockMetadata({ databases: [createSampleDatabase()] });
const provider = createMetadataProvider({ metadata });

interface SetupOpts {
  dashcard: DashboardCard;
  question?: Question | null;
  onEditVisualization?: () => void;
}

function setup({ dashcard, question = null, onEditVisualization }: SetupOpts) {
  const dashboard = createMockDashboard({ dashcards: [dashcard] });

  renderWithProviders(
    <DashCardActionsPanel
      series={[
        {
          ...createMockSingleSeries({ display: dashcard.card.display }),
          isSlow: false,
          isUsuallyFast: false,
        },
      ]}
      dashcard={dashcard}
      question={question}
      isLoading={false}
      isPreviewing={false}
      hasError={false}
      isTrashedOnRemove={false}
      onDuplicate={jest.fn()}
      onRemove={jest.fn()}
      onReplaceCard={jest.fn()}
      onReplaceAllDashCardVisualizationSettings={jest.fn()}
      onUpdateVisualizationSettings={jest.fn()}
      showClickBehaviorSidebar={jest.fn()}
      onPreviewToggle={jest.fn()}
      onLeftEdge={false}
      onMouseDown={jest.fn()}
      onAddParameter={jest.fn()}
      onEditVisualization={onEditVisualization}
    />,
    {
      storeInitialState: createMockState({
        dashboard: createMockDashboardState({
          dashboardId: dashboard.id,
          dashboards: {
            [dashboard.id]: { ...dashboard, dashcards: [dashcard.id] },
          },
          dashcards: { [dashcard.id]: dashcard },
        }),
      }),
    },
  );
}

describe("DashCardActionsPanel", () => {
  describe("click behavior action", () => {
    it("should be available for question cards", () => {
      setup({
        dashcard: createMockDashboardCard({
          card: createMockCard({ display: "line" }),
        }),
      });

      expect(screen.getByLabelText("Duplicate")).toBeInTheDocument();
      expect(screen.getByLabelText("Click behavior")).toBeInTheDocument();
    });

    it.each([
      ["text", createMockTextDashboardCard()],
      ["heading", createMockHeadingDashboardCard()],
      ["action", createMockActionDashboardCard()],
      ["link", createMockLinkDashboardCard()],
      [
        "object detail",
        createMockDashboardCard({
          card: createMockCard({ display: "object" }),
        }),
      ],
    ])("should not be available for %s cards", (_, dashcard) => {
      setup({ dashcard });

      expect(screen.getByLabelText("Duplicate")).toBeInTheDocument();
      expect(screen.queryByLabelText("Click behavior")).not.toBeInTheDocument();
    });
  });

  describe("product analysis cards", () => {
    function createCard(opts: Partial<Card>) {
      return createMockCard({
        display: "line",
        can_write: true,
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(provider, {
            stages: [{ source: { type: "table", id: ORDERS_ID } }],
          }),
        ),
        ...opts,
      });
    }

    function setupCard(card: Card) {
      setup({
        dashcard: createMockDashboardCard({ card }),
        question: new Question(card, metadata),
        onEditVisualization: jest.fn(),
      });
    }

    it("should offer filters and the visualizer for a question", () => {
      setupCard(createCard({ type: "question" }));

      expect(screen.getByLabelText("Add a filter")).toBeInTheDocument();
      expect(
        screen.getByLabelText("Visualize another way"),
      ).toBeInTheDocument();
    });

    it("should offer chart settings instead of filters and the visualizer for an analysis", () => {
      setupCard(
        createCard({
          type: "product-analysis",
          product_analysis: createMockProductAnalysis(),
        }),
      );

      expect(screen.queryByLabelText("Add a filter")).not.toBeInTheDocument();
      expect(
        screen.queryByLabelText("Visualize another way"),
      ).not.toBeInTheDocument();
      expect(
        screen.getByLabelText("Show visualization options"),
      ).toBeInTheDocument();
      expect(screen.getByLabelText("Click behavior")).toBeInTheDocument();
    });
  });
});
