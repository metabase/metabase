import { render, screen } from "__support__/ui";

import { MeasuredSkeleton } from "./MeasuredSkeleton";
import { mockLayout, placeText, restoreLayout } from "./test-utils";

const setup = () =>
  render(
    <MeasuredSkeleton>
      <p>Revenue by month</p>
      <p>Total orders</p>
      <button>Sample action</button>
    </MeasuredSkeleton>,
  );

describe("MeasuredSkeleton", () => {
  beforeEach(() => {
    mockLayout();
  });

  afterEach(() => {
    restoreLayout();
  });

  it("announces a loading region", () => {
    setup();

    expect(screen.getByRole("status")).toHaveTextContent("Loading...");
    expect(screen.getByTestId("loading-indicator")).toHaveAttribute(
      "aria-busy",
      "true",
    );
  });

  it("keeps the sample out of reach of assistive tech and the keyboard", () => {
    setup();

    expect(screen.queryByRole("button")).not.toBeInTheDocument();
    expect(screen.getByText("Sample action").parentElement).toHaveAttribute(
      "inert",
    );
  });

  it("draws a bone for each run of sample text it measures", () => {
    placeText("Revenue by month", { left: 0, top: 0, width: 120, height: 16 });
    placeText("Total orders", { left: 0, top: 24, width: 90, height: 16 });

    setup();

    expect(screen.getAllByTestId("skeleton-bone")).toHaveLength(2);
  });

  it("draws nothing for a sample that isn't laid out", () => {
    setup();

    expect(screen.queryByTestId("skeleton-bone")).not.toBeInTheDocument();
  });
});
