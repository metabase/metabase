import userEvent from "@testing-library/user-event";

import {
  setupCollectionByIdEndpoint,
  setupDatabaseListEndpoint,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import { screen } from "__support__/ui";
import type Question from "metabase-lib/v1/Question";
import type { Dataset } from "metabase-types/api";
import {
  createMockCollection,
  createMockColumn,
  createMockDataset,
} from "metabase-types/api/mocks";

import {
  createRequiredFilterQuestions,
  renderWithSdkQuestionContext,
} from "../SdkQuestion/test-utils";

import {
  SdkQuestionDefaultView,
  type SdkQuestionDefaultViewProps,
} from "./SdkQuestionDefaultView";

interface SetupOpts {
  question: Question;
  originalQuestion?: Question;
  queryResults?: (Dataset | undefined)[];
  props?: SdkQuestionDefaultViewProps;
}

function setup({ question, originalQuestion, queryResults, props }: SetupOpts) {
  renderWithSdkQuestionContext(<SdkQuestionDefaultView {...props} />, {
    context: {
      question,
      originalQuestion,
      queryResults,
      isSaveEnabled: true,
      targetCollection: 1,
      withDownloads: true,
    },
  });
}

describe("SdkQuestionDefaultView required filter", () => {
  it("keeps filter and editor toolbar controls accessible while hiding result-only controls when blocked", async () => {
    const { database, violatedQuestion } = createRequiredFilterQuestions();
    setupCollectionByIdEndpoint({
      collections: [createMockCollection({ id: 1, can_write: true })],
    });
    setupDatabaseListEndpoint([database]);
    setupSearchEndpoints([]);

    setup({
      question: violatedQuestion,
      props: { withChartTypeSelector: true, withEditorButton: true },
    });

    expect(
      await screen.findByText(
        "Add a filter on Created At to run this question",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText(/To run your code/)).not.toBeInTheDocument();

    expect(
      screen.getByTestId("interactive-question-result-toolbar"),
    ).toBeInTheDocument();
    expect(screen.getByTestId("filter-dropdown-button")).toBeInTheDocument();
    expect(screen.getByTestId("notebook-button")).toBeInTheDocument();

    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("chart-type-selector-button"),
    ).not.toBeInTheDocument();
    expect(screen.queryByTestId("viz-settings-button")).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("question-download-widget-button"),
    ).not.toBeInTheDocument();

    await userEvent.click(screen.getByTestId("notebook-button"));
    expect(
      await screen.findByRole("button", { name: "Back" }),
    ).toHaveTextContent("Back to visualization");
  });

  it("hides stale results and result-only toolbar controls when switching to a table that needs a filter", async () => {
    const { database, violatedQuestion } = createRequiredFilterQuestions();
    setupCollectionByIdEndpoint({
      collections: [createMockCollection({ id: 1, can_write: true })],
    });
    setupDatabaseListEndpoint([database]);
    setupSearchEndpoints([]);

    const staleResult = createMockDataset({
      data: {
        cols: [createMockColumn({ name: "STALE_COL", display_name: "Stale" })],
        rows: [["stale-row-value"]],
      },
    });

    setup({
      question: violatedQuestion,
      queryResults: [staleResult],
      props: { withChartTypeSelector: true, withEditorButton: true },
    });

    expect(
      await screen.findByText(
        "Add a filter on Created At to run this question",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText("stale-row-value")).not.toBeInTheDocument();
    expect(screen.getByTestId("filter-dropdown-button")).toBeInTheDocument();
    expect(screen.getByTestId("notebook-button")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("chart-type-selector-button"),
    ).not.toBeInTheDocument();
    expect(screen.queryByTestId("viz-settings-button")).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("question-download-widget-button"),
    ).not.toBeInTheDocument();
  });
});
