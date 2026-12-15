import { renderWithProviders, screen } from "__support__/ui";
import { HEADER_HEIGHT, ROW_HEIGHT } from "metabase/data-grid/constants";
import { createMockDataset } from "metabase-types/api/mocks";

import { VisualizationPreview } from "./NotebookStepPreview";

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
