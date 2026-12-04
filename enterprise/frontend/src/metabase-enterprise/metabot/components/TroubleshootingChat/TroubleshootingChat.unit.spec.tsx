import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  createMockMetabotConversationDetail,
  setupGetMetabotConversationEndpoint,
  setupLlmProviderTypesEndpoint,
  setupLlmProvidersEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { screen } from "__support__/ui";
import { useMetabotPrompt } from "metabase/metabot";
import { METABOT_ERR_MSG } from "metabase/metabot/constants";
import {
  enterChatMessage,
  forkButton,
  input,
  lastChatMessage,
  lastReqBody,
  mockAgentEndpoint,
  setup as setupMetabot,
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

const APP_DRAFT = "Regular Metabot draft";

/** Shows and sets the draft of the regular Metabot (the omnibot agent). */
function AppDraftProbe() {
  const { prompt, setPrompt } = useMetabotPrompt("omnibot");
  return (
    <>
      <output data-testid="app-draft">{prompt}</output>
      <button onClick={() => setPrompt(APP_DRAFT)}>Set app draft</button>
    </>
  );
}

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
        <AppDraftProbe />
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
  it("names the chat after the Metabot and says what it reads and where the text goes", async () => {
    setup();

    expect(
      await screen.findByRole("heading", { name: `Troubleshoot with Doc` }),
    ).toBeInTheDocument();
    expect(
      screen.getByText(/reads the status of this instance/),
    ).toHaveTextContent(
      "Doc reads the status of this instance with read-only tools to find the cause of a problem, and changes nothing. What you type and what it reads go to the AI provider of this instance.",
    );
    expect(screen.queryByRole("checkbox")).not.toBeInTheDocument();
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
      await screen.findByRole("button", { name: "Set app draft" }),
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

  it("shows the editor when the Metabot permissions request fails", async () => {
    // The first route that matches answers, so this one wins over the route
    // that `setup` adds.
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
    const [call] = fetchMock.callHistory.calls("metabot-conversations-list");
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

  it("is hidden when Metabot or the AI features are turned off", () => {
    setup({ isMetabotEnabled: false });

    expect(
      screen.queryByRole("heading", { name: "Troubleshoot with Doc" }),
    ).not.toBeInTheDocument();
  });

  it("asks the admin to connect to a model when no AI provider is set", async () => {
    setupLlmProviderTypesEndpoint();
    setupLlmProvidersEndpoint();
    setup({ isConfigured: false });

    expect(
      await screen.findByRole("button", { name: "connect to a model" }),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("metabot-chat-input")).not.toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Recent conversations" }),
    ).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "connect to a model" }),
    );
    expect(await screen.findByRole("dialog")).toBeInTheDocument();
  });
});
