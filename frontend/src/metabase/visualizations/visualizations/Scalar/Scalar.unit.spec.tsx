import userEvent from "@testing-library/user-event";
import type { ComponentProps } from "react";

import {
  fireEvent,
  mockTextOverflow,
  render,
  renderWithProviders,
  screen,
  within,
} from "__support__/ui";
import { QuestionChartSettings } from "metabase/visualizations/components/ChartSettings";
import { registerVisualizations } from "metabase/visualizations/register";
import type { DatasetColumn, RowValue, Series } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDataset,
  createMockDatasetData,
  createMockSingleSeries,
} from "metabase-types/api/mocks";

import { Scalar } from "./Scalar";

const series = (value: number | null = 1.23) =>
  // Unjustified type cast. FIXME
  [
    {
      card: createMockCard({ display: "scalar" }),
      data: { rows: [[value]], cols: [createMockColumn({ name: "count" })] },
    },
  ] as Series;

// Unjustified type cast. FIXME
const mockedProps = {} as ComponentProps<typeof Scalar>;

const settings = {
  "scalar.field": "count",
  "card.title": "Scalar Title",
  column: () => ({ column: { base_type: "type/Integer" } }),
};

describe("Scalar", () => {
  it("shouldn't render compact when the value fits the card", () => {
    render(
      <Scalar
        {...mockedProps}
        series={series(12345.6)}
        rawSeries={series(12345.6)}
        settings={settings}
        visualizationIsClickable={() => false}
        width={230}
      />,
    );
    expect(screen.getByText("12,345.6")).toBeInTheDocument();
  });

  it("should render compact when the value doesn't fit the card", () => {
    render(
      <Scalar
        {...mockedProps}
        series={series(12345.6)}
        rawSeries={series(12345.6)}
        settings={settings}
        visualizationIsClickable={() => false}
        width={80}
      />,
    );
    expect(screen.getByText("12.3k")).toBeInTheDocument();
  });

  it.each([82, 126, 170, 214])(
    "should keep the title visible on a short card of width %s (#84334)",
    async (width) => {
      render(
        <Scalar
          {...mockedProps}
          showTitle
          series={series(12345.6)}
          rawSeries={series(12345.6)}
          settings={settings}
          visualizationIsClickable={() => false}
          width={width}
          height={82}
        />,
      );

      expect(screen.getByTestId("scalar-title")).toHaveTextContent(
        "Scalar Title",
      );
      await userEvent.hover(screen.getByTestId("scalar-content"));
      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    },
  );

  it("should navigate to the question when the title is clicked", async () => {
    const onChangeCardAndRun = jest.fn();
    render(
      <Scalar
        {...mockedProps}
        showTitle
        series={series(12345)}
        rawSeries={series(12345)}
        settings={settings}
        visualizationIsClickable={() => false}
        onChangeCardAndRun={onChangeCardAndRun}
        width={230}
        height={150}
      />,
    );

    await userEvent.click(screen.getByText("Scalar Title"));

    expect(onChangeCardAndRun).toHaveBeenCalledWith(
      expect.objectContaining({
        nextCard: expect.objectContaining({ display: "scalar" }),
      }),
    );
  });

  it("should render the real title link from the start so middle-click and copy-link never see a placeholder", () => {
    const getHref = jest.fn(() => "/question/42");
    render(
      <Scalar
        {...mockedProps}
        showTitle
        series={series(12345)}
        rawSeries={series(12345)}
        settings={settings}
        visualizationIsClickable={() => false}
        onChangeCardAndRun={jest.fn()}
        getHref={getHref}
        width={230}
        height={150}
      />,
    );

    const link = screen.getByTestId("legend-label");
    expect(link).toHaveAttribute("href", "/question/42");

    // interactions refresh the href in case it went stale
    fireEvent.mouseDown(link);
    expect(getHref).toHaveBeenCalledTimes(2);
  });

  it("should navigate from a visualizer card with a single underlying question", async () => {
    const onChangeCardAndRun = jest.fn();
    render(
      <Scalar
        {...mockedProps}
        showTitle
        isVisualizerCard
        titleMenuItems={<div>menu item</div>}
        visualizerRawSeries={series(999)}
        series={series(12345)}
        rawSeries={series(12345)}
        settings={settings}
        visualizationIsClickable={() => false}
        onChangeCardAndRun={onChangeCardAndRun}
        width={230}
        height={150}
      />,
    );

    await userEvent.click(screen.getByText("Scalar Title"));

    expect(onChangeCardAndRun).toHaveBeenCalledWith(
      expect.objectContaining({
        nextCard: expect.objectContaining({ display: "scalar" }),
      }),
    );
  });

  it("should not navigate from a visualizer card with several underlying questions", async () => {
    const onChangeCardAndRun = jest.fn();
    render(
      <Scalar
        {...mockedProps}
        showTitle
        isVisualizerCard
        titleMenuItems={[<div key="1" />, <div key="2" />]}
        series={series(12345)}
        rawSeries={series(12345)}
        settings={settings}
        visualizationIsClickable={() => false}
        onChangeCardAndRun={onChangeCardAndRun}
        width={230}
        height={150}
      />,
    );

    await userEvent.click(screen.getByText("Scalar Title"));

    expect(onChangeCardAndRun).not.toHaveBeenCalled();
  });

  describe("title lines", () => {
    interface TitleLinesSetupOpts {
      width: number;
      height: number;
    }

    const setupTitleLines = ({ width, height }: TitleLinesSetupOpts) => {
      renderWithProviders(
        <Scalar
          {...mockedProps}
          showTitle
          series={series(12345)}
          rawSeries={series(12345)}
          settings={settings}
          visualizationIsClickable={() => false}
          width={width}
          height={height}
        />,
      );
      return screen.getByText("Scalar Title");
    };

    it.each([
      { width: 160, height: 120 },
      { width: 345, height: 170 },
      { width: 609, height: 345 },
    ])(
      "should clamp the title at two lines on a $width x $height card",
      (size) => {
        const title = setupTitleLines(size);

        expect(title).toHaveAttribute("data-line-clamp", "true");
        expect(title.style.getPropertyValue("--text-line-clamp")).toBe("2");
      },
    );

    it.each([
      { width: 82, height: 82 },
      { width: 126, height: 82 },
      { width: 400, height: 82 },
    ])(
      "should keep the title on one line on a compact $width x $height card",
      (size) => {
        const title = setupTitleLines(size);

        expect(title).toHaveAttribute("data-truncate", "end");
        expect(title).not.toHaveAttribute("data-line-clamp");
      },
    );
  });

  describe("title and description tooltips", () => {
    interface TooltipSetupOpts {
      width?: number;
      description?: string;
      isEditingDashboard?: boolean;
    }

    const setupTooltips = ({
      width = 230,
      description,
      isEditingDashboard = false,
    }: TooltipSetupOpts = {}) => {
      renderWithProviders(
        <Scalar
          {...mockedProps}
          showTitle
          isDashboard={isEditingDashboard}
          isEditing={isEditingDashboard}
          series={series(12345)}
          rawSeries={series(12345)}
          settings={{ ...settings, "card.description": description }}
          visualizationIsClickable={() => false}
          width={width}
          height={150}
        />,
      );
    };

    afterEach(() => {
      jest.restoreAllMocks();
    });

    it.each([82, 126, 230])(
      "should show the description on card hover at %i pixels wide",
      async (width) => {
        setupTooltips({ width, description: "Scalar description" });

        await userEvent.hover(screen.getByTestId("scalar-root"));

        expect(await screen.findByRole("tooltip")).toHaveTextContent(
          /^Scalar description$/,
        );
      },
    );

    it("should show only the description when hovering a title that fits", async () => {
      setupTooltips({ description: "Scalar description" });

      await userEvent.hover(screen.getByText("Scalar Title"));

      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        /^Scalar description$/,
      );
    });

    it("should show the full title and then the description on card hover when the title is truncated", async () => {
      mockTextOverflow();
      setupTooltips({ description: "Scalar description" });

      await userEvent.hover(screen.getByTestId("scalar-root"));

      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        /^Scalar Title\s*Scalar description$/,
      );
    });

    it("should show only the full title on card hover when a truncated title has no description", async () => {
      mockTextOverflow();
      setupTooltips();

      await userEvent.hover(screen.getByTestId("scalar-root"));

      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        /^Scalar Title$/,
      );
    });

    it("should not show a tooltip when the title fits and has no description", async () => {
      setupTooltips();

      await userEvent.hover(screen.getByText("Scalar Title"));

      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    });

    it.each([82, 126, 230])(
      "should open the description tooltip with keyboard navigation at %i pixels wide",
      async (width) => {
        setupTooltips({ width, description: "Scalar description" });

        await userEvent.tab();

        expect(screen.getByTestId("scalar-root")).toHaveFocus();
        expect(
          await screen.findByText("Scalar description"),
        ).toBeInTheDocument();
      },
    );

    it("should not make the card a tab stop without a description", async () => {
      setupTooltips();

      await userEvent.tab();

      expect(screen.getByTestId("scalar-root")).not.toHaveFocus();
    });

    it("should not show the description while editing a dashboard", async () => {
      setupTooltips({
        description: "Scalar description",
        isEditingDashboard: true,
      });

      await userEvent.hover(screen.getByTestId("scalar-root"));

      expect(screen.queryByText("Scalar description")).not.toBeInTheDocument();
    });
  });

  it("should render null", () => {
    render(
      <Scalar
        {...mockedProps}
        isDashboard // displays title
        showTitle
        series={series(null)}
        rawSeries={series(null)}
        settings={settings}
        visualizationIsClickable={() => false}
      />,
    );
    expect(screen.getByText("null")).toBeInTheDocument();
  });

  describe("values wider than the card", () => {
    const TOKEN = "0d79f0c276571a3c7fd2b5b6db30c1a9";
    const textSeries = () =>
      // Unjustified type cast. FIXME
      [
        {
          card: createMockCard({ display: "scalar" }),
          data: {
            rows: [[TOKEN]],
            cols: [createMockColumn({ name: "count", base_type: "type/Text" })],
          },
        },
      ] as Series;

    afterEach(() => {
      jest.restoreAllMocks();
    });

    it("should show the full value in a tooltip when the value is truncated", async () => {
      mockTextOverflow();
      renderWithProviders(
        <Scalar
          {...mockedProps}
          series={textSeries()}
          rawSeries={textSeries()}
          settings={settings}
          visualizationIsClickable={() => false}
          width={230}
        />,
      );

      await userEvent.hover(screen.getByTestId("scalar-value"));

      expect(
        within(await screen.findByRole("tooltip")).getByText(TOKEN),
      ).toBeInTheDocument();
    });

    it("should not show a tooltip for a value that fits", async () => {
      renderWithProviders(
        <Scalar
          {...mockedProps}
          series={textSeries()}
          rawSeries={textSeries()}
          settings={settings}
          visualizationIsClickable={() => false}
          width={230}
        />,
      );

      await userEvent.hover(screen.getByTestId("scalar-value"));

      expect(screen.queryByRole("tooltip")).not.toBeInTheDocument();
    });
  });

  it("lets Unicode subscript descenders render past the line box (metabase#72443)", () => {
    render(
      <Scalar
        {...mockedProps}
        series={series(344)}
        rawSeries={series(344)}
        settings={settings}
        visualizationIsClickable={() => false}
        width={230}
      />,
    );
    expect(screen.getByTestId("scalar-container")).toHaveStyle({
      overflowY: "visible",
    });
  });

  it("should call onVisualizationClick with the clicked element when clickable", async () => {
    const onVisualizationClick = jest.fn();
    render(
      <Scalar
        {...mockedProps}
        series={series(12345)}
        rawSeries={series(12345)}
        settings={settings}
        visualizationIsClickable={() => true}
        onVisualizationClick={onVisualizationClick}
        width={230}
      />,
    );

    await userEvent.click(screen.getByText("12,345"));

    expect(onVisualizationClick).toHaveBeenCalledWith(
      expect.objectContaining({
        value: 12345,
        column: expect.objectContaining({ name: "count" }),
        element: expect.any(HTMLElement),
      }),
    );
  });

  it("should fall back to the first column when scalar.field matches no column", () => {
    render(
      <Scalar
        {...mockedProps}
        series={series(12345)}
        rawSeries={series(12345)}
        settings={{ ...settings, "scalar.field": "not-a-column" }}
        visualizationIsClickable={() => false}
        width={230}
      />,
    );

    expect(screen.getByText("12,345")).toBeInTheDocument();
  });
});

describe("Scalar value font size (#85061)", () => {
  const LONG_SUFFIX = " active users this quarter";
  const NUMBER_COLUMN = createMockColumn({
    name: "count",
    base_type: "type/Integer",
  });
  const TEXT_COLUMN = createMockColumn({
    name: "count",
    base_type: "type/Text",
  });

  interface SetupOpts {
    column: DatasetColumn;
    value: RowValue;
    suffix?: string;
  }

  const getValueFontSize = ({ column, value, suffix }: SetupOpts) => {
    const rawSeries = [
      createMockSingleSeries(
        { display: "scalar" },
        { data: createMockDatasetData({ rows: [[value]], cols: [column] }) },
      ),
    ];
    const { unmount } = render(
      <Scalar
        {...mockedProps}
        series={rawSeries}
        rawSeries={rawSeries}
        settings={{ ...settings, column: () => ({ suffix }) }}
        visualizationIsClickable={() => false}
        width={230}
        height={150}
      />,
    );
    const { fontSize } = screen.getByTestId("scalar-value").style;
    unmount();
    return fontSize;
  };

  it("keeps the card font size for a number with a long suffix", () => {
    expect(
      getValueFontSize({
        column: NUMBER_COLUMN,
        value: 12345,
        suffix: LONG_SUFFIX,
      }),
    ).toBe(getValueFontSize({ column: NUMBER_COLUMN, value: 12345 }));
  });

  it("shrinks the font size for a long text value", () => {
    expect(
      getValueFontSize({
        column: TEXT_COLUMN,
        value: `12,345${LONG_SUFFIX}`,
      }),
    ).not.toBe(getValueFontSize({ column: NUMBER_COLUMN, value: 12345 }));
  });
});

describe("scalar viz settings", () => {
  beforeAll(() => {
    registerVisualizations();
  });

  it("should render the field to show input in the formatting section if there are 2 or more columns", async () => {
    const series = [
      createMockSingleSeries(
        createMockCard({ display: "scalar" }),
        createMockDataset({
          data: createMockDatasetData({
            cols: [
              createMockColumn({
                display_name: "FOO",
                source: "native",
                name: "FOO",
              }),
              createMockColumn({
                display_name: "BAR",
                source: "native",
                name: "BAR",
              }),
            ],
          }),
        }),
      ),
    ];
    renderWithProviders(<QuestionChartSettings series={series} />);

    expect(
      await screen.findByRole("tab", { name: "Formatting" }),
    ).toHaveAttribute("aria-selected", "true");
    expect(await screen.findByText("Field to show")).toBeInTheDocument();

    const getFieldSelect = async () =>
      await within(
        await screen.findByTestId("chart-settings-widget-scalar.field"),
      ).findByRole("textbox");

    expect(await getFieldSelect()).toHaveDisplayValue("FOO");
    await userEvent.click(await getFieldSelect());

    expect(await screen.findByRole("listbox")).toHaveTextContent("FOO");
    expect(await screen.findByRole("listbox")).toHaveTextContent("BAR");
  });

  it("should not render the field to show input in the formatting section if there is only 1 columns", async () => {
    const series = [
      createMockSingleSeries(
        createMockCard({ display: "scalar" }),
        createMockDataset({
          data: createMockDatasetData({
            cols: [
              createMockColumn({
                display_name: "BAR",
                source: "native",
                name: "BAR",
              }),
            ],
          }),
        }),
      ),
    ];
    renderWithProviders(<QuestionChartSettings series={series} />);

    expect(
      await screen.findByRole("tab", { name: "Formatting" }),
    ).toHaveAttribute("aria-selected", "true");

    expect(
      screen.queryByTestId("chart-settings-widget-scalar.field"),
    ).not.toBeInTheDocument();
  });
});
