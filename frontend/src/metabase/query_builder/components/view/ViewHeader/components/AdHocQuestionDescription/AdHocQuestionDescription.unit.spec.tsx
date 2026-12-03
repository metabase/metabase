import userEvent from "@testing-library/user-event";

import { createMockMetadata } from "__support__/metadata";
import { renderWithProviders, screen } from "__support__/ui";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import { createMockCard } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { AdHocQuestionDescription } from "./AdHocQuestionDescription";

function createQuestion() {
  const metadata = createMockMetadata({ databases: [createSampleDatabase()] });
  const datasetQuery = Lib.createTestJsQuery(
    createMetadataProvider({ metadata }),
    {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          aggregations: [{ type: "operator", operator: "count", args: [] }],
        },
      ],
    },
  );
  return new Question(
    createMockCard({ dataset_query: datasetQuery }),
    metadata,
  );
}

describe("AdHocQuestionDescription", () => {
  it("lets keyboard users activate the question title when it is actionable", async () => {
    const onClick = jest.fn<void, []>();
    renderWithProviders(
      <AdHocQuestionDescription
        question={createQuestion()}
        onClick={onClick}
      />,
    );

    await userEvent.tab();
    expect(screen.getByRole("button", { name: /count/i })).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(onClick).toHaveBeenCalledTimes(1);
  });

  it("renders a plain description when there is no action", () => {
    renderWithProviders(
      <AdHocQuestionDescription question={createQuestion()} />,
    );

    expect(screen.getByText(/count/i)).toBeVisible();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });
});
