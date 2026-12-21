import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  createMockMetabotConversationDetail,
  setupGetMetabotConversationEndpoint,
  setupLlmProviderTypesEndpoint,
  setupLlmProvidersEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { screen, within } from "__support__/ui";
import { METABOT_ERR_MSG } from "metabase/metabot/constants";
import { getIncompleteTurnMessage } from "metabase/metabot/state";
import {
  DraftProbe,
  enterChatMessage,
  feedbackModal,
  forkButton,
  incompleteResponse,
  input,
  lastChatMessage,
  lastReqBody,
  mockAgentEndpoint,
  setup as setupMetabot,
  thumbsUp,
  whoIsYourFavoriteResponse,
} from "metabase/metabot/tests/utils";
import { checkNotNull } from "metabase/utils/types";
import type { MetabotConversation } from "metabase-types/api";
import {
  createMockMetabotConversation,
  createMockUser,
} from "metabase-types/api/mocks";

import { TroubleshootingChat } from "./TroubleshootingChat";

const METABOT_NAME = "Doc";

const SAVED_CONVERSATION_ID = "11111111-1111-1111-1111-111111111111";

const APP_DRAFT = "app draft";

type SetupOpts = {
  isConfigured?: boolean;
  isMetabotEnabled?: boolean;
  conversations?: MetabotConversation[];
};

function setup({
  isConfigured = true,
  isMetabotEnabled = true,
  conversations,
}: SetupOpts = {}) {
  return setupMetabot({
    ui: (
      <>
        <TroubleshootingChat />
        <DraftProbe agentId="omnibot" label="app" />
      </>
    ),
    isConfigured,
    conversations,
    currentUser: createMockUser({ is_superuser: true }),
    storeInitialState: {
      settings: mockSettings({
        "llm-metabot-configured?": isConfigured,
        "metabot-name": METABOT_NAME,
        "metabot-enabled?": isMetabotEnabled,
      }),
    },
  });
}

describe("TroubleshootingChat", () => {
  it("says what the chat reads and where the text goes", async () => {
    setup();

    expect(
      await screen.findByRole("heading", {
        name: "Get help from an AI assistant",
      }),
    ).toBeInTheDocument();
    expect(
      screen.getByText(/look at the state of your instance/),
    ).toHaveTextContent(
      "The AI assistant will look at the state of your instance and its content to help find the cause of a problem. It will not change any settings or content. Your messages and the information the assistant reads, including some of your data, will be sent to your AI provider.",
    );
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
  });

  it("says that the answers can be wrong, as the regular Metabot chat does", async () => {
    setup();

    expect(
      await screen.findByText(
        "The AI assistant isn't perfect. Double-check results.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByText(
        `${METABOT_NAME} isn't perfect. Double-check results.`,
      ),
    ).not.toBeInTheDocument();
  });

  it("sends each message to the doctor profile and shows the reply", async () => {
    const agentSpy = mockAgentEndpoint({ events: whoIsYourFavoriteResponse });
    setup();

    await enterChatMessage("Why does sync fail?");

    expect(await lastReqBody(agentSpy)).toMatchObject({
      message: "Why does sync fail?",
      profile_id: "doctor",
    });
    expect(
      await screen.findByText("You, but don't tell anyone."),
    ).toBeInTheDocument();
  });

  it("offers to fork the conversation from a reply", async () => {
    mockAgentEndpoint({ events: whoIsYourFavoriteResponse });
    setup();

    await enterChatMessage("Why does sync fail?");
    await screen.findByText("You, but don't tell anyone.");

    const reply = checkNotNull(await lastChatMessage());
    expect(await forkButton(reply)).toBeInTheDocument();
  });

  it("keeps its draft apart from the draft of the regular Metabot", async () => {
    const agentSpy = mockAgentEndpoint({ events: whoIsYourFavoriteResponse });
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: "Type in app" }),
    );
    expect(await input()).toHaveTextContent("");

    await enterChatMessage("Why does sync fail?", false);
    expect(screen.getByTestId("app-draft")).toHaveTextContent(APP_DRAFT);

    await userEvent.type(await input(), "{Enter}");
    expect(await lastReqBody(agentSpy)).toMatchObject({
      message: "Why does sync fail?",
      profile_id: "doctor",
    });
    expect(screen.getByTestId("app-draft")).toHaveTextContent(APP_DRAFT);
  });

  it("offers a refresh when the conversation was updated elsewhere", async () => {
    setup();
    fetchMock.post("path:/api/metabot/agent-streaming", 409);

    await enterChatMessage("Why does sync fail?");

    expect(
      await screen.findByText(METABOT_ERR_MSG.outOfSync),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Refresh" })).toBeInTheDocument();
  });

  it("replaces the editor with a new chat action when the context window is full", async () => {
    mockAgentEndpoint({
      events: [
        {
          type: "error",
          errorText:
            "This conversation has reached its maximum length and can't continue. Please start a new chat.",
        },
        {
          type: "finish",
          finishReason: "error",
          messageMetadata: { errorCode: "ai_provider_context_full" },
        },
      ],
    });
    setup();

    await enterChatMessage("Why does sync fail?");

    const notice = await screen.findByTestId("metabot-long-chat-notice");
    expect(screen.queryByTestId("metabot-chat-input")).not.toBeInTheDocument();

    await userEvent.click(
      within(notice).getByTestId("metabot-long-chat-new-chat"),
    );
    expect(await screen.findByTestId("metabot-chat-input")).toBeInTheDocument();
    expect(
      screen.queryByTestId("metabot-long-chat-notice"),
    ).not.toBeInTheDocument();
  });

  it("shows the editor when the Metabot permissions request fails", async () => {
    // The chat must not depend on this request: an editor gated on the Metabot
    // permissions (`canUseMetabot`) would stay hidden. The first route that
    // matches answers, so this one wins over the route that `setup` adds.
    fetchMock.get("path:/api/metabot/permissions/user-permissions", 500);
    setup();

    expect(await screen.findByTestId("metabot-chat-input")).toBeInTheDocument();
    expect(
      screen.queryByText(/You don't have permission/),
    ).not.toBeInTheDocument();
  });

  it("lists only the saved conversations of the doctor", async () => {
    setup();

    await userEvent.click(
      await screen.findByRole("button", { name: "Recent conversations" }),
    );

    expect(
      await screen.findByText("No past conversations"),
    ).toBeInTheDocument();
    const calls = fetchMock.callHistory.calls("metabot-conversations-list");
    expect(calls).toHaveLength(1);
    const [call] = calls;
    expect(new URL(call.url).searchParams.get("profile_id")).toBe("doctor");
  });

  it("sends a conversation loaded from the history to the doctor profile", async () => {
    setupGetMetabotConversationEndpoint(
      createMockMetabotConversationDetail({
        conversation_id: SAVED_CONVERSATION_ID,
        title: "Sync fails",
      }),
    );
    const agentSpy = mockAgentEndpoint({ events: whoIsYourFavoriteResponse });
    setup({
      conversations: [
        createMockMetabotConversation({
          conversation_id: SAVED_CONVERSATION_ID,
          title: "Sync fails",
          profile_id: "doctor",
        }),
      ],
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Recent conversations" }),
    );
    await userEvent.click(await screen.findByText("Sync fails"));
    await enterChatMessage("It still fails");

    expect(await lastReqBody(agentSpy)).toMatchObject({
      conversation_id: SAVED_CONVERSATION_ID,
      profile_id: "doctor",
    });
  });

  it("is hidden when Metabot is turned off", () => {
    setup({ isMetabotEnabled: false });

    expect(
      screen.queryByRole("heading", {
        name: "Get help from an AI assistant",
      }),
    ).not.toBeInTheDocument();
  });

  describe("names the assistant `AI assistant`, not the Metabot name", () => {
    it("in the alert of a turn that stopped at the step limit", async () => {
      mockAgentEndpoint({ events: incompleteResponse("tool-calls") });
      setup();

      await enterChatMessage("Why does sync fail?");

      expect(
        await screen.findByText(
          getIncompleteTurnMessage("step-limit", "AI assistant"),
        ),
      ).toBeInTheDocument();
    });

    it("in the error of a request that is not authenticated", async () => {
      setup();
      fetchMock.post("path:/api/metabot/agent-streaming", 401);

      await enterChatMessage("Why does sync fail?");

      expect(
        await screen.findByText(
          METABOT_ERR_MSG.unauthenticated("AI assistant"),
        ),
      ).toBeInTheDocument();
    });

    it("in the title of the feedback modal", async () => {
      mockAgentEndpoint({ events: whoIsYourFavoriteResponse });
      setup();

      await enterChatMessage("Why does sync fail?");
      await screen.findByText("You, but don't tell anyone.");
      await userEvent.click(
        await thumbsUp(checkNotNull(await lastChatMessage())),
      );

      expect(
        within(await feedbackModal()).getByText("AI assistant feedback"),
      ).toBeInTheDocument();
    });
  });

  it("asks the admin to connect to a model when no AI provider is set", async () => {
    setupLlmProviderTypesEndpoint();
    setupLlmProvidersEndpoint();
    setup({ isConfigured: false });

    expect(
      await screen.findByRole("button", { name: "connect to a model" }),
    ).toBeInTheDocument();
    expect(screen.getByText(/To use the AI assistant/)).toHaveTextContent(
      "To use the AI assistant, please connect to a model.",
    );
    expect(screen.queryByTestId("metabot-chat-input")).not.toBeInTheDocument();
    expect(screen.queryByText(/isn't perfect/)).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Recent conversations" }),
    ).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "connect to a model" }),
    );
    expect(await screen.findByRole("dialog")).toBeInTheDocument();
  });
});
