import userEvent from "@testing-library/user-event";
import { useState } from "react";

import { renderWithProviders, screen, waitFor } from "__support__/ui";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";

import { ExpressionWidget, useExpressionWidgetChunk } from "./lazy";

let mockChunkIsAvailable = false;
jest.mock("./ExpressionWidget", () => {
  if (!mockChunkIsAvailable) {
    throw new Error("Expression editor chunk is unavailable");
  }
  return { ExpressionWidget: () => <div>Expression editor loaded</div> };
});

function ExpressionControl() {
  const canOpen = useExpressionWidgetChunk();
  const [isOpen, setIsOpen] = useState(false);

  return (
    <>
      <button disabled={!canOpen} onClick={() => setIsOpen(true)}>
        Open expression editor
      </button>
      {isOpen && (
        <ExpressionWidget
          query={Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY)}
          stageIndex={0}
          availableColumns={[]}
        />
      )}
    </>
  );
}

it("allows a foreground retry after a failed expression editor preload", async () => {
  renderWithProviders(<ExpressionControl />);
  const trigger = screen.getByRole("button", {
    name: "Open expression editor",
  });
  expect(trigger).toBeDisabled();

  await waitFor(() => expect(trigger).toBeEnabled());
  mockChunkIsAvailable = true;
  await userEvent.click(trigger);
  expect(await screen.findByText("Expression editor loaded")).toBeVisible();
});
