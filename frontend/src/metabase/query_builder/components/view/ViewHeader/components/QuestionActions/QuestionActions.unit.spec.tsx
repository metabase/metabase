import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { createMockMetadataFromState } from "__support__/metadata";
import { setupCardsForTableEndpoint } from "__support__/server-mocks";
import { setupListNotificationEndpoints } from "__support__/server-mocks/notification";
import { setupGetUserKeyValueEndpoint } from "__support__/server-mocks/user-key-value";
import {
  createMockQueryBuilderState,
  createMockState,
} from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  getIcon,
  queryIcon,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import type * as Analytics from "metabase/analytics";
import { MODAL_TYPES } from "metabase/querying/constants";
import * as Lib from "metabase-lib";
import { DEFAULT_TEST_QUERY, SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { Card } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import * as modelActions from "../../../../../actions/models";

import { QuestionActions } from "./QuestionActions";

// `metabase/analytics` is auto-mocked for every test (see `__support__/mocks`).
// Reached via requireMock because the lint rule forbids importing
// `trackSchemaEvent` outside analytics files.
const { trackSchemaEvent } =
  jest.requireMock<typeof Analytics>("metabase/analytics");

function createCard(opts?: Partial<Card>) {
  return createMockCard({
    dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, DEFAULT_TEST_QUERY),
    ...opts,
  });
}

const ICON_CASES_CARDS = [
  createCard({ name: "GUI" }),
  createCard({
    name: "SQL",
    query_type: "native",
    dataset_query: Lib.createTestJsNativeQuery(SAMPLE_PROVIDER, {
      query: "SELECT 1",
    }),
  }),
];

const ICON_CASES_LABELS = [
  {
    iconLabel: "bookmark icon",
    buttonLabel: "Bookmark",
  },
  {
    iconLabel: "info icon",
    buttonLabel: "More info",
  },
  {
    iconLabel: "ellipsis icon",
    buttonLabel: "Move, trash, and more…",
  },
];

const ICON_CASES = ICON_CASES_CARDS.flatMap((card) =>
  ICON_CASES_LABELS.map((labels) => ({ ...labels, card })),
);

interface SetupOpts {
  card: Card;
  hasDataPermissions?: boolean;
  hasAcknowledgedModelModal?: boolean;
  cardsBasedOnUploadTable?: Card[];
}

function setup({
  card,
  hasDataPermissions = true,
  hasAcknowledgedModelModal = false,
  cardsBasedOnUploadTable = [card],
}: SetupOpts) {
  setupGetUserKeyValueEndpoint({
    namespace: "user_acknowledgement",
    key: "turn_into_model_modal",
    value: hasAcknowledgedModelModal,
  });

  setupListNotificationEndpoints({ card_id: card.id }, []);

  if (typeof card.based_on_upload === "number") {
    setupCardsForTableEndpoint(card.based_on_upload, cardsBasedOnUploadTable);
  }

  const state = createMockState({
    entities: createMockEntitiesState({
      databases: hasDataPermissions ? [createSampleDatabase()] : [],
      questions: [card],
    }),
    qb: createMockQueryBuilderState({
      card,
    }),
  });

  const metadata = createMockMetadataFromState(state);
  const question = new Question(card, metadata);
  const onOpenModal = jest.fn();
  const onSetQueryBuilderMode = jest.fn();

  renderWithProviders(
    <QuestionActions
      question={question}
      isBookmarked={false}
      onOpenModal={onOpenModal}
      onToggleBookmark={jest.fn()}
      onSetQueryBuilderMode={onSetQueryBuilderMode}
      onInfoClick={jest.fn()}
    />,
    { storeInitialState: state },
  );

  return { onOpenModal, onSetQueryBuilderMode };
}

describe("QuestionActions", () => {
  afterEach(() => {
    jest.clearAllMocks();
  });

  it.each(ICON_CASES)(
    `should display the "$iconLabel" icon with the "$buttonLabel" tooltip for $card.name questions`,
    async ({ iconLabel, buttonLabel, card }) => {
      setup({ card });

      const button = await screen.findByRole("button", { name: buttonLabel });
      expect(within(button).getByLabelText(iconLabel)).toBeInTheDocument();
      await userEvent.hover(button);
      const tooltip = await screen.findByRole("tooltip", { name: buttonLabel });
      expect(tooltip).toHaveTextContent(buttonLabel);
    },
  );

  describe("model query & columns", () => {
    it("should allow to edit the model with write data & collection permissions", async () => {
      const { onSetQueryBuilderMode } = setup({
        card: createCard({
          type: "model",
          can_write: true,
        }),
      });

      await openActionsMenu();

      await userEvent.click(screen.getByText("Edit query definition"));
      await waitFor(() => {
        expect(onSetQueryBuilderMode).toHaveBeenCalledWith("dataset", {
          datasetEditorTab: "query",
        });
      });

      await openActionsMenu();

      await userEvent.click(screen.getByText("Edit metadata"));
      await waitFor(() => {
        expect(onSetQueryBuilderMode).toHaveBeenCalledWith("dataset", {
          datasetEditorTab: "columns",
        });
      });
    });

    it("should not allow to edit the model without write collection permissions", async () => {
      setup({
        card: createCard({
          type: "model",
          can_write: false,
        }),
      });

      await openActionsMenu();

      // e.g. models in the instance analytics collection (metabase#36228)
      expect(screen.getByText("Duplicate")).toBeInTheDocument();
      expect(
        screen.queryByText("Edit query definition"),
      ).not.toBeInTheDocument();
      expect(screen.queryByText("Edit metadata")).not.toBeInTheDocument();
    });

    it("should allow to edit metadata but not the query without data permissions", async () => {
      setup({
        card: createCard({
          type: "model",
          can_write: true,
        }),
        hasDataPermissions: false,
      });

      await openActionsMenu();

      expect(
        screen.queryByText("Edit query definition"),
      ).not.toBeInTheDocument();
      expect(screen.getByText("Edit metadata")).toBeInTheDocument();
    });
  });

  describe("turning into a model or question", () => {
    it("should allow to turn into a model with write data & collection permissions", async () => {
      const { onOpenModal } = setup({
        card: createCard({
          id: 7,
          type: "question",
          can_write: true,
        }),
      });

      await openActionsMenu();
      expect(trackSchemaEvent).not.toHaveBeenCalled();

      await userEvent.click(screen.getByText("Turn into a model"));
      expect(onOpenModal).toHaveBeenCalledWith(MODAL_TYPES.TURN_INTO_DATASET);
      expect(trackSchemaEvent).toHaveBeenCalledTimes(1);
      expect(trackSchemaEvent).toHaveBeenCalledWith("question", {
        event: "turn_into_model_clicked",
        question_id: 7,
      });
    });

    it("should skip showing model modal if user has acknowledged it previously", async () => {
      const turnQuestionIntoModelSpy = jest
        .spyOn(modelActions, "turnQuestionIntoModel")
        .mockImplementation(() => async () => {});

      const { onOpenModal } = setup({
        card: createCard({
          type: "question",
          can_write: true,
        }),
        hasAcknowledgedModelModal: true,
      });

      await openActionsMenu();

      await userEvent.click(screen.getByText("Turn into a model"));
      expect(onOpenModal).not.toHaveBeenCalled();

      // should still turn into a model
      expect(turnQuestionIntoModelSpy).toHaveBeenCalled();
      turnQuestionIntoModelSpy.mockRestore();
    });

    it("should allow to turn into a question with write data & collection permissions", async () => {
      const turnModelIntoQuestionSpy = jest
        .spyOn(modelActions, "turnModelIntoQuestion")
        .mockImplementation(() => () => Promise.resolve());
      setup({
        card: createCard({
          type: "model",
          can_write: true,
        }),
      });

      await openActionsMenu();

      await userEvent.click(screen.getByText("Turn back to saved question"));
      expect(turnModelIntoQuestionSpy).toHaveBeenCalledTimes(1);
    });

    it("should not allow to turn into a model without write collection permissions", async () => {
      setup({
        card: createCard({
          type: "question",
          can_write: false,
        }),
      });

      await openActionsMenu();

      expect(screen.queryByText("Turn int a model")).not.toBeInTheDocument();
    });

    it("should not allow to turn into a question without write collection permissions", async () => {
      setup({
        card: createCard({
          type: "model",
          can_write: false,
        }),
      });

      await openActionsMenu();

      expect(
        screen.queryByText("Turn back to saved question"),
      ).not.toBeInTheDocument();
    });

    it("should allow to turn into a model without data permissions", async () => {
      const { onOpenModal } = setup({
        card: createCard({
          type: "question",
          can_write: true,
        }),
        hasDataPermissions: false,
      });

      await openActionsMenu();

      await userEvent.click(screen.getByText("Turn into a model"));
      expect(onOpenModal).toHaveBeenCalledWith(MODAL_TYPES.TURN_INTO_DATASET);
    });

    it("should allow to turn into a question without data permissions", async () => {
      const turnModelIntoQuestionSpy = jest
        .spyOn(modelActions, "turnModelIntoQuestion")
        .mockImplementation(() => () => Promise.resolve());
      setup({
        card: createCard({
          type: "model",
          can_write: true,
        }),
        hasDataPermissions: false,
      });

      await openActionsMenu();

      await userEvent.click(screen.getByText("Turn back to saved question"));
      expect(turnModelIntoQuestionSpy).toHaveBeenCalledTimes(1);
    });
  });

  describe("uploading data to an upload-backed model", () => {
    const UPLOAD_TABLE_ID = 42;

    const uploadModelCard = createCard({
      id: 1,
      type: "model",
      can_write: true,
      based_on_upload: UPLOAD_TABLE_ID,
    });

    it("should warn before uploading when other models or questions are based on the same uploaded table", async () => {
      setup({
        card: uploadModelCard,
        cardsBasedOnUploadTable: [
          uploadModelCard,
          createCard({
            id: 2,
            name: "Original model",
            type: "model",
            based_on_upload: UPLOAD_TABLE_ID,
          }),
          createCard({
            id: 3,
            name: "Another question",
            type: "question",
            based_on_upload: UPLOAD_TABLE_ID,
          }),
          createCard({
            id: 4,
            name: "A metric",
            type: "metric",
          }),
        ],
      });

      await waitForCardsBasedOnUploadTable();

      await userEvent.click(
        screen.getByRole("button", { name: "Upload data" }),
      );
      const appendMenuItem = await screen.findByRole("menuitem", {
        name: /Append data/,
      });
      await waitFor(() => expect(appendMenuItem).toBeEnabled());
      await userEvent.click(appendMenuItem);

      const modal = await screen.findByRole("dialog", {
        name: "Upload data?",
      });
      expect(
        within(modal).getByText(/with Original model, Another question\./),
      ).toBeInTheDocument();
    });

    it("should not warn when no other models are based on the same uploaded table", async () => {
      setup({
        card: uploadModelCard,
        cardsBasedOnUploadTable: [uploadModelCard],
      });

      await waitForCardsBasedOnUploadTable();

      await userEvent.click(
        screen.getByRole("button", { name: "Upload data" }),
      );
      const appendMenuItem = await screen.findByRole("menuitem", {
        name: /Append data/,
      });
      await waitFor(() => expect(appendMenuItem).toBeEnabled());
      await userEvent.click(appendMenuItem);

      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    });
  });

  it("should allow to move a dashboard question but not to turn it into a model or add it to a dashboard", async () => {
    setup({
      card: createCard({
        type: "question",
        can_write: true,
        dashboard_id: 1,
      }),
    });

    await openActionsMenu();

    expect(screen.getByText("Move")).toBeInTheDocument();
    expect(screen.queryByText("Turn into a model")).not.toBeInTheDocument();
    expect(screen.queryByText("Add to dashboard")).not.toBeInTheDocument();
  });

  it("should allow to turn a collection question into a model and add it to a dashboard", async () => {
    setup({
      card: createCard({
        type: "question",
        can_write: true,
        dashboard_id: null,
      }),
    });

    await openActionsMenu();

    expect(screen.getByText("Move")).toBeInTheDocument();
    expect(screen.getByText("Turn into a model")).toBeInTheDocument();
    expect(screen.getByText("Add to dashboard")).toBeInTheDocument();
  });

  it("should not render the menu when there are no menu items", () => {
    setup({
      card: createCard({
        type: "model",
        can_write: false,
      }),
      hasDataPermissions: false,
    });

    expect(getIcon("info")).toBeInTheDocument();
    expect(queryIcon("ellipsis")).not.toBeInTheDocument();
  });
});

async function openActionsMenu() {
  await userEvent.click(getIcon("ellipsis"));
  expect(await screen.findByRole("menu")).toBeInTheDocument();
}

async function waitForCardsBasedOnUploadTable() {
  await waitFor(() => {
    expect(
      fetchMock.callHistory.called("path:/api/card", {
        query: { f: "table" },
      }),
    ).toBe(true);
  });
}
