import fetchMock from "fetch-mock";

import { setupAdhocQueryEndpoint } from "__support__/server-mocks";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { HEADER_HEIGHT, ROW_HEIGHT } from "metabase/data-grid/constants";
import { getQuestionSteps } from "metabase/querying/notebook/utils/steps";
import { getRequiredFilterState } from "metabase/querying/required-filter";
import {
  BEFORE_RULE,
  createRequiredFilterFixture,
} from "metabase/querying/required-filter/test-utils";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import type { Table } from "metabase-types/api";
import { createMockCard, createMockDataset } from "metabase-types/api/mocks";

import { NotebookProvider } from "../../Notebook/context";

import {
  NotebookStepPreview,
  VisualizationPreview,
} from "./NotebookStepPreview";

const PREVIEW_BORDERS_HEIGHT = 2;

describe("VisualizationPreview", () => {
  it.each([{ rowCount: 1 }, { rowCount: 10 }])(
    "should fit header and $rowCount rows without vertical scroll (metabase#83327)",
    ({ rowCount }) => {
      const rows = Array.from({ length: rowCount }, (_, index) => [index]);
      renderWithProviders(
        <VisualizationPreview
          rawSeries={null}
          result={createMockDataset({ data: { rows } })}
          error={null}
        />,
      );
      const { height } = screen.getByTestId("visualization-root").style;
      expect(parseFloat(height)).toBeGreaterThanOrEqual(
        HEADER_HEIGHT + rowCount * ROW_HEIGHT + PREVIEW_BORDERS_HEIGHT,
      );
    },
  );

  it("should render an error message when an error occurs (metabase#40724)", () => {
    renderWithProviders(
      <VisualizationPreview
        rawSeries={null}
        result={null}
        error={{ status: 0 }}
      />,
    );
    expect(screen.getByText("Could not fetch preview")).toBeInTheDocument();
  });

  it("should render a custom error message when an error occurs (metabase#40724)", () => {
    const message = "This is a custom message";
    renderWithProviders(
      <VisualizationPreview
        rawSeries={null}
        result={null}
        error={{ message }}
      />,
    );
    expect(screen.getByText(message)).toBeInTheDocument();
  });

  it("should render an error message when an error is passed from the results (metabase#40724)", () => {
    const message = "This is a custom message";
    renderWithProviders(
      <VisualizationPreview
        rawSeries={null}
        result={createMockDataset({ error: message })}
        error={null}
      />,
    );
    expect(screen.getByText(message)).toBeInTheDocument();
  });
});

type SetupOpts = {
  stepType: "data" | "filter";
  ordersOpts?: Partial<Table>;
  preExistingCardId?: number;
};

function setupRequiredFilterPreview({
  stepType,
  ordersOpts,
  preExistingCardId,
}: SetupOpts) {
  const { database, metadata, tableQuery, defaultedQuery } =
    createRequiredFilterFixture(ordersOpts);
  let question: Question;
  let originalQuestion: Question | null = null;

  if (preExistingCardId !== undefined) {
    originalQuestion = new Question(
      createMockCard({
        id: preExistingCardId,
        created_at: BEFORE_RULE,
        dataset_query: Lib.toJsQuery(tableQuery),
      }),
      metadata,
    );
    question = originalQuestion;
  } else {
    question = new Question(
      createMockCard({ id: undefined }),
      metadata,
    ).setQuery(defaultedQuery);
  }

  const steps = getQuestionSteps(question, undefined, {});
  const step = checkNotNull(steps.find((s) => s.type === stepType));
  setupAdhocQueryEndpoint(createMockDataset());

  renderWithProviders(
    <NotebookProvider
      requiredFilter={getRequiredFilterState(question, originalQuestion)}
      editedQuestionId={preExistingCardId}
    >
      <NotebookStepPreview step={step} onClose={jest.fn<void, []>()} />
    </NotebookProvider>,
    {
      storeInitialState: {
        entities: createMockEntitiesState({ databases: [database] }),
      },
    },
  );
}

describe("NotebookStepPreview required filters", () => {
  it("blocks previewing the Data step when the table has a required filter default, without calling /api/dataset", () => {
    setupRequiredFilterPreview({ stepType: "data" });

    expect(screen.getByText("This table needs a filter")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Queries on Orders need a filter on Created At. Preview the Filter step or a later step instead.",
      ),
    ).toBeInTheDocument();
    expect(fetchMock.callHistory.calls("path:/api/dataset")).toHaveLength(0);
  });

  it("allows previewing the Filter step when the required filter is satisfied", async () => {
    setupRequiredFilterPreview({ stepType: "filter" });

    await waitFor(() => {
      expect(fetchMock.callHistory.calls("path:/api/dataset")).toHaveLength(1);
    });
    expect(
      screen.queryByText("This table needs a filter"),
    ).not.toBeInTheDocument();
  });

  it("blocks previewing a step when the required filter has no default value", () => {
    setupRequiredFilterPreview({
      stepType: "data",
      ordersOpts: { required_filter_default: null },
    });

    expect(
      screen.getByText(
        "Queries on Orders need a filter on Created At. Add a filter on Created At to preview this step.",
      ),
    ).toBeInTheDocument();
    expect(fetchMock.callHistory.calls("path:/api/dataset")).toHaveLength(0);
  });

  it("preserves exemptions for pre-existing saved questions when previewing the Data step", async () => {
    setupRequiredFilterPreview({ stepType: "data", preExistingCardId: 42 });

    await waitFor(() => {
      expect(fetchMock.callHistory.calls("path:/api/dataset")).toHaveLength(1);
    });
    const [call] = fetchMock.callHistory.calls("path:/api/dataset");
    expect(new URL(call.url).searchParams.get("question-id")).toBe("42");
  });
});
