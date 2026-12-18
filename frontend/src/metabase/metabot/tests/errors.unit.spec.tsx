import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { screen, within } from "__support__/ui";
import { METABOT_ERR_MSG } from "metabase/metabot/constants";

import {
  adminQuotaLimitErroredResponse,
  assertConversation,
  chat,
  enterChatMessage,
  erroredResponse,
  input,
  lastReqBody,
  mockAgentEndpoint,
  newConversationButton,
  setup,
  whoIsYourFavoriteResponse,
} from "./utils";

describe("metabot > errors", () => {
  it("should handle non-successful responses", async () => {
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, 500);

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      // When no body is provided, a generic error message is shown
      ["agent", METABOT_ERR_MSG.default],
    ]);
    expect(await input()).toHaveTextContent("Who is your favorite?");
  });

  it("logs an unexpected error from the agent request", async () => {
    const consoleErrorSpy = jest
      .spyOn(console, "error")
      .mockImplementation(() => {});
    const thrownError = new TypeError("Failed to fetch");
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, {
      throws: thrownError,
    });

    try {
      await enterChatMessage("Who is your favorite?");

      await assertConversation([
        ["user", "Who is your favorite?"],
        ["agent", METABOT_ERR_MSG.default],
      ]);
      expect(consoleErrorSpy).toHaveBeenCalledWith(thrownError);
    } finally {
      consoleErrorSpy.mockRestore();
    }
  });

  it("does not log the 409 conversation-out-of-sync error", async () => {
    const consoleErrorSpy = jest
      .spyOn(console, "error")
      .mockImplementation(() => {});
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, 409);

    try {
      await enterChatMessage("Who is your favorite?");

      await assertConversation([
        ["user", "Who is your favorite?"],
        ["agent", METABOT_ERR_MSG.outOfSync],
      ]);
      expect(consoleErrorSpy).not.toHaveBeenCalled();
    } finally {
      consoleErrorSpy.mockRestore();
    }
  });

  it("should show a validation error message for bad requests", async () => {
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, 400);

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", METABOT_ERR_MSG.format("Invalid request format")],
    ]);
    expect(await input()).toHaveTextContent("Who is your favorite?");
  });

  it("should show a better error message for unauthenticated requests", async () => {
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, 401);

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", METABOT_ERR_MSG.unauthenticated("Metabot")],
    ]);
    expect(await input()).toHaveTextContent("Who is your favorite?");
  });

  it("should show a conversation-out-of-sync message for a stale parent_message_id (409)", async () => {
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, 409);

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", METABOT_ERR_MSG.outOfSync],
    ]);
    expect(await input()).toHaveTextContent("Who is your favorite?");
  });

  it("should show the server message when the profile is refused (403)", async () => {
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, {
      status: 403,
      body: {
        message: "Only admins can use this assistant.",
        "error-code": "permission_denied",
      },
    });

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", "Only admins can use this assistant."],
    ]);
  });

  it("should keep the prompt for locked requests so it can be retried", async () => {
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, {
      status: 402,
      body: {
        message: "You've used all of your included AI service tokens.",
        "error-code": "metabase_ai_managed_locked",
      },
    });

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", METABOT_ERR_MSG.locked],
    ]);
    expect(await input()).toHaveTextContent("Who is your favorite?");
  });

  it("should not show the managed-provider lockout for unrelated 402 errors", async () => {
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, {
      status: 402,
      body: {
        message: "A different billing problem happened",
        "error-code": "billing-problem",
      },
    });

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", /A different billing problem happened/],
    ]);
    expect(await input()).toHaveTextContent("Who is your favorite?");
  });

  it("should show the backend message for admin quota limit errors", async () => {
    setup();
    mockAgentEndpoint({ events: adminQuotaLimitErroredResponse });

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", /You have reached your AI usage limit for the current period/],
    ]);
    expect(await input()).toHaveTextContent("Who is your favorite?");
  });

  it.each([
    "ai_provider_billing",
    "ai_provider_rate_limit",
    "ai_provider_auth",
    "ai_provider_unavailable",
  ])("should show the backend message for %s errors", async (errorCode) => {
    setup();
    mockAgentEndpoint({
      events: [
        {
          type: "error",
          errorText:
            "The AI provider rejected the request because of a billing issue. Please contact your administrator.",
        },
        {
          type: "finish",
          finishReason: "error",
          messageMetadata: { errorCode },
        },
      ],
    });

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", /The AI provider rejected the request because of a billing/],
    ]);
  });

  it("should show the full-chat notice for ai_provider_context_full errors", async () => {
    setup();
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

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", /This conversation has reached its maximum length/],
    ]);
    const notice = await screen.findByTestId("metabot-long-chat-notice");
    expect(notice).toHaveTextContent(/This chat has reached the/);
    expect(
      within(notice).getByTestId("metabot-long-chat-new-chat"),
    ).toBeInTheDocument();
    expect(screen.queryByTestId("metabot-chat-input")).not.toBeInTheDocument();
  });

  it("should not offer a retry for ai_provider_context_full errors", async () => {
    setup();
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

    await enterChatMessage("Who is your favorite?");

    expect(
      await screen.findByTestId("metabot-long-chat-notice"),
    ).toBeInTheDocument();
    expect(
      screen.queryByTestId("metabot-chat-message-retry"),
    ).not.toBeInTheDocument();
  });

  it("should offer a retry for other errors", async () => {
    setup();
    mockAgentEndpoint({ events: erroredResponse });

    await enterChatMessage("Who is your favorite?");

    expect(
      await screen.findByTestId("metabot-chat-message-retry"),
    ).toBeInTheDocument();
  });

  it("should mask streamed errors with a generic message", async () => {
    setup();
    mockAgentEndpoint({ events: erroredResponse });

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", /Something went wrong/],
    ]);
    expect(
      within(await chat()).queryByText(/Anthropic API key expired or invalid/),
    ).not.toBeInTheDocument();
    expect(await input()).toHaveTextContent("Who is your favorite?");
  });

  it("should not show a user error when an AbortError is triggered", async () => {
    setup();
    mockAgentEndpoint({ events: whoIsYourFavoriteResponse });

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", "You, but don't tell anyone."],
    ]);

    await userEvent.click(await newConversationButton());

    await assertConversation([]);
    expect(await input()).toHaveTextContent("");
  });

  it("should remove previous error messages and prompt when submitting next prompt", async () => {
    setup();
    fetchMock.post(`path:/api/metabot/agent-streaming`, 500);

    await enterChatMessage("Who is your favorite?");

    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", METABOT_ERR_MSG.default],
    ]);
    expect(await input()).toHaveTextContent("Who is your favorite?");

    mockAgentEndpoint({
      events: whoIsYourFavoriteResponse,
    });
    await enterChatMessage("Who is your favorite?");
    await assertConversation([
      ["user", "Who is your favorite?"],
      ["agent", "You, but don't tell anyone."],
    ]);
  });

  it("should rewind the previous prompt on next submit if last response contained a stream-level error", async () => {
    setup();
    mockAgentEndpoint({ events: erroredResponse });

    await enterChatMessage("first prompt");
    await assertConversation([
      ["user", "first prompt"],
      ["agent", /Something went wrong/],
    ]);

    const retrySpy = mockAgentEndpoint({
      events: whoIsYourFavoriteResponse,
    });
    await enterChatMessage("new first prompt");

    await assertConversation([
      ["user", "new first prompt"],
      ["agent", "You, but don't tell anyone."],
    ]);

    const retryBody = await lastReqBody(retrySpy);
    expect(retryBody.message).toBe("new first prompt");
    expect(retryBody.retry_message_id).toBeUndefined();
    // the errored turn was rewound, so the resubmit doesn't point back at it
    expect(retryBody.parent_message_id).toBeUndefined();
  });
});
