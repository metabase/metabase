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

describe("NotebookStepPreview required filters", () => {
  it("preserves exemptions for pre-existing saved questions when previewing the Data step", async () => {
    const { database, metadata, tableQuery } = createRequiredFilterFixture();
    const savedQuestion = new Question(
      createMockCard({
        id: 42,
        created_at: BEFORE_RULE,
        dataset_query: Lib.toJsQuery(tableQuery),
      }),
      metadata,
    );
    const dataStep = checkNotNull(
      getQuestionSteps(savedQuestion, undefined, {}).find(
        (step) => step.type === "data",
      ),
    );
    setupAdhocQueryEndpoint(createMockDataset());

    renderWithProviders(
      <NotebookProvider
        requiredFilter={getRequiredFilterState(savedQuestion, savedQuestion)}
        editedQuestionId={42}
      >
        <NotebookStepPreview step={dataStep} onClose={jest.fn<void, []>()} />
      </NotebookProvider>,
      {
        storeInitialState: {
          entities: createMockEntitiesState({ databases: [database] }),
        },
      },
    );

    await waitFor(() => {
      expect(fetchMock.callHistory.calls("path:/api/dataset")).toHaveLength(1);
    });
    const [call] = fetchMock.callHistory.calls("path:/api/dataset");
    expect(new URL(call.url).searchParams.get("question-id")).toBe("42");
  });
});
