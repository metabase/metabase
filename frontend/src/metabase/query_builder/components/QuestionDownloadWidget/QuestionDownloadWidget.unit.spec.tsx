import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { createMockMetadataFromState } from "__support__/metadata";
import {
  setupCardQueryDownloadEndpoint,
  setupLastDownloadFormatEndpoints,
  setupStatefulSettingsEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { QuestionDownloadWidget } from "metabase/common/components/QuestionDownloadWidget";
import { settingsApi } from "metabase/settings";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card, Dataset } from "metabase-types/api";
import {
  createMockCard,
  createMockDataset,
  createMockSettings,
} from "metabase-types/api/mocks";

registerVisualizations();

const TEST_CARD = createMockCard({
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
  ),
});

const TEST_RESULT = createMockDataset();

interface SetupOpts {
  card?: Card;
  result?: Dataset;
  settings?: Record<string, unknown>;
}

const setup = ({
  card = TEST_CARD,
  result = TEST_RESULT,
  settings = { "enable-pivoted-exports": true },
}: SetupOpts = {}) => {
  const onDownload = jest.fn();

  const state = createMockState({
    entities: createMockEntitiesState({
      questions: [card],
    }),
    settings: mockSettings(settings),
  });

  const metadata = createMockMetadataFromState(state);
  const question = new Question(card, metadata);

  setupCardQueryDownloadEndpoint(card, "json");
  setupLastDownloadFormatEndpoints();

  const { store } = renderWithProviders(
    <QuestionDownloadWidget
      question={question}
      result={result}
      onDownload={onDownload}
    />,
    {
      storeInitialState: state,
    },
  );

  return { onDownload, store };
};

describe("QuestionDownloadWidget", () => {
  it("should display download options", async () => {
    setup();

    expect(screen.getByText(/csv/)).toBeInTheDocument();
    expect(screen.getByText(/xlsx/)).toBeInTheDocument();
    expect(screen.getByText(/json/)).toBeInTheDocument();
  });

  it("should suggest PNG downloads for compatible visualizations", async () => {
    setup({ card: { ...TEST_CARD, display: "line" } });
    expect(screen.getByText(/png/)).toBeInTheDocument();
  });

  it("should not suggest PNG downloads for incompatible visualizations", async () => {
    setup({ card: { ...TEST_CARD, display: "table" } });
    expect(screen.queryByText(/png/)).not.toBeInTheDocument();
  });

  it("should trigger download on click", async () => {
    const { onDownload } = setup();
    await userEvent.click(screen.getByText(/csv/));
    await userEvent.click(await screen.findByTestId("download-results-button"));
    expect(onDownload).toHaveBeenCalledWith({
      type: "csv",
      enableFormatting: true,
      enablePivot: false,
    });
  });

  it.each(["csv", "json", "xlsx"])(
    "should trigger unformatted download for %s format",
    async (format) => {
      const { onDownload } = setup();

      await userEvent.click(screen.getByLabelText(`.${format}`));
      await userEvent.click(screen.getByLabelText("Keep the data formatted"));
      expect(
        screen.getByText("E.g. 2024-09-06 or 187.50, like in the database"),
      ).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Keep the data pivoted"),
      ).not.toBeInTheDocument();
      await userEvent.click(
        await screen.findByTestId("download-results-button"),
      );

      expect(onDownload).toHaveBeenCalledWith({
        type: format,
        enableFormatting: false,
        enablePivot: false,
      });
    },
  );

  it.each(["csv", "json", "xlsx"])(
    "should trigger formatted download for %s format",
    async (format) => {
      const { onDownload } = setup();

      await userEvent.click(screen.getByLabelText(`.${format}`));
      expect(
        screen.getByText("E.g. September 6, 2024 or $187.50, like in Metabase"),
      ).toBeInTheDocument();
      expect(
        screen.queryByLabelText("Keep the data pivoted"),
      ).not.toBeInTheDocument();
      await userEvent.click(
        await screen.findByTestId("download-results-button"),
      );

      expect(onDownload).toHaveBeenCalledWith({
        type: format,
        enableFormatting: true,
        enablePivot: false,
      });
    },
  );

  it("should not trigger unformatted download for png format", async () => {
    const format = "png";
    const { onDownload } = setup({ card: { ...TEST_CARD, display: "line" } });

    await userEvent.click(screen.getByLabelText(`.${format}`));
    expect(
      screen.queryByLabelText(`Keep the data formatted`),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByLabelText("Keep the data pivoted"),
    ).not.toBeInTheDocument();
    await userEvent.click(await screen.findByTestId("download-results-button"));

    expect(onDownload).toHaveBeenCalledWith({
      type: format,
      enableFormatting: true,
      enablePivot: false,
    });
  });

  it.each(["csv", "xlsx"])(
    "allows configure pivoting for %s format",
    async (format) => {
      const { onDownload } = setup({
        card: {
          ...TEST_CARD,
          display: "pivot",
        },
      });

      await userEvent.click(screen.getByLabelText(`.${format}`));
      await userEvent.click(screen.getByLabelText(`Keep the data formatted`));
      await userEvent.click(
        await screen.findByTestId("download-results-button"),
      );

      expect(onDownload).toHaveBeenCalledWith({
        type: format,
        enableFormatting: false,
        enablePivot: true,
      });
    },
  );

  it("should hide 'Keep the data pivoted' option when enable-pivoted-exports setting is false", async () => {
    setup({
      card: { ...TEST_CARD, display: "pivot" },
      settings: { "enable-pivoted-exports": false },
    });

    await userEvent.click(screen.getByLabelText(".csv"));
    expect(
      screen.queryByLabelText("Keep the data pivoted"),
    ).not.toBeInTheDocument();
  });

  describe("pivoted xlsx export hint (metabase#14750)", () => {
    const HINT_TEXT =
      "Trying to pivot this data in Excel? You should download the raw data instead.";
    const PIVOT_CARD = { ...TEST_CARD, display: "pivot" as const };

    it("shows the hint for a pivoted xlsx export, and dismisses it for the user", async () => {
      const settingsStore = setupStatefulSettingsEndpoints(
        createMockSettings({ "enable-pivoted-exports": true }),
      );
      const { store } = setup({ card: PIVOT_CARD });
      // The app loads the settings at startup
      await store.dispatch(
        settingsApi.endpoints.getSessionProperties.initiate(),
      );

      expect(screen.queryByText(HINT_TEXT)).not.toBeInTheDocument();
      await userEvent.click(screen.getByLabelText(".xlsx"));
      expect(screen.getByText(HINT_TEXT)).toBeInTheDocument();
      expect(
        screen.getByRole("link", { name: "Read the docs" }),
      ).toHaveAttribute(
        "href",
        "https://www.metabase.com/docs/latest/questions/exporting-results?utm_source=product&utm_medium=docs&utm_campaign=exports&utm_content=pivot_excel_banner&source_plan=oss#exporting-pivot-tables",
      );

      await userEvent.click(screen.getByLabelText("Close hint"));
      // The setting is saved after a debounce, then the hint hides
      await waitFor(() =>
        expect(settingsStore["dismissed-excel-pivot-exports-banner"]).toBe(
          true,
        ),
      );
      await waitFor(() =>
        expect(screen.queryByText(HINT_TEXT)).not.toBeInTheDocument(),
      );
      expect(screen.getByTestId("download-results-button")).toBeInTheDocument();
    });

    it("does not show the hint once the user has dismissed it", async () => {
      setup({
        card: PIVOT_CARD,
        settings: {
          "enable-pivoted-exports": true,
          "dismissed-excel-pivot-exports-banner": true,
        },
      });

      await userEvent.click(screen.getByLabelText(".xlsx"));
      expect(screen.getByLabelText(".xlsx")).toBeChecked();
      expect(screen.queryByText(HINT_TEXT)).not.toBeInTheDocument();
    });
  });

  describe("format preference persistence", () => {
    const putCalls = () =>
      fetchMock.callHistory.calls(
        "path:/api/user-key-value/namespace/last_download_format/key/download_format_preference",
        { method: "PUT" },
      );

    it("does not persist when downloading with the format that is already saved", async () => {
      // setup() has the server already storing csv, also the preselected format.
      const { onDownload } = setup();

      await userEvent.click(
        await screen.findByTestId("download-results-button"),
      );

      await waitFor(() => expect(onDownload).toHaveBeenCalled());
      expect(putCalls()).toHaveLength(0);
    });

    it("persists once when downloading with a changed format, even repeatedly", async () => {
      const { onDownload } = setup();

      await userEvent.click(screen.getByLabelText(".json"));
      await userEvent.click(
        await screen.findByTestId("download-results-button"),
      );
      await userEvent.click(screen.getByTestId("download-results-button"));

      await waitFor(() => expect(onDownload).toHaveBeenCalledTimes(2));
      expect(putCalls()).toHaveLength(1);
    });

    it("persists each new format the user exports with", async () => {
      setup();

      await userEvent.click(screen.getByLabelText(".xlsx"));
      await userEvent.click(
        await screen.findByTestId("download-results-button"),
      );
      await waitFor(() => expect(putCalls()).toHaveLength(1));

      await userEvent.click(screen.getByLabelText(".json"));
      await userEvent.click(screen.getByTestId("download-results-button"));

      await waitFor(() => expect(putCalls()).toHaveLength(2));
    });
  });

  it("should show maximum download size text only for xlsx format when results are truncated", async () => {
    const truncatedResult = createMockDataset({
      data: {
        rows: [],
        cols: [],
        rows_truncated: 1000000,
      },
    });

    setup({ result: truncatedResult });

    // Initially on csv format - should not show the text
    expect(
      screen.queryByText(/maximum download size is 1 million rows/),
    ).not.toBeInTheDocument();

    // Switch to xlsx format - should show the text
    await userEvent.click(screen.getByLabelText(".xlsx"));
    expect(
      screen.getByText(/maximum download size is 1 million rows/),
    ).toBeInTheDocument();

    // Switch back to csv format - should hide the text
    await userEvent.click(screen.getByLabelText(".csv"));
    expect(
      screen.queryByText(/maximum download size is 1 million rows/),
    ).not.toBeInTheDocument();
  });
});
