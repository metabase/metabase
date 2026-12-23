import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupMockIntersectionObserver } from "__support__/intersection-observer";
import {
  setupCommentEndpoints,
  setupForbiddenCardEndpoints,
  setupLastDownloadFormatEndpoints,
  setupPublicDocumentCardQueryEndpoint,
  setupPublicDocumentEndpoints,
  setupPublicDocumentErrorEndpoint,
  setupTimelinesEndpoints,
} from "__support__/server-mocks";
import type { MockResponse } from "__support__/server-mocks/types";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  getScrollIntoViewMock,
  mockGetBoundingClientRect,
  queryIcon,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import * as embeddingConfig from "metabase/embedding/config";
import { resetExpandedSections } from "metabase/rich_text_editing/tiptap/extensions/CollapsibleSection/expanded-sections";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import { registerVisualizations } from "metabase/visualizations/register";
import type { Card, Dataset, DocumentContent } from "metabase-types/api";
import {
  createMockCard,
  createMockDataset,
  createMockDatasetData,
  createMockDatetimeColumn,
  createMockDocument,
  createMockDocumentContent,
  createMockGoalSourceResults,
  createMockNumericColumn,
  createMockTimeline,
  createMockTimelineEvent,
} from "metabase-types/api/mocks";
import { createMockComment } from "metabase-types/api/mocks/comment";

import { PublicDocument } from "./PublicDocument";

registerVisualizations();

const PUBLIC_UUID = "f7e6d5c4-b3a2-4190-8877-665544332211";
const DOCUMENT_ID = 1;
const PARAGRAPH_TEXT = "This is a test paragraph";
const METABOT_PROMPT = "Some metabot prompt";
const CARD = createMockCard({ id: 42, name: "Orders" });

const TEXT_WITH_METABOT_CONTENT = createMockDocumentContent({
  content: [
    {
      type: "paragraph",
      attrs: { _id: "1" },
      content: [{ type: "text", text: PARAGRAPH_TEXT }],
    },
    {
      type: "metabot",
      content: [{ type: "text", text: METABOT_PROMPT }],
    },
  ],
});

const CARD_CONTENT = createMockDocumentContent({
  content: [
    {
      type: "paragraph",
      attrs: { _id: "1" },
      content: [{ type: "text", text: PARAGRAPH_TEXT }],
    },
    {
      type: "resizeNode",
      attrs: { height: 400, minHeight: 280 },
      content: [
        {
          type: "cardEmbed",
          attrs: { id: CARD.id, name: null, _id: "2" },
        },
      ],
    },
  ],
});

const HIDDEN_HEADING_TEXT = "Hidden heading";

const NEW_BLOCKS_CONTENT = createMockDocumentContent({
  content: [
    { type: "tableOfContents", attrs: { _id: "toc" } },
    {
      type: "heading",
      attrs: { level: 1, _id: "heading-1" },
      content: [{ type: "text", text: "First heading" }],
    },
    {
      type: "callout",
      attrs: { variant: "warning", _id: "callout" },
      content: [
        {
          type: "paragraph",
          attrs: { _id: "callout-text" },
          content: [{ type: "text", text: "Callout text" }],
        },
      ],
    },
    {
      type: "collapsibleSection",
      attrs: { _id: "section" },
      content: [
        {
          type: "collapsibleSummary",
          content: [{ type: "text", text: "Section summary" }],
        },
        {
          type: "heading",
          attrs: { level: 2, _id: "heading-2" },
          content: [{ type: "text", text: HIDDEN_HEADING_TEXT }],
        },
      ],
    },
  ],
});

const NO_HEADINGS_CONTENT = createMockDocumentContent({
  content: [
    { type: "tableOfContents", attrs: { _id: "toc" } },
    {
      type: "paragraph",
      attrs: { _id: "1" },
      content: [{ type: "text", text: PARAGRAPH_TEXT }],
    },
  ],
});

const TIMELINE_ID = 10;

const RELEASES = createMockTimeline({
  id: TIMELINE_ID,
  name: "Releases",
  events: [
    createMockTimelineEvent({
      id: 100,
      timeline_id: TIMELINE_ID,
      name: "RC1",
      timestamp: "2027-10-20T00:00:00Z",
    }),
  ],
});

// same id as CARD, so CARD_CONTENT embeds it
const TIME_SERIES_CARD = createMockCard({
  id: CARD.id,
  name: "Orders by month",
  display: "line",
  visualization_settings: {
    "timeline.selected_timeline_ids": [TIMELINE_ID],
  },
});

const TIME_SERIES_DATASET = createMockDataset({
  data: createMockDatasetData({
    cols: [
      createMockDatetimeColumn({
        name: "CREATED_AT",
        display_name: "Created At: Month",
        unit: "month",
      }),
      createMockNumericColumn({ name: "count", display_name: "Count" }),
    ],
    rows: [
      ["2027-08-01T00:00:00Z", 1],
      ["2027-09-01T00:00:00Z", 2],
      ["2027-10-01T00:00:00Z", 3],
      ["2027-11-01T00:00:00Z", 4],
      ["2027-12-01T00:00:00Z", 5],
    ],
  }),
});

// public routes send `/api/timeline` requests to `/api/public/timeline`, so match any prefix
const TIMELINE_API_PATH = /^\/api\/([a-z_]+\/)?timeline/;

const getTimelineRequests = () =>
  fetchMock.callHistory
    .calls()
    .map((call) => call.url)
    .filter((url) => TIMELINE_API_PATH.test(new URL(url).pathname));

interface SetupOpts {
  content: DocumentContent;
  hideEmbedBranding?: boolean;
  card?: Card;
  dataset?: MockResponse<Dataset>;
}

const setup = ({
  content,
  hideEmbedBranding = false,
  card = CARD,
  dataset = createMockDataset(),
}: SetupOpts) => {
  setupPublicDocumentEndpoints(
    PUBLIC_UUID,
    createMockDocument({
      id: DOCUMENT_ID,
      name: "Public Document",
      document: content,
      cards: { [card.id]: card },
    }),
  );
  setupPublicDocumentCardQueryEndpoint(PUBLIC_UUID, card.id, dataset);
  // Gives the absence checks something to hide. The public route never requests comments; the
  // comment UI only shows if it rendered `DocumentHeader`, or `DocumentBlockShell` with a current
  // document set, as the authenticated editor does
  setupCommentEndpoints(
    [
      createMockComment({
        target_type: "document",
        target_id: DOCUMENT_ID,
        child_target_id: "1",
      }),
    ],
    { target_type: "document", target_id: DOCUMENT_ID },
  );
  // Card embeds also call the authenticated card endpoints, which fail for public viewers
  setupForbiddenCardEndpoints(CARD.id);
  setupLastDownloadFormatEndpoints();

  renderWithProviders(
    <Route path="/public/document/:uuid" element={<PublicDocument />} />,
    {
      mode: "public",
      withRouter: true,
      initialRoute: `/public/document/${PUBLIC_UUID}`,
      storeInitialState: createMockState({
        settings: mockSettings({
          "hide-embed-branding?": hideEmbedBranding,
          "metabot-enabled?": false,
        }),
      }),
    },
  );
};

const getDocumentContent = () => screen.findByTestId("document-content");

describe("PublicDocument", () => {
  const { setIntersecting, setAllIntersecting } =
    setupMockIntersectionObserver();

  it("renders the document read-only, without comments, the header menu or metabot controls", async () => {
    setup({ content: TEXT_WITH_METABOT_CONTENT });

    const documentContent = await getDocumentContent();
    expect(
      await within(documentContent).findByText(PARAGRAPH_TEXT),
    ).toBeInTheDocument();
    // Block menus, such as the comments button, only render for blocks in the viewport
    setAllIntersecting(true);

    expect(within(documentContent).getByRole("textbox")).toHaveAttribute(
      "contenteditable",
      "false",
    );
    expect(
      screen.queryByRole("button", { name: "More options" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "Comments" }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "Show all comments" }),
    ).not.toBeInTheDocument();

    const metabotPrompt = within(documentContent).getByText(METABOT_PROMPT);
    expect(
      within(documentContent).queryByRole("button"),
    ).not.toBeInTheDocument();

    await userEvent.type(metabotPrompt, "a");
    expect(
      within(documentContent).getByText(METABOT_PROMPT),
    ).toBeInTheDocument();
  });

  it("only offers 'Download results' in the card menu", async () => {
    setup({ content: CARD_CONTENT });

    expect(
      await within(await getDocumentContent()).findByTestId("card-embed-title"),
    ).toHaveTextContent("Orders");
    setIntersecting(true);

    await userEvent.click(
      await within(await getDocumentContent()).findByRole("button", {
        name: "ellipsis",
      }),
    );

    const menu = await screen.findByRole("menu");
    expect(within(menu).getAllByRole("menuitem")).toHaveLength(1);

    await userEvent.click(
      within(menu).getByRole("menuitem", { name: "Download results" }),
    );

    expect(await screen.findByText(".csv")).toBeInTheDocument();
    expect(screen.getByText(".xlsx")).toBeInTheDocument();
    expect(screen.getByText(".json")).toBeInTheDocument();
    expect(screen.getByTestId("download-results-button")).toBeInTheDocument();
  });

  it("fetches the goal source results of a card from its public goal values route, next to its query", async () => {
    const goalValuesPath = `path:/api/public/document/${PUBLIC_UUID}/card/${CARD.id}/goal-values`;
    fetchMock.get(goalValuesPath, createMockGoalSourceResults({ value: 250 }));
    const datasetResponse = defer<Dataset>();
    setup({
      content: CARD_CONTENT,
      card: createMockCard({
        id: CARD.id,
        name: "Orders",
        display: "progress",
        visualization_settings: {
          "progress.goal": { type: "card", id: 9, column: "goal" },
        },
      }),
      dataset: () => datasetResponse.promise,
    });
    expect(
      await within(await getDocumentContent()).findByTestId("card-embed-title"),
    ).toHaveTextContent("Orders");
    setIntersecting(true);

    // the card query is still running
    await waitFor(() =>
      expect(fetchMock.callHistory.calls(goalValuesPath)).toHaveLength(1),
    );
    datasetResponse.resolve(
      createMockDataset({
        data: createMockDatasetData({
          cols: [createMockNumericColumn({ name: "count" })],
          rows: [[50]],
        }),
      }),
    );

    expect(
      await within(await getDocumentContent()).findByText("Goal 250"),
    ).toBeInTheDocument();
    expect(fetchMock.callHistory.calls(goalValuesPath)).toHaveLength(1);
    expect(
      fetchMock.callHistory.calls("path:/api/dynamic-goal/values"),
    ).toHaveLength(0);
  });

  it("shows the 'Powered by Metabase' link when embed branding is not hidden", async () => {
    setup({ content: CARD_CONTENT });

    expect(
      await within(await getDocumentContent()).findByText(PARAGRAPH_TEXT),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Powered by Metabase" }),
    ).toHaveAttribute(
      "href",
      expect.stringContaining("https://www.metabase.com?"),
    );
  });

  it("hides the 'Powered by Metabase' link when embed branding is hidden", async () => {
    setup({ content: CARD_CONTENT, hideEmbedBranding: true });

    expect(
      await within(await getDocumentContent()).findByText(PARAGRAPH_TEXT),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: "Powered by Metabase" }),
    ).not.toBeInTheDocument();
  });

  describe("callout, collapsible section and table of contents", () => {
    beforeEach(() => {
      localStorage.clear();
      resetExpandedSections();
    });

    it("shows a callout with its type and no control to change it", async () => {
      setup({ content: NEW_BLOCKS_CONTENT });

      const callout = await within(await getDocumentContent()).findByTestId(
        "document-callout",
      );
      expect(within(callout).getByText("Callout text")).toBeInTheDocument();
      expect(callout).toHaveAttribute("data-variant", "warning");
      expect(within(callout).getByLabelText("Warning")).toBeInTheDocument();
      expect(
        within(callout).queryByRole("button", { name: "Change callout type" }),
      ).not.toBeInTheDocument();
    });

    it("lets the reader expand and collapse a section", async () => {
      setup({ content: NEW_BLOCKS_CONTENT });
      const section = await within(await getDocumentContent()).findByTestId(
        "document-collapsible-section",
      );

      expect(within(section).getByText("Section summary")).toBeInTheDocument();
      expect(section).toHaveAttribute("data-open", "false");

      await userEvent.click(
        within(section).getByRole("button", { name: "Expand section" }),
      );
      expect(section).toHaveAttribute("data-open", "true");

      await userEvent.click(
        within(section).getByRole("button", { name: "Collapse section" }),
      );
      expect(section).toHaveAttribute("data-open", "false");
    });

    it("lists the headings in the table of contents and goes to a heading in a collapsed section", async () => {
      setup({ content: NEW_BLOCKS_CONTENT });
      const documentContent = await getDocumentContent();
      const tableOfContents = await within(documentContent).findByRole(
        "navigation",
        { name: "Table of contents" },
      );

      expect(
        within(tableOfContents)
          .getAllByRole("link")
          .map((link) => link.textContent),
      ).toEqual(["First heading", HIDDEN_HEADING_TEXT]);
      expect(
        within(tableOfContents).getByRole("link", { name: "First heading" }),
      ).toHaveAttribute("href", "#heading-1");

      const scrollIntoView = jest.mocked(getScrollIntoViewMock());
      scrollIntoView.mockClear();
      await userEvent.click(
        within(tableOfContents).getByRole("link", {
          name: HIDDEN_HEADING_TEXT,
        }),
      );

      expect(
        within(documentContent).getByTestId("document-collapsible-section"),
      ).toHaveAttribute("data-open", "true");
      await waitFor(() => expect(scrollIntoView).toHaveBeenCalledTimes(1));
      expect(scrollIntoView.mock.contexts[0]).toHaveTextContent(
        HIDDEN_HEADING_TEXT,
      );
    });

    it("shows a placeholder in the table of contents of a document with no headings", async () => {
      setup({ content: NO_HEADINGS_CONTENT });

      const tableOfContents = await within(
        await getDocumentContent(),
      ).findByRole("navigation", { name: "Table of contents" });
      expect(
        within(tableOfContents).getByText("This document has no headings."),
      ).toBeInTheDocument();
      expect(
        within(tableOfContents).queryByRole("link"),
      ).not.toBeInTheDocument();
    });
  });

  it.each([404, 400])(
    "shows the error page when the public document request fails with %s",
    async (status) => {
      setupPublicDocumentErrorEndpoint(PUBLIC_UUID, { status });

      const { store } = renderWithProviders(
        <Route path="/public/document/:uuid" element={<PublicDocument />} />,
        {
          mode: "public",
          withRouter: true,
          initialRoute: `/public/document/${PUBLIC_UUID}`,
        },
      );

      await waitFor(() =>
        expect(store.getState().app.errorPage).toMatchObject({ status }),
      );
      expect(screen.queryByTestId("document-content")).not.toBeInTheDocument();
    },
  );

  describe("timeline events", () => {
    const setupTimeSeriesDocument = () => {
      mockGetBoundingClientRect({ width: 800, height: 400 });
      // requests the document must not make; answered so that making one would show the event
      setupTimelinesEndpoints([RELEASES]);
      fetchMock.get("path:/api/public/timeline", [RELEASES]);
      setup({
        content: CARD_CONTENT,
        card: TIME_SERIES_CARD,
        dataset: TIME_SERIES_DATASET,
      });
    };

    // cards render their chart once they scroll into view
    const showCard = async () => {
      expect(
        await within(await getDocumentContent()).findByTestId(
          "card-embed-title",
        ),
      ).toHaveTextContent(TIME_SERIES_CARD.name);
      setAllIntersecting(true);
    };

    afterEach(() => {
      jest.restoreAllMocks();
    });

    it("does not show or request the events of a chart", async () => {
      jest.spyOn(embeddingConfig, "isPublicEmbedding").mockReturnValue(true);
      setupTimeSeriesDocument();
      await showCard();

      // the chart redraws its axis labels and detaches the found node, so only wait for it
      await within(await getDocumentContent()).findByText("Created At: Month");
      await act(async () => {
        await fetchMock.callHistory.flush();
      });

      expect(
        screen.queryByTestId("timeline-event-chip"),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Events" }),
      ).not.toBeInTheDocument();
      expect(queryIcon("calendar")).not.toBeInTheDocument();
      expect(getTimelineRequests()).toEqual([]);
    });

    // the fixture can show the event: only the public surface keeps it off the chart
    it("shows the saved events of the same chart when the surface allows loading them", async () => {
      setupTimeSeriesDocument();
      await showCard();

      expect(
        await screen.findByRole("button", { name: "RC1" }),
      ).toBeInTheDocument();
      expect(getTimelineRequests()).toHaveLength(1);
    });
  });
});
