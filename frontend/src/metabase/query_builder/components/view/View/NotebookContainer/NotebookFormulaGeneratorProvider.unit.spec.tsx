import userEvent from "@testing-library/user-event";
import { useState } from "react";

import {
  setupGenerateCustomExpressionEndpoint,
  setupUserMetabotPermissionsEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { useFormulaGenerator } from "metabase/querying/notebook/components/FormulaGeneratorProvider";
import { createMockUserMetabotPermissions } from "metabase-types/api/mocks";

import { NotebookFormulaGeneratorProvider } from "./NotebookFormulaGeneratorProvider";

function FormulaGeneratorConsumer() {
  const generator = useFormulaGenerator();
  const [expression, setExpression] = useState<string | null>(null);

  const handleGenerate = async () => {
    const result = await generator?.generate(
      {
        mode: "expression",
        prompt: "add tax to the subtotal",
        columns: [{ name: "[Subtotal]", type: "number" }],
        database_id: 1,
      },
      new AbortController().signal,
    );
    if (result?.status === "generated") {
      setExpression(result.expression);
    }
  };

  return (
    <div>
      <div>{`Access: ${generator?.access}`}</div>
      <button onClick={handleGenerate}>Generate</button>
      {expression !== null && <div>{`Generated: ${expression}`}</div>}
    </div>
  );
}

function setup() {
  setupUserMetabotPermissionsEndpoint(
    createMockUserMetabotPermissions({ "metabot-nlq": "yes" }),
  );
  setupGenerateCustomExpressionEndpoint({
    expression: "[Subtotal] + [Tax]",
    name: "Total",
  });
  const onNotebookRender = jest.fn<void, []>();

  function Notebook() {
    onNotebookRender();
    return <FormulaGeneratorConsumer />;
  }

  renderWithProviders(
    <NotebookFormulaGeneratorProvider>
      <Notebook />
    </NotebookFormulaGeneratorProvider>,
    {
      storeInitialState: createMockState({
        settings: mockSettings({
          "metabot-enabled?": true,
          "llm-metabot-configured?": true,
          "llm-mini-model-configured?": true,
        }),
      }),
    },
  );

  return { onNotebookRender };
}

describe("NotebookFormulaGeneratorProvider", () => {
  it("generates a formula without rendering the notebook again", async () => {
    const { onNotebookRender } = setup();
    expect(await screen.findByText("Access: available")).toBeInTheDocument();
    const notebookRenderCount = onNotebookRender.mock.calls.length;

    await userEvent.click(screen.getByRole("button", { name: "Generate" }));

    expect(
      await screen.findByText("Generated: [Subtotal] + [Tax]"),
    ).toBeInTheDocument();
    expect(onNotebookRender).toHaveBeenCalledTimes(notebookRenderCount);
  });
});
