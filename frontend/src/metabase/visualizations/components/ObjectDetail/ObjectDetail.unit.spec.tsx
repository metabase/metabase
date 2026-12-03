import { fireEvent, renderWithProviders, screen } from "__support__/ui";
import { waitForRequestsToSettle } from "__support__/utils";
import {
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import { ObjectDetail } from "./ObjectDetail";

const data = createMockDatasetData({
  cols: [createMockColumn({ name: "name", base_type: "type/Text" })],
  rows: [["First account"], ["Second account"]],
});

const props = {
  settings: {},
  isDashboard: false,
  onVisualizationClick: undefined,
  visualizationIsClickable: () => false,
};

describe("ObjectDetail", () => {
  it("never commits an empty record when the selected index no longer exists", async () => {
    const { container, rerender } = renderWithProviders(
      <ObjectDetail {...props} data={data} />,
    );
    await waitForRequestsToSettle();
    fireEvent.click(screen.getByRole("button", { name: "Next page" }));
    expect(screen.getByText("Second account")).toBeVisible();

    const insertedText: string[] = [];
    const observer = new MutationObserver((records) => {
      for (const record of records) {
        for (const node of record.addedNodes) {
          insertedText.push(node.textContent ?? "");
        }
      }
    });
    observer.observe(container, { childList: true, subtree: true });
    try {
      rerender(
        <ObjectDetail
          {...props}
          data={{ ...data, rows: [["Remaining account"]] }}
        />,
      );
      await waitForRequestsToSettle();
      expect(screen.getByText("Remaining account")).toBeVisible();
      expect(insertedText.join(" ")).not.toContain("No details found");
    } finally {
      observer.disconnect();
    }
  });
});
