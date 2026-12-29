import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { setupJestCanvasMock } from "jest-canvas-mock";

import { callMockEvent } from "__support__/events";
import { getPillTexts, pickColumnAndOperator } from "__support__/filter-bar";
import {
  setupCardQueryMetadataEndpoint,
  setupCardsEndpoints,
  setupFieldValuesEndpoint,
} from "__support__/server-mocks";
import {
  act,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import { mockGetBoundingClientRect } from "__support__/utils";
import * as Analytics from "metabase/analytics";
import { serializeCardForUrl } from "metabase/common/utils/card";
import { setPendingMetabotCard } from "metabase/redux/query-builder";
import * as Urls from "metabase/urls";
import { registerVisualizations } from "metabase/visualizations/register";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockDataset,
  createMockDatasetData,
  createMockUnsavedCard,
} from "metabase-types/api/mocks";
import {
  PRODUCTS_ID,
  PRODUCT_CATEGORY_VALUES,
  createProductsCategoryDatasetColumn,
  createProductsIdDatasetColumn,
  createProductsTitleDatasetColumn,
  createProductsVendorDatasetColumn,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { updateUrl } from "../actions/url";

import {
  TEST_DB,
  TEST_MODEL_CARD,
  TEST_MODEL_CARD_SLUG,
  TEST_MODEL_DATASET,
  TEST_NATIVE_CARD,
  TEST_STRUCTURED_CARD,
  TEST_UNSAVED_NATIVE_CARD,
  TEST_UNSAVED_STRUCTURED_CARD,
  revertNotebookQueryChange,
  setup,
  triggerMetadataChange,
  triggerNativeQueryChange,
  triggerNotebookQueryChange,
  triggerVisualizationQueryChange,
  waitForNativeQueryEditorReady,
  waitForSaveChangesToBeDisabled,
  waitForSaveChangesToBeEnabled,
  waitForSaveToBeEnabled,
} from "./test-utils";

registerVisualizations();

describe("QueryBuilder - unsaved changes warning", () => {
  const scrollBy = HTMLElement.prototype.scrollBy;

  mockGetBoundingClientRect();

  beforeEach(() => {
    HTMLElement.prototype.scrollBy = jest.fn();
  });

  afterEach(() => {
    HTMLElement.prototype.scrollBy = scrollBy;
    delete window.overrideIsWithinIframe;

    jest.resetAllMocks();
    setupJestCanvasMock();
  });

  describe("editing models", () => {
    describe("editing as notebook question", () => {
      it("does not show custom warning modal after editing model-based question via notebook editor and saving it", async () => {
        const { router } = await setup({
          card: TEST_MODEL_CARD,
          initialRoute: `/model/${TEST_MODEL_CARD.id}/notebook`,
        });

        await triggerNotebookQueryChange();
        await waitForSaveToBeEnabled();

        await userEvent.click(screen.getByText("Save"));
        await userEvent.click(
          within(screen.getByTestId("save-question-modal")).getByText("Save"),
        );

        await waitFor(() => {
          expect(
            screen.queryByTestId("save-question-modal"),
          ).not.toBeInTheDocument();
        });

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();

        act(() => {
          router.navigate("/redirect");
        });

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();
      });
    });

    describe("editing queries", () => {
      it("shows custom warning modal when leaving edited query via SPA navigation", async () => {
        const { router } = await setup({
          card: TEST_MODEL_CARD,
          initialRoute: `/model/${TEST_MODEL_CARD.id}/query`,
        });

        await triggerNotebookQueryChange();
        await waitForSaveChangesToBeEnabled();

        act(() => {
          router.navigate("/redirect");
        });

        expect(screen.getByTestId("leave-confirmation")).toBeInTheDocument();
      });

      it("does not show custom warning modal when leaving unedited query via SPA navigation", async () => {
        const { router } = await setup({
          card: TEST_MODEL_CARD,
          initialRoute: `/model/${TEST_MODEL_CARD.id}/query`,
        });

        await triggerNotebookQueryChange();
        await waitForSaveChangesToBeEnabled();

        await revertNotebookQueryChange();
        await waitForSaveChangesToBeDisabled();

        act(() => {
          router.navigate("/redirect");
        });

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();
      });

      it("shows custom warning modal when leaving edited query via Cancel button", async () => {
        await setup({
          card: TEST_MODEL_CARD,
          initialRoute: `/model/${TEST_MODEL_CARD.id}/query`,
        });

        await triggerNotebookQueryChange();
        await waitForSaveChangesToBeEnabled();

        await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

        expect(screen.getByTestId("leave-confirmation")).toBeInTheDocument();
      });

      it("does not show custom warning modal when leaving unedited query via Cancel button", async () => {
        await setup({
          card: TEST_MODEL_CARD,
          initialRoute: `/model/${TEST_MODEL_CARD.id}/query`,
        });

        await triggerNotebookQueryChange();
        await waitForSaveChangesToBeEnabled();

        await revertNotebookQueryChange();
        await waitForSaveChangesToBeDisabled();

        await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();
      });

      it("does not show custom warning modal when saving edited query", async () => {
        const { router } = await setup({
          card: TEST_MODEL_CARD,
          initialRoute: "/",
        });

        act(() => {
          router.navigate(`/model/${TEST_MODEL_CARD.id}/query`);
        });
        await waitForLoaderToBeRemoved();

        await triggerNotebookQueryChange();
        await waitForSaveChangesToBeEnabled();

        await userEvent.click(
          screen.getByRole("button", { name: "Save changes" }),
        );

        await waitFor(() => {
          expect(router.location.pathname).toEqual(
            `/model/${TEST_MODEL_CARD_SLUG}`,
          );
        });

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();

        act(() => {
          router.navigate("/redirect");
        });

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();
      });
    });

    describe("editing metadata", () => {
      it("shows custom warning modal when leaving edited metadata via SPA navigation", async () => {
        const { router } = await setup({
          card: TEST_MODEL_CARD,
          dataset: TEST_MODEL_DATASET,
          initialRoute: `/model/${TEST_MODEL_CARD.id}/columns`,
        });

        await triggerMetadataChange();
        await waitForSaveChangesToBeEnabled();

        act(() => {
          router.navigate("/redirect");
        });

        expect(screen.getByTestId("leave-confirmation")).toBeInTheDocument();
      });

      it("does not show custom warning modal when leaving unedited metadata via SPA navigation", async () => {
        const { router } = await setup({
          card: TEST_MODEL_CARD,
          dataset: TEST_MODEL_DATASET,
          initialRoute: `/model/${TEST_MODEL_CARD.id}/columns`,
        });

        act(() => {
          router.navigate("/redirect");
        });

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();
      });

      it("does not show custom warning modal when leaving with no changes via Cancel button", async () => {
        await setup({
          card: TEST_MODEL_CARD,
          dataset: TEST_MODEL_DATASET,
          initialRoute: `/model/${TEST_MODEL_CARD.id}/columns`,
        });

        await waitForLoaderToBeRemoved();

        await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();
      });

      it("shows custom warning modal when leaving with unsaved changes via Cancel button", async () => {
        await setup({
          card: TEST_MODEL_CARD,
          dataset: TEST_MODEL_DATASET,
          initialRoute: `/model/${TEST_MODEL_CARD.id}/columns`,
        });

        await triggerMetadataChange();
        await waitForSaveChangesToBeEnabled();

        await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

        expect(screen.getByTestId("leave-confirmation")).toBeInTheDocument();
      });

      it("does not show custom warning modal when saving edited metadata", async () => {
        const { router } = await setup({
          card: TEST_MODEL_CARD,
          dataset: TEST_MODEL_DATASET,
          initialRoute: "/",
        });

        act(() => {
          router.navigate(`/model/${TEST_MODEL_CARD.id}/query`);
        });
        await waitForLoaderToBeRemoved();

        /**
         * When initialRoute is `/model/${TEST_MODEL_CARD.id}/columns`,
         * the QueryBuilder gets incompletely initialized.
         * This seems to affect only tests.
         */
        await userEvent.click(await screen.findByText("Columns"));

        await triggerMetadataChange();
        await waitForSaveChangesToBeEnabled();

        await userEvent.click(
          screen.getByRole("button", { name: "Save changes" }),
        );

        await waitFor(() => {
          expect(router.location.pathname).toEqual(
            `/model/${TEST_MODEL_CARD_SLUG}`,
          );
        });

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();

        act(() => {
          router.navigate("/redirect");
        });

        expect(
          screen.queryByTestId("leave-confirmation"),
        ).not.toBeInTheDocument();
      });
    });

    it("does not show custom warning modal when navigating between tabs with unsaved changes", async () => {
      await setup({
        card: TEST_MODEL_CARD,
        dataset: TEST_MODEL_DATASET,
        initialRoute: `/model/${TEST_MODEL_CARD.id}/query`,
      });

      await triggerNotebookQueryChange();
      await waitForSaveChangesToBeEnabled();

      await userEvent.click(screen.getByTestId("editor-tabs-columns-name"));

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();

      await triggerMetadataChange();
      await waitForSaveChangesToBeEnabled();

      await userEvent.click(screen.getByTestId("editor-tabs-query-name"));

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    describe("leaving via the browser back button (metabase#32037)", () => {
      // A 1x1 result would switch the model to a scalar and make it dirty
      afterEach(() => {
        window.history.replaceState(null, "", "/");
      });

      const MODEL_DATASET = createMockDataset({
        ...TEST_MODEL_DATASET,
        data: { ...TEST_MODEL_DATASET.data, rows: [["1"], ["2"]] },
        row_count: 2,
      });

      it("discards unsaved query changes and returns to the model", async () => {
        const { router } = await setup({
          card: TEST_MODEL_CARD,
          dataset: MODEL_DATASET,
          initialRoute: `/model/${TEST_MODEL_CARD.id}`,
          syncWindowLocation: true,
        });
        const modelPathname = router.location.pathname;

        await openQuestionActionsItem("Edit query definition");
        await waitForSaveChangesToBeDisabled();

        await userEvent.click(
          within(await screen.findByTestId("action-buttons")).getByLabelText(
            "filter icon",
          ),
        );
        const popover = await screen.findByRole("dialog");
        await userEvent.click(within(popover).getByText("ID"));
        await userEvent.type(
          within(popover).getByPlaceholderText("Enter an ID"),
          "1",
        );
        await userEvent.click(
          within(popover).getByRole("button", { name: "Add filter" }),
        );
        await waitForSaveChangesToBeEnabled();

        act(() => router.back());

        await assertDiscardingChanges(router, modelPathname);
      });

      it("discards unsaved metadata changes and returns to the model", async () => {
        const { router } = await setup({
          card: TEST_MODEL_CARD,
          dataset: MODEL_DATASET,
          initialRoute: `/model/${TEST_MODEL_CARD.id}`,
          syncWindowLocation: true,
        });
        const modelPathname = router.location.pathname;

        await openQuestionActionsItem("Edit metadata");
        await waitForSaveChangesToBeDisabled();

        const description = await screen.findByLabelText("Description");
        await userEvent.type(description, "123");
        await userEvent.tab();
        await waitForSaveChangesToBeEnabled();

        act(() => router.back());

        await assertDiscardingChanges(router, modelPathname);
      });
    });

    it("does not show custom warning modal when editing & visualizing the model back and forth (metabase#35000)", async () => {
      await setup({
        card: TEST_MODEL_CARD,
        initialRoute: `/model/${TEST_MODEL_CARD.id}/notebook`,
      });

      await triggerNotebookQueryChange();
      await waitForSaveToBeEnabled();

      await userEvent.click(screen.getByText("Visualize"));
      await waitForLoaderToBeRemoved();

      await userEvent.click(screen.getByTestId("notebook-button"));

      await waitFor(() => {
        expect(screen.getByText("Visualize")).toBeInTheDocument();
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });
  });

  describe("creating native questions", () => {
    it("shows custom warning modal when leaving creating non-empty question via SPA navigation", async () => {
      const { router } = await setup({
        card: null,
        initialRoute: "/",
      });

      await userEvent.click(screen.getByText("New"));
      await userEvent.click(
        within(await screen.findByRole("menu")).getByText("SQL query"),
      );
      await waitForLoaderToBeRemoved();

      await triggerNativeQueryChange();
      await waitForSaveToBeEnabled();

      act(() => {
        router.navigate("/redirect");
      });

      expect(screen.getByTestId("leave-confirmation")).toBeInTheDocument();
    });

    it("does not show custom warning modal when leaving creating empty question via SPA navigation", async () => {
      const { router } = await setup({
        card: null,
        initialRoute: "/",
      });

      await userEvent.click(screen.getByText("New"));
      await userEvent.click(
        within(await screen.findByRole("menu")).getByText("SQL query"),
      );
      await waitForLoaderToBeRemoved();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal when running new question", async () => {
      await setup({
        card: null,
        initialRoute: "/",
      });

      await userEvent.click(screen.getByText("New"));
      await userEvent.click(
        within(await screen.findByRole("menu")).getByText("SQL query"),
      );
      await waitForLoaderToBeRemoved();

      await userEvent.click(
        within(screen.getByTestId("query-builder-main")).getByTestId(
          "run-button",
        ),
      );

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal when saving new question", async () => {
      const { router } = await setup({
        card: null,
        initialRoute: "/",
      });
      setupCardsEndpoints([TEST_NATIVE_CARD]);
      setupCardQueryMetadataEndpoint(
        TEST_NATIVE_CARD,
        createMockCardQueryMetadata({
          databases: [TEST_DB],
        }),
      );

      await userEvent.click(screen.getByText("New"));
      await userEvent.click(
        within(await screen.findByRole("menu")).getByText("SQL query"),
      );
      await waitForLoaderToBeRemoved();

      await triggerNativeQueryChange();
      await waitForSaveToBeEnabled();

      await userEvent.click(screen.getByText("Save"));

      const saveQuestionModal = screen.getByTestId("save-question-modal");
      await userEvent.type(
        within(saveQuestionModal).getByLabelText("Name"),
        TEST_NATIVE_CARD.name,
      );
      await waitFor(() => {
        expect(
          within(saveQuestionModal).getByLabelText(
            /Where do you want to save this/,
          ),
        ).toHaveTextContent("Our analytics");
      });
      await userEvent.click(within(saveQuestionModal).getByText("Save"));

      await waitFor(() => {
        expect(saveQuestionModal).not.toBeInTheDocument();
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });
  });

  describe("native questions Metabot opened", () => {
    const openMetabotCard = async () => {
      const { router, store } = await setup({ card: null, initialRoute: "/" });
      const url = Urls.generatedEntity({
        type: "card",
        query: { query: TEST_UNSAVED_NATIVE_CARD.dataset_query },
      });

      act(() => {
        store.dispatch(setPendingMetabotCard({ url }));
        router.navigate(url);
      });
      await waitForLoaderToBeRemoved();
      await waitForNativeQueryEditorReady();

      return { router };
    };

    it("does not show custom warning modal when leaving Metabot's query via SPA navigation", async () => {
      const { router } = await openMetabotCard();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("shows custom warning modal when leaving Metabot's query after editing it", async () => {
      const { router } = await openMetabotCard();

      await triggerNativeQueryChange();
      await waitForSaveToBeEnabled();
      act(() => {
        router.navigate("/redirect");
      });

      expect(screen.getByTestId("leave-confirmation")).toBeInTheDocument();
    });
  });

  describe("editing native questions", () => {
    it("shows custom warning modal when leaving edited question via SPA navigation", async () => {
      const { router } = await setup({
        card: TEST_NATIVE_CARD,
        initialRoute: `/question/${TEST_NATIVE_CARD.id}`,
      });

      await triggerNativeQueryChange();
      await waitForSaveToBeEnabled();

      act(() => {
        router.navigate("/redirect");
      });

      expect(screen.getByTestId("leave-confirmation")).toBeInTheDocument();
    });

    it("does not show custom warning modal when leaving edited question via SPA navigation without changing the query", async () => {
      const { router } = await setup({
        card: TEST_NATIVE_CARD,
        initialRoute: `/question/${TEST_NATIVE_CARD.id}`,
      });

      await userEvent.click(
        screen.getByRole("button", { name: "Visualization" }),
      );
      await userEvent.click(screen.getByTestId("more-charts-toggle"));
      await userEvent.click(screen.getByTestId("Detail-button"));
      await waitForSaveToBeEnabled();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal leaving with no changes via SPA navigation", async () => {
      const { router } = await setup({
        card: TEST_NATIVE_CARD,
        initialRoute: `/question/${TEST_NATIVE_CARD.id}`,
      });

      await waitForNativeQueryEditorReady();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal when running edited question", async () => {
      await setup({
        card: TEST_NATIVE_CARD,
        initialRoute: `/question/${TEST_NATIVE_CARD.id}`,
      });

      await triggerNativeQueryChange();
      await waitForSaveToBeEnabled();

      await userEvent.click(
        within(screen.getByTestId("query-builder-main")).getByRole("button", {
          name: "Get Answer",
        }),
      );

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal when saving edited question", async () => {
      const { router } = await setup({
        card: TEST_NATIVE_CARD,
        initialRoute: `/question/${TEST_NATIVE_CARD.id}`,
      });

      await triggerNativeQueryChange();
      await waitForSaveToBeEnabled();

      await userEvent.click(screen.getByText("Save"));

      await userEvent.click(
        within(screen.getByTestId("save-question-modal")).getByText("Save"),
      );

      await waitFor(() => {
        expect(
          screen.queryByTestId("save-question-modal"),
        ).not.toBeInTheDocument();
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal when saving edited question as a new one", async () => {
      const { router } = await setup({
        card: TEST_NATIVE_CARD,
        initialRoute: `/question/${TEST_NATIVE_CARD.id}`,
      });

      await triggerNativeQueryChange();
      await waitForSaveToBeEnabled();

      await userEvent.click(screen.getByText("Save"));

      const saveQuestionModal = screen.getByTestId("save-question-modal");
      await userEvent.click(
        within(saveQuestionModal).getByText("Save as new question"),
      );
      await userEvent.type(
        within(saveQuestionModal).getByPlaceholderText(
          "What is the name of your question?",
        ),
        "New question",
      );
      expect(screen.getByTestId("save-question-modal")).toBeInTheDocument();
      await userEvent.click(within(saveQuestionModal).getByText("Save"));

      await waitFor(() => {
        expect(
          screen.queryByTestId("save-question-modal"),
        ).not.toBeInTheDocument();
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });
  });

  describe("editing notebook questions", () => {
    it("shows custom warning modal when leaving notebook-edited question via SPA navigation", async () => {
      const { router } = await setup({
        card: TEST_STRUCTURED_CARD,
        initialRoute: `/question/${TEST_STRUCTURED_CARD.id}/notebook`,
      });

      await triggerNotebookQueryChange();
      await waitForSaveToBeEnabled();
      act(() => {
        router.navigate("/redirect");
      });

      expect(screen.getByTestId("leave-confirmation")).toBeInTheDocument();
    });

    it("does not show custom warning modal when leaving visualization-edited question via SPA navigation", async () => {
      const { router } = await setup({
        card: TEST_STRUCTURED_CARD,
        initialRoute: `/question/${TEST_STRUCTURED_CARD.id}`,
      });

      await triggerVisualizationQueryChange();
      await waitForSaveToBeEnabled();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal leaving with no changes via SPA navigation", async () => {
      const { router } = await setup({
        card: TEST_STRUCTURED_CARD,
        initialRoute: `/question/${TEST_STRUCTURED_CARD.id}/notebook`,
      });

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal when editing & visualizing the question back and forth (metabase#35000)", async () => {
      await setup({
        card: TEST_STRUCTURED_CARD,
        initialRoute: `/question/${TEST_STRUCTURED_CARD.id}/notebook`,
      });

      await triggerNotebookQueryChange();
      await waitForSaveToBeEnabled();

      await userEvent.click(screen.getByText("Visualize"));
      await waitForLoaderToBeRemoved();

      await userEvent.click(screen.getByTestId("notebook-button"));

      await waitFor(() => {
        expect(screen.getByText("Visualize")).toBeInTheDocument();
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal when saving edited question", async () => {
      const { router } = await setup({
        card: TEST_STRUCTURED_CARD,
        initialRoute: "/",
      });

      act(() => {
        router.navigate(`/question/${TEST_STRUCTURED_CARD.id}/notebook`);
      });
      await waitForLoaderToBeRemoved();

      await triggerNotebookQueryChange();
      await waitForSaveToBeEnabled();

      await userEvent.click(screen.getByText("Save"));

      await userEvent.click(
        within(screen.getByTestId("save-question-modal")).getByText("Save"),
      );

      await waitFor(() => {
        expect(
          screen.queryByTestId("save-question-modal"),
        ).not.toBeInTheDocument();
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("does not show custom warning modal when saving edited question as a new one", async () => {
      const { router } = await setup({
        card: TEST_STRUCTURED_CARD,
        initialRoute: `/question/${TEST_STRUCTURED_CARD.id}/notebook`,
      });

      await triggerNotebookQueryChange();
      await waitForSaveToBeEnabled();

      await userEvent.click(screen.getByText("Save"));

      const saveQuestionModal = screen.getByTestId("save-question-modal");
      await userEvent.click(
        within(saveQuestionModal).getByText("Save as new question"),
      );
      await userEvent.type(
        within(saveQuestionModal).getByPlaceholderText(
          "What is the name of your question?",
        ),
        "New question",
      );
      expect(screen.getByTestId("save-question-modal")).toBeInTheDocument();
      await userEvent.click(within(saveQuestionModal).getByText("Save"));

      await waitFor(() => {
        expect(
          screen.queryByTestId("save-question-modal"),
        ).not.toBeInTheDocument();
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();

      act(() => {
        router.navigate("/redirect");
      });

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });
  });

  describe("unapplied custom expression drafts in the notebook", () => {
    const NEW_QUESTION_NOTEBOOK_ROUTE = `/question/notebook#${serializeCardForUrl(
      TEST_UNSAVED_STRUCTURED_CARD,
    )}`;
    const SAVED_QUESTION_NOTEBOOK_ROUTE = `/question/${TEST_STRUCTURED_CARD.id}/notebook`;
    const SAVED_QUESTION_VIEW_PATHNAME = `/question/${TEST_STRUCTURED_CARD.id}-orders-question`;
    const CLOSE_MODAL_TITLE = "Keep editing your custom expression?";

    type Router = Awaited<ReturnType<typeof setup>>["router"];

    const setupNewQuestionNotebook = () =>
      setup({ card: null, initialRoute: NEW_QUESTION_NOTEBOOK_ROUTE });

    const setupSavedQuestionNotebook = () =>
      setup({
        card: TEST_STRUCTURED_CARD,
        initialRoute: SAVED_QUESTION_NOTEBOOK_ROUTE,
      });

    async function typeNewColumnFormula(formula: string) {
      await userEvent.click(
        await screen.findByRole("button", { name: "Custom column" }),
      );
      const input = await screen.findByTestId("custom-expression-query-editor");
      await userEvent.click(input);
      await userEvent.paste(formula);
      return input;
    }

    function isUnloadGuarded(
      mockEventListener: Awaited<ReturnType<typeof setup>>["mockEventListener"],
    ) {
      const { preventDefault } = callMockEvent(
        mockEventListener,
        "beforeunload",
      );
      return preventDefault.mock.calls.length > 0;
    }

    async function answerLeaveDialog(button: "Cancel" | "Discard changes") {
      const modal = await screen.findByTestId("leave-confirmation");
      expect(screen.getAllByTestId("leave-confirmation")).toHaveLength(1);
      expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
      await userEvent.click(
        within(modal).getByRole("button", { name: button }),
      );
    }

    async function leaveAndAnswer(
      router: Router,
      button: "Cancel" | "Discard changes",
      destination = "/redirect",
    ) {
      act(() => {
        router.navigate(destination);
      });
      await answerLeaveDialog(button);
    }

    async function expectToLeaveWithoutAsking(router: Router) {
      act(() => {
        router.navigate("/redirect");
      });
      await waitFor(() => expect(router.location.pathname).toBe("/redirect"));
      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    }

    async function expectDraftKept(input: HTMLElement, formula: string) {
      expect(input).toHaveValue(formula);
      await waitFor(() => expect(input).toHaveFocus());
    }

    it("asks once before leaving a new question with a draft, keeps the draft and its focus on Cancel, and leaves on Discard changes", async () => {
      const { router } = await setupNewQuestionNotebook();
      const input = await typeNewColumnFormula("'wow'");

      await leaveAndAnswer(router, "Cancel");
      expect(router.location.pathname).toBe("/question/notebook");
      await expectDraftKept(input, "'wow'");

      await leaveAndAnswer(router, "Discard changes");
      await waitFor(() => expect(router.location.pathname).toBe("/redirect"));
    });

    it("tracks discarded formula changes once when the user confirms leaving the page", async () => {
      const trackSimpleEvent = jest
        .spyOn(Analytics, "trackSimpleEvent")
        .mockClear();
      const { router } = await setupNewQuestionNotebook();
      await typeNewColumnFormula("'wow'");
      const discardedEvent = {
        event: "custom_expression_changes_discarded",
        triggered_from: "notebook_custom_column",
        event_detail: "new",
      };

      await leaveAndAnswer(router, "Cancel");
      expect(trackSimpleEvent).not.toHaveBeenCalledWith(discardedEvent);

      await leaveAndAnswer(router, "Discard changes");
      await waitFor(() => expect(router.location.pathname).toBe("/redirect"));
      expect(
        trackSimpleEvent.mock.calls.filter(
          ([{ event }]) => event === discardedEvent.event,
        ),
      ).toEqual([[discardedEvent]]);
    });

    it("replaces the editor dialog with one leave dialog when a navigation happens while the editor asks", async () => {
      const { router } = await setupNewQuestionNotebook();
      const input = await typeNewColumnFormula("'wow'");
      await userEvent.keyboard("{Escape}");
      await screen.findByText(CLOSE_MODAL_TITLE);

      await leaveAndAnswer(router, "Cancel");

      expect(router.location.pathname).toBe("/question/notebook");
      await expectDraftKept(input, "'wow'");
    });

    it("asks once before leaving a saved question with an applied change and a draft", async () => {
      const { router } = await setupSavedQuestionNotebook();
      await triggerNotebookQueryChange();
      await waitForSaveToBeEnabled();
      const input = await typeNewColumnFormula("123 + 45");

      await leaveAndAnswer(router, "Cancel");
      await expectDraftKept(input, "123 + 45");

      await leaveAndAnswer(router, "Discard changes");
      await waitFor(() => expect(router.location.pathname).toBe("/redirect"));
      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
      expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
    });

    it("asks before leaving a saved question with only a draft", async () => {
      const { router } = await setupSavedQuestionNotebook();
      await typeNewColumnFormula("123 + 45");

      await leaveAndAnswer(router, "Cancel");
      expect(router.location.pathname).not.toBe("/redirect");
    });

    it("asks before leaving a new column that has only a name", async () => {
      const { router } = await setupNewQuestionNotebook();
      await userEvent.click(
        await screen.findByRole("button", { name: "Custom column" }),
      );
      await userEvent.dblClick(await screen.findByText("Untitled"));
      await userEvent.type(
        screen.getByRole("textbox", { name: "Rename Untitled" }),
        "Plan label{Enter}",
      );

      await leaveAndAnswer(router, "Cancel");
      expect(router.location.pathname).toBe("/question/notebook");
    });

    it("does not guard a draft in a full-app embedding iframe", async () => {
      const { router, mockEventListener } = await setupSavedQuestionNotebook();
      window.overrideIsWithinIframe = true;
      await typeNewColumnFormula("123 + 45");

      expect(isUnloadGuarded(mockEventListener)).toBe(false);
      await expectToLeaveWithoutAsking(router);
    });

    it("asks before saving a new question without its previewed formula", async () => {
      await setupNewQuestionNotebook();
      const input = await typeNewColumnFormula("123 + 45");
      await userEvent.click(screen.getByRole("button", { name: "Run" }));
      await screen.findByRole("button", { name: "Done" });

      await userEvent.click(screen.getByTestId("qb-save-button"));
      await userEvent.click(
        await screen.findByRole("button", { name: "Keep editing" }),
      );
      expect(input).toHaveValue("123 + 45");
      expect(
        screen.queryByTestId("save-question-modal"),
      ).not.toBeInTheDocument();

      await userEvent.click(screen.getByTestId("qb-save-button"));
      await userEvent.click(
        await screen.findByRole("button", { name: "Discard changes" }),
      );
      expect(await screen.findByTestId("save-question-modal")).toBeVisible();
      expect(input).not.toBeInTheDocument();
    });

    it("keeps the formula until the user confirms switching to Visualization", async () => {
      const { router } = await setupSavedQuestionNotebook();
      const input = await typeNewColumnFormula("123 + 45");

      await userEvent.click(screen.getByTestId("notebook-button"));
      await userEvent.click(
        await screen.findByRole("button", { name: "Keep editing" }),
      );
      expect(router.location.pathname).toBe(SAVED_QUESTION_NOTEBOOK_ROUTE);
      expect(input).toHaveValue("123 + 45");
      await waitFor(() => expect(input).toHaveFocus());

      await userEvent.click(screen.getByTestId("notebook-button"));
      await userEvent.click(
        await screen.findByRole("button", { name: "Discard changes" }),
      );
      await waitFor(() =>
        expect(router.location.pathname).toBe(SAVED_QUESTION_VIEW_PATHNAME),
      );
      expect(screen.getByTestId("notebook-button")).toHaveTextContent("Editor");
      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("asks once before the bottom Visualize button leaves a draft", async () => {
      const { router } = await setupSavedQuestionNotebook();
      await typeNewColumnFormula("123 + 45");

      await userEvent.click(screen.getByRole("button", { name: "Visualize" }));
      const editorDialog = await screen.findByRole("dialog", {
        name: CLOSE_MODAL_TITLE,
      });
      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
      await userEvent.click(
        within(editorDialog).getByRole("button", { name: "Discard changes" }),
      );

      await waitFor(() =>
        expect(router.location.pathname).toBe(SAVED_QUESTION_VIEW_PATHNAME),
      );
      expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument();
      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
    });

    it("asks before a link opens another question, such as New > SQL query, and keeps the draft on Cancel", async () => {
      const { router } = await setupNewQuestionNotebook();
      const input = await typeNewColumnFormula("'wow'");

      await leaveAndAnswer(
        router,
        "Cancel",
        `/question#${serializeCardForUrl(TEST_UNSAVED_NATIVE_CARD)}`,
      );

      expect(router.location.pathname).toBe("/question/notebook");
      await expectDraftKept(input, "'wow'");
    });

    it("asks before New > Question replaces a new question on the same path, and opens the other question once on Discard changes", async () => {
      const otherCard = createMockUnsavedCard({
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(SAMPLE_PROVIDER, {
            stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
          }),
        ),
      });
      const otherQuestionHash = `#${serializeCardForUrl(otherCard)}`;
      const otherQuestionRoute = `/question/notebook${otherQuestionHash}`;
      const { router } = await setupNewQuestionNotebook();
      const input = await typeNewColumnFormula("'wow'");
      const { hash } = router.location;

      await leaveAndAnswer(router, "Cancel", otherQuestionRoute);
      expect(router.location.hash).toBe(hash);
      expect(input).toHaveValue("'wow'");

      await leaveAndAnswer(router, "Discard changes", otherQuestionRoute);
      await waitFor(() => expect(router.location.hash).toBe(otherQuestionHash));
      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
      expect(screen.queryByTestId("expression-editor")).not.toBeInTheDocument();
    });

    it("keeps the draft through the builder's own URL update", async () => {
      const { router, store } = await setupSavedQuestionNotebook();
      await triggerNotebookQueryChange();
      await waitForSaveToBeEnabled();
      const input = await typeNewColumnFormula("123 + 45");
      const { pathname, hash } = router.location;

      await act(() => store.dispatch(updateUrl(null, { dirty: true })));

      await waitFor(() =>
        expect(`${router.location.pathname}${router.location.hash}`).not.toBe(
          `${pathname}${hash}`,
        ),
      );
      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
      expect(input).toHaveValue("123 + 45");
    });

    describe("Back", () => {
      afterEach(() => {
        window.history.replaceState(null, "", "/");
      });

      it("asks before Back leaves the notebook of a saved question with a draft", async () => {
        const { router } = await setup({
          card: TEST_STRUCTURED_CARD,
          syncWindowLocation: true,
        });
        await userEvent.click(screen.getByTestId("notebook-button"));
        const input = await typeNewColumnFormula("123 + 45");
        const notebookPathname = router.location.pathname;

        act(() => router.back());
        await answerLeaveDialog("Cancel");

        expect(router.location.pathname).toBe(notebookPathname);
        await expectDraftKept(input, "123 + 45");
      });
    });

    it("guards unload while a draft exists, and does not ask after the draft is discarded", async () => {
      const { router, mockEventListener } = await setupNewQuestionNotebook();
      await typeNewColumnFormula("'wow'");
      await leaveAndAnswer(router, "Cancel");
      expect(isUnloadGuarded(mockEventListener)).toBe(true);
      await userEvent.keyboard("{Escape}");
      await userEvent.click(
        await screen.findByRole("button", { name: "Discard changes" }),
      );
      await waitFor(() =>
        expect(screen.queryByText(CLOSE_MODAL_TITLE)).not.toBeInTheDocument(),
      );

      await expectToLeaveWithoutAsking(router);
    });

    it("does not ask after the draft is applied to a new question", async () => {
      const { router } = await setupNewQuestionNotebook();
      await typeNewColumnFormula("1 + 1");
      await leaveAndAnswer(router, "Cancel");
      await userEvent.click(screen.getByRole("button", { name: "Run" }));
      await userEvent.click(
        await screen.findByRole("button", { name: "Done" }),
      );
      await waitFor(() =>
        expect(
          screen.queryByTestId("expression-editor"),
        ).not.toBeInTheDocument(),
      );

      await expectToLeaveWithoutAsking(router);
    });
  });

  describe("removing a filter in the notebook of a filtered saved question (metabase#48829)", () => {
    const PRODUCTS_CARD = createMockCard({
      id: 48829,
      name: "Issue 48829",
      dataset_query: Lib.toJsQuery(
        Lib.createTestQuery(SAMPLE_PROVIDER, {
          stages: [{ source: { type: "table", id: PRODUCTS_ID } }],
        }),
      ),
    });

    const PRODUCTS_DATASET = createMockDataset({
      data: createMockDatasetData({
        cols: [
          createProductsIdDatasetColumn(),
          createProductsTitleDatasetColumn(),
          createProductsCategoryDatasetColumn(),
          createProductsVendorDatasetColumn(),
        ],
        rows: [
          [1, "Rustic Paper Wallet", "Gizmo", "Swaniawski, Casper and Hilll"],
          [2, "Small Marble Shoes", "Doohickey", "Balistreri-Ankunding"],
          [
            3,
            "Synergistic Granite Chair",
            "Gadget",
            "Murray, Watsica and Wunsch",
          ],
        ],
      }),
      row_count: 3,
    });

    const setupProductsQuestion = (
      opts: Partial<Parameters<typeof setup>[0]> = {},
    ) => {
      setupFieldValuesEndpoint(PRODUCT_CATEGORY_VALUES);
      return setup({
        card: PRODUCTS_CARD,
        dataset: PRODUCTS_DATASET,
        database: createSampleDatabase({ auto_run_queries: true }),
        syncWindowLocation: true,
        ...opts,
      });
    };

    const getDatasetRunCount = () =>
      fetchMock.callHistory.calls("path:/api/dataset", { method: "POST" })
        .length;

    // The filter runs the question. The notebook opens only after that run
    // ends, so its result cannot land after the next run starts.
    const waitForFilteredRun = async (runCount: number, value: string) => {
      await waitFor(() =>
        expect(
          fetchMock.callHistory
            .calls("path:/api/dataset", { method: "POST" })
            .slice(runCount)
            .some((call) =>
              String(call.options.body).includes(JSON.stringify(value)),
            ),
        ).toBe(true),
      );
      await act(() => fetchMock.callHistory.flush(true));
    };

    const removeFilterInNotebookAndVisualize = async (
      router: { location: { pathname: string } },
      pillText: string,
    ) => {
      await userEvent.click(screen.getByTestId("notebook-button"));
      const filterStep = await screen.findByTestId("step-filter-0-0");
      await waitFor(() => expect(getPillTexts()).toEqual([pillText]));
      await userEvent.click(within(filterStep).getByLabelText("Remove filter"));
      await waitFor(() => expect(getPillTexts()).toEqual([]));

      await visualizeWithoutFilters(router);
      expect(getPillTexts()).toEqual([]);
    };

    const visualizeWithoutFilters = async (router: {
      location: { pathname: string };
    }) => {
      const runCount = getDatasetRunCount();
      await userEvent.click(screen.getByRole("button", { name: "Visualize" }));
      await waitFor(() =>
        expect(getDatasetRunCount()).toBeGreaterThan(runCount),
      );
      await act(() => fetchMock.callHistory.flush(true));

      expect(
        screen.queryByTestId("leave-confirmation"),
      ).not.toBeInTheDocument();
      expect(router.location.pathname).toBe("/question");
      expect(screen.getByText("Showing 3 rows")).toBeInTheDocument();
    };

    it("does not show the warning after adding a filter from a column header", async () => {
      const { router } = await setupProductsQuestion();

      await userEvent.click(
        within(
          await screen.findByRole("columnheader", { name: "Category" }),
        ).getByText("Category"),
      );
      await userEvent.click(
        await screen.findByRole("button", { name: /Filter by this column/ }),
      );
      const popover = await screen.findByRole("dialog");
      await userEvent.click(await within(popover).findByText("Gadget"));
      const runCount = getDatasetRunCount();
      await userEvent.click(
        within(popover).getByRole("button", { name: "Add filter" }),
      );
      await waitFor(() => expect(getPillTexts()).toEqual(["CategoryisGadget"]));
      await waitForFilteredRun(runCount, "Gadget");

      await removeFilterInNotebookAndVisualize(router, "CategoryisGadget");
    });

    it("does not show the warning after adding a filter with the filter bar", async () => {
      const { router } = await setupProductsQuestion();

      await userEvent.click(
        within(screen.getByTestId("qb-header")).getByRole("button", {
          name: /Filter/,
        }),
      );
      await pickColumnAndOperator("Category", "is");
      await userEvent.click(
        await screen.findByRole("option", { name: "Gadget" }),
      );
      const runCount = getDatasetRunCount();
      await userEvent.keyboard("{Enter}");
      await waitFor(() => expect(getPillTexts()).toEqual(["CategoryisGadget"]));
      await waitForFilteredRun(runCount, "Gadget");

      await removeFilterInNotebookAndVisualize(router, "CategoryisGadget");
    });

    it("does not show the warning after adding a filter with the legacy filter picker in embedding", async () => {
      window.overrideIsWithinIframe = true;
      const { router } = await setupProductsQuestion();

      await userEvent.click(
        within(screen.getByTestId("qb-header")).getByRole("button", {
          name: /Filter/,
        }),
      );
      const popover = await screen.findByRole("dialog");
      await userEvent.click(await within(popover).findByText("Category"));
      await userEvent.click(await within(popover).findByText("Gadget"));
      const runCount = getDatasetRunCount();
      await userEvent.click(
        within(popover).getByRole("button", { name: "Apply filter" }),
      );
      expect(
        await within(await screen.findByTestId("qb-filters-panel")).findByText(
          "Category is Gadget",
        ),
      ).toBeInTheDocument();
      await waitForFilteredRun(runCount, "Gadget");

      await userEvent.click(screen.getByTestId("notebook-button"));
      const filterStep = await screen.findByTestId("step-filter-0-0");
      expect(
        within(filterStep).getByText("Category is Gadget"),
      ).toBeInTheDocument();
      await userEvent.click(within(filterStep).getByLabelText("close icon"));
      await waitFor(() =>
        expect(
          within(filterStep).queryByText("Category is Gadget"),
        ).not.toBeInTheDocument(),
      );

      await visualizeWithoutFilters(router);
      expect(screen.queryByTestId("qb-filters-panel")).not.toBeInTheDocument();
    });

    it("does not show the warning after opening the question filtered by a dashboard click", async () => {
      // A dashboard click behavior that opens a saved question opens it with
      // the clicked value as a filter, at an ad-hoc URL that keeps the id of
      // the saved question in `original_card_id`.
      const filteredCard = createMockUnsavedCard({
        original_card_id: PRODUCTS_CARD.id,
        dataset_query: Lib.toJsQuery(
          Lib.createTestQuery(SAMPLE_PROVIDER, {
            stages: [
              {
                source: { type: "table", id: PRODUCTS_ID },
                filters: [
                  {
                    type: "operator",
                    operator: "=",
                    args: [
                      { type: "column", name: "TITLE" },
                      { type: "literal", value: "Rustic Paper Wallet" },
                    ],
                  },
                ],
              },
            ],
          }),
        ),
      });
      const url = `/question#${serializeCardForUrl(filteredCard)}`;
      const { router } = await setupProductsQuestion({ initialRoute: url });

      await waitFor(() =>
        expect(getPillTexts()).toEqual(["TitleisRustic Paper Wallet"]),
      );
      await waitForFilteredRun(0, "Rustic Paper Wallet");

      await removeFilterInNotebookAndVisualize(
        router,
        "TitleisRustic Paper Wallet",
      );
    });
  });
});

async function openQuestionActionsItem(itemName: string) {
  await userEvent.click(screen.getByLabelText("Move, trash, and more…"));
  await userEvent.click(await screen.findByText(itemName));
}

async function assertDiscardingChanges(
  router: { location: { pathname: string } },
  modelPathname: string,
) {
  const modal = await screen.findByTestId("leave-confirmation");
  expect(within(modal).getByText("Discard your changes?")).toBeInTheDocument();
  await userEvent.click(
    within(modal).getByRole("button", { name: "Discard changes" }),
  );

  await waitFor(() => {
    expect(router.location.pathname).toBe(modelPathname);
  });
  expect(
    screen.queryByRole("button", { name: "Save changes" }),
  ).not.toBeInTheDocument();
  expect(await screen.findByTestId("table-root")).toBeInTheDocument();
}
