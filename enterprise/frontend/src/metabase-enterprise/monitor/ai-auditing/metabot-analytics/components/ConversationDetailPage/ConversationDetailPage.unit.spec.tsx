import userEvent from "@testing-library/user-event";

import {
  createMockMetabotTextPart,
  createMockMetabotToolCallPart,
  createMockParentedMessage,
  setupGroupsEndpoint,
  setupMetabotConversationEndpoint,
  setupMetabotConversationEndpointError,
  setupMetabotConversationRawEndpoint,
  setupPermissionMembershipEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { openSaveDialog } from "metabase/utils/dom";
import { formatDurationLong } from "metabase/utils/formatting/duration";
import { defer } from "metabase/utils/promise";
import type {
  ConversationDetail,
  ConversationFeedback,
  LlmCallTiming,
  MessageTiming,
  ToolCallTiming,
} from "metabase-enterprise/monitor/ai-auditing/metabot-analytics/types";
import type {
  GroupListQuery,
  ListUserMembershipsResponse,
  Settings,
} from "metabase-types/api";
import {
  createMockGroup,
  createMockUser,
  createMockVersion,
} from "metabase-types/api/mocks";

import { ConversationDetailPage } from "./ConversationDetailPage";
import {
  formatTimelineDateTime,
  formatTimelineTime,
} from "./ConversationTimeline";

jest.mock("metabase/monitor/components/MonitorLayout", () => ({
  MonitorMain: ({ children }: { children: React.ReactNode }) => children,
}));

jest.mock("metabase/utils/dom", () => ({
  ...jest.requireActual("metabase/utils/dom"),
  openSaveDialog: jest.fn(),
}));

jest.mock("metabase/monitor/components/MonitorLayout/Sidebar", () => ({
  Sidebar: ({ children }: { children: React.ReactNode }) => children,
}));

type ConversationMessage = ConversationDetail["messages"][number];
type ConversationMessageOpts = Parameters<typeof createMockParentedMessage>[2];

/** A time `seconds` after the start of the test conversation. */
function at(seconds: number): string {
  return new Date(Date.UTC(2026, 0, 1) + seconds * 1000).toISOString();
}

function conversationMessage(
  id: string,
  parentId: string | null,
  opts: ConversationMessageOpts,
): ConversationMessage {
  return {
    ...createMockParentedMessage(id, parentId, opts),
    created_at: at(0),
  };
}
type AgentMessagePart = Extract<
  ConversationMessage["parts"][number],
  { role: "agent" }
>;

function userMessage(
  id: string,
  parentId: string | null,
  text: string,
): ConversationMessage {
  return conversationMessage(id, parentId, {
    role: "user",
    parts: [{ id: `${id}-text`, role: "user", type: "text", message: text }],
  });
}

function agentMessage(
  id: string,
  parentId: string,
  ...parts: (string | AgentMessagePart)[]
): ConversationMessage {
  return conversationMessage(id, parentId, {
    externalId: id,
    parts: parts.map((part, index) =>
      typeof part === "string"
        ? createMockMetabotTextPart({
            id: `${id}-text-${index}`,
            message: part,
          })
        : part,
    ),
  });
}

function inProgressMessage(id: string, parentId: string): ConversationMessage {
  return conversationMessage(id, parentId, {
    externalId: id,
    status: { type: "in_progress" },
  });
}

function toolCallPart(id: string): AgentMessagePart {
  return createMockMetabotToolCallPart({
    id: `${id}-tool-call`,
    args: JSON.stringify({ query: "orders" }),
    result: JSON.stringify({ count: 3 }),
  });
}

let nextLlmCallId = 1;

function createLlmCallTiming(opts: Partial<LlmCallTiming>): LlmCallTiming {
  return {
    id: nextLlmCallId++,
    iteration: 1,
    attempt: 1,
    provider: "anthropic",
    model: "claude",
    status: "ok",
    started_at: "2026-01-01T00:00:01Z",
    duration_ms: null,
    error_class: null,
    retry_delay_ms: null,
    trace_id: null,
    tokens: null,
    cached_tokens: null,
    ...opts,
  };
}

function createToolCallTiming(
  opts: Partial<ToolCallTiming> & Pick<ToolCallTiming, "call_id">,
): ToolCallTiming {
  return {
    llm_call_id: null,
    tool_name: "search",
    status: "ok",
    created_at: at(7),
    wait_ms: 100,
    duration_ms: 2000,
    error_class: null,
    trace_id: null,
    ...opts,
  };
}

function createMessageTiming(
  opts: Partial<MessageTiming> & Pick<MessageTiming, "message_id">,
): MessageTiming {
  return {
    started_at: at(1),
    finished_at: at(11.5),
    duration_ms: 10500,
    llm_calls: [],
    tool_calls: [],
    ...opts,
  };
}

/** The kind and the shown time of each timeline entry, in page order. */
function getTimelineEntries() {
  return screen.getAllByTestId("conversation-timeline-entry").map((entry) => ({
    kind: entry.getAttribute("data-kind"),
    time: entry.textContent || null,
  }));
}

function createConversation(
  messages: ConversationMessage[],
  feedback: ConversationFeedback[] = [],
): ConversationDetail {
  return {
    conversation_id: "convo-1",
    created_at: "2026-01-01T00:00:00Z",
    title: "A conversation",
    user: null,
    message_count: 2,
    total_tokens: 30,
    uncached_tokens: 30,
    cache_read_tokens: 0,
    profile_id: "internal",
    slack_permalink: null,
    messages,
    queries: [],
    search_count: 0,
    query_count: 0,
    ip_address: null,
    embedding_hostname: null,
    embedding_path: null,
    user_agent: null,
    sanitized_user_agent: null,
    forked_from_conversation_id: null,
    fork_boundary_message_id: null,
    feedback,
    duration_ms: null,
    timings: [],
  };
}

interface SetupOpts {
  conversation: ConversationDetail;
  /** The detail endpoint's exact response text, when it holds JSON that `conversation` can't */
  conversationResponseText?: string;
  groups?: GroupListQuery[];
  memberships?: ListUserMembershipsResponse;
  settings?: Partial<Settings>;
}

function setup({
  conversation,
  conversationResponseText,
  groups = [],
  memberships = {},
  settings = {},
}: SetupOpts) {
  if (conversationResponseText != null) {
    setupMetabotConversationRawEndpoint(
      conversation.conversation_id,
      conversationResponseText,
    );
  } else {
    setupMetabotConversationEndpoint(conversation);
  }
  setupGroupsEndpoint(groups);
  setupPermissionMembershipEndpoint(memberships);
  return renderWithProviders(
    <Route
      path="/conversations/:convoId"
      element={<ConversationDetailPage />}
    />,
    {
      withRouter: true,
      initialRoute: "/conversations/convo-1",
      withUndos: true,
      storeInitialState: {
        currentUser: createMockUser({ is_superuser: true }),
        settings: mockSettings({
          version: createMockVersion({ tag: "v1.58.0" }),
          ...settings,
        }),
      },
    },
  );
}

describe("ConversationDetailPage", () => {
  it("shows the conversation title in the header", async () => {
    setup({
      conversation: createConversation([
        userMessage("u1", null, "hi"),
        agentMessage("a1", "u1", "an answer"),
      ]),
    });

    expect(
      await screen.findByRole("heading", { name: "A conversation" }),
    ).toBeInTheDocument();
  });

  it.each([
    { profile_id: "doctor", metabotName: "AI assistant" },
    { profile_id: "internal", metabotName: "Doc" },
  ] as const)(
    "names the assistant of a $profile_id conversation $metabotName in the transcript",
    async ({ profile_id, metabotName }) => {
      setup({
        conversation: {
          ...createConversation([
            userMessage("u1", null, "Why does sync fail?"),
            conversationMessage("a1", "u1", {
              externalId: "a1",
              status: { type: "aborted" },
            }),
          ]),
          profile_id,
        },
        settings: { "metabot-name": "Doc" },
      });

      expect(
        await within(
          await screen.findByTestId("conversation-transcript"),
        ).findByText(`Response from ${metabotName} was interrupted`),
      ).toBeInTheDocument();
    },
  );

  it("shows the tokens without cache and the cached tokens, and no total", async () => {
    setup({
      conversation: {
        ...createConversation([userMessage("u1", null, "hello")]),
        total_tokens: 12345,
        uncached_tokens: 5556,
        cache_read_tokens: 6789,
      },
    });

    expect(await screen.findByText("Tokens")).toBeInTheDocument();
    expect(screen.getByText("5,556")).toBeInTheDocument();
    expect(screen.getByText("Cached tokens")).toBeInTheDocument();
    expect(screen.getByText("6,789")).toBeInTheDocument();
    expect(screen.queryByText("Total tokens")).not.toBeInTheDocument();
    expect(screen.queryByText("12,345")).not.toBeInTheDocument();
  });

  it("shows an info icon with the explanation on each stat card that has one", async () => {
    setup({
      conversation: {
        ...createConversation([userMessage("u1", null, "hello")]),
        duration_ms: 10500,
      },
    });

    expect(await screen.findByText("Time worked")).toBeInTheDocument();
    expect(screen.getAllByRole("img", { name: "info icon" })).toHaveLength(3);

    const explanations = [
      "Sum of input tokens and output tokens, without cached tokens.",
      "Cached input tokens. Not part of Tokens.",
      "Time the server worked on the replies of this conversation.",
    ];
    for (const explanation of explanations) {
      const button = screen.getByRole("button", { name: explanation });
      await userEvent.hover(button);
      expect(await screen.findByRole("tooltip")).toHaveTextContent(explanation);
      await userEvent.unhover(button);
      await waitFor(() =>
        expect(screen.queryByRole("tooltip")).not.toBeInTheDocument(),
      );
    }
  });

  it("opens the explanation of a stat card on keyboard focus", async () => {
    setup({
      conversation: {
        ...createConversation([userMessage("u1", null, "hello")]),
        duration_ms: 10500,
      },
    });

    const explanation =
      "Time the server worked on the replies of this conversation.";
    const button = await screen.findByRole("button", { name: explanation });
    act(() => button.focus());
    expect(button).toHaveFocus();
    expect(await screen.findByRole("tooltip")).toHaveTextContent(explanation);
  });

  it("marks the fork boundary and links to the original conversation", async () => {
    setupMetabotConversationEndpoint({
      ...createConversation([]),
      conversation_id: "convo-0",
      title: "Original chat",
    });
    setup({
      conversation: {
        ...createConversation([
          userMessage("u1", null, "hi"),
          agentMessage("a1", "u1", "inherited answer"),
          userMessage("u2", "a1", "follow up"),
          agentMessage("a2", "u2", "new answer"),
        ]),
        forked_from_conversation_id: "convo-0",
        fork_boundary_message_id: "a1",
      },
    });

    expect(await screen.findByText("inherited answer")).toBeInTheDocument();
    const forkBoundary = screen.getByTestId("metabot-fork-boundary");
    expect(forkBoundary).toBeInTheDocument();

    const forkBoundaryLink = within(forkBoundary).getByRole("link", {
      name: "a previous conversation",
    });
    expect(forkBoundaryLink).toHaveAttribute(
      "href",
      Urls.monitorAiAuditingConversationDetail("convo-0"),
    );

    const forkedLink = await screen.findByRole("link", {
      name: "Forked from Original chat",
    });
    expect(forkedLink).toHaveAttribute(
      "href",
      Urls.monitorAiAuditingConversationDetail("convo-0"),
    );
  });

  it("shows the fork boundary only on the inherited attempt of a regenerated boundary turn", async () => {
    setupMetabotConversationEndpoint({
      ...createConversation([]),
      conversation_id: "convo-0",
      title: "Original chat",
    });
    setup({
      conversation: {
        ...createConversation([
          userMessage("u1", null, "count orders"),
          agentMessage("a1", "u1", "inherited answer"),
          agentMessage("a2", "u1", "regenerated answer"),
        ]),
        forked_from_conversation_id: "convo-0",
        fork_boundary_message_id: "a1",
      },
    });

    expect(await screen.findByText("regenerated answer")).toBeInTheDocument();
    expect(
      screen.queryByTestId("metabot-fork-boundary"),
    ).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Previous version" }),
    );

    expect(screen.getByText("inherited answer")).toBeInTheDocument();
    expect(screen.getByTestId("metabot-fork-boundary")).toBeInTheDocument();
  });

  it("does not render a fork boundary for a non-forked conversation", async () => {
    setup({
      conversation: createConversation([
        userMessage("u1", null, "hi"),
        agentMessage("a1", "u1", "an answer"),
      ]),
    });

    expect(await screen.findByText("an answer")).toBeInTheDocument();
    expect(
      screen.queryByTestId("metabot-fork-boundary"),
    ).not.toBeInTheDocument();
  });

  it("defaults a regenerated turn to the latest attempt and pages between attempts", async () => {
    setup({
      conversation: createConversation([
        userMessage("u1", null, "count orders"),
        agentMessage("a1", "u1", "first try"),
        agentMessage("a2", "u1", "kept answer"),
      ]),
    });

    expect(await screen.findByText("kept answer")).toBeInTheDocument();
    expect(screen.queryByText("first try")).not.toBeInTheDocument();
    expect(screen.getByText("2 / 2")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Next version" })).toBeDisabled();
    expect(
      screen.getByRole("button", { name: "Previous version" }),
    ).toBeEnabled();

    await userEvent.click(
      screen.getByRole("button", { name: "Previous version" }),
    );

    expect(screen.getByText("first try")).toBeInTheDocument();
    expect(screen.queryByText("kept answer")).not.toBeInTheDocument();
    expect(screen.getByText("1 / 2")).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "Previous version" }),
    ).toBeDisabled();
    expect(screen.getByRole("button", { name: "Next version" })).toBeEnabled();

    await userEvent.click(screen.getByRole("button", { name: "Next version" }));

    expect(screen.getByText("kept answer")).toBeInTheDocument();
    expect(screen.getByText("2 / 2")).toBeInTheDocument();
  });

  it("shows the loading state with a reachable pager while a regeneration streams", async () => {
    setup({
      conversation: createConversation([
        userMessage("u1", null, "count orders"),
        agentMessage("a1", "u1", "first try"),
        inProgressMessage("a2", "u1"),
      ]),
    });

    expect(
      await screen.findByTestId("metabot-response-loader"),
    ).toBeInTheDocument();
    expect(screen.getByText("2 / 2")).toBeInTheDocument();
    expect(screen.queryByText("first try")).not.toBeInTheDocument();
    const [, inProgressElement] = screen.getAllByTestId("metabot-chat-message");
    expect(
      within(inProgressElement).queryByTestId("metabot-chat-message-copy"),
    ).not.toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Previous version" }),
    );

    expect(screen.getByText("first try")).toBeInTheDocument();
    expect(
      screen.queryByTestId("metabot-response-loader"),
    ).not.toBeInTheDocument();
    expect(screen.getByText("1 / 2")).toBeInTheDocument();
  });

  it("truncates the conversation after a superseded attempt", async () => {
    setup({
      conversation: createConversation([
        userMessage("u1", null, "count orders"),
        agentMessage("a1", "u1", "first try"),
        agentMessage("a2", "u1", "kept answer"),
        userMessage("u2", "a2", "and by month?"),
        agentMessage("b1", "u2", "monthly answer"),
      ]),
    });

    expect(await screen.findByText("kept answer")).toBeInTheDocument();
    expect(screen.getByText("monthly answer")).toBeInTheDocument();

    await userEvent.click(
      screen.getByRole("button", { name: "Previous version" }),
    );

    expect(screen.getByText("first try")).toBeInTheDocument();
    expect(screen.queryByText("and by month?")).not.toBeInTheDocument();
    expect(screen.queryByText("monthly answer")).not.toBeInTheDocument();
  });

  it("does not let admins submit feedback ratings from the transcript", async () => {
    setup({
      conversation: createConversation([
        userMessage("u1", null, "hi"),
        agentMessage("a1", "u1", "an answer"),
      ]),
    });

    expect(await screen.findByText("an answer")).toBeInTheDocument();
    expect(
      screen.queryByTestId("metabot-chat-message-thumbs-up"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("metabot-chat-message-thumbs-down"),
    ).not.toBeInTheDocument();
  });

  it("resolves feedback left on a regenerated-away attempt", async () => {
    const feedback: ConversationFeedback = {
      id: 1,
      message_id: "10",
      user_id: 1,
      external_id: "a1",
      positive: false,
      issue_type: "not-factual",
      freeform_feedback: "wrong table",
    };
    setup({
      conversation: createConversation(
        [
          userMessage("u1", null, "count orders"),
          agentMessage("a1", "u1", "discarded answer"),
          agentMessage("a2", "u1", "kept answer"),
        ],
        [feedback],
      ),
    });

    expect(await screen.findByText("discarded answer")).toBeInTheDocument();
  });

  it("shows tool call details in a sidebar, and closes it", async () => {
    setup({
      conversation: createConversation([
        userMessage("u1", null, "search orders"),
        agentMessage("a1", "u1", toolCallPart("a1"), "found 3 orders"),
      ]),
    });

    expect(await screen.findByText("search")).toBeInTheDocument();
    expect(
      screen.queryByTestId("tool-call-details-sidebar"),
    ).not.toBeInTheDocument();

    await userEvent.click(screen.getByText("search"));

    const sidebar = await screen.findByTestId("tool-call-details-sidebar");
    expect(within(sidebar).getByText("Tool Call")).toBeInTheDocument();
    expect(within(sidebar).getAllByText("search")).not.toHaveLength(0);

    await userEvent.click(
      within(sidebar).getByRole("button", { name: "Close" }),
    );

    expect(
      screen.queryByTestId("tool-call-details-sidebar"),
    ).not.toBeInTheDocument();
  });

  it("shows the time the server worked for the conversation, and no line under a reply", async () => {
    setup({
      conversation: {
        ...createConversation([
          userMessage("u1", null, "search orders"),
          {
            ...agentMessage("a1", "u1", toolCallPart("a1"), "found 3 orders"),
            elapsedMs: 10500,
          },
        ]),
        duration_ms: 10500,
        timings: [
          {
            message_id: "a1",
            started_at: "2026-01-01T00:00:01Z",
            finished_at: "2026-01-01T00:00:11.5Z",
            duration_ms: 10500,
            llm_calls: [
              createLlmCallTiming({ attempt: 1, duration_ms: 1000 }),
              createLlmCallTiming({ attempt: 2, duration_ms: 4200 }),
            ],
            tool_calls: [
              {
                call_id: "a1-tool-call",
                llm_call_id: null,
                tool_name: "search",
                status: "ok",
                created_at: "2026-01-01T00:00:07Z",
                wait_ms: 100,
                duration_ms: 2000,
                error_class: null,
                trace_id: "4bf92f3577b34da6a3ce929d0e0e4736",
              },
            ],
          },
        ],
      },
    });

    expect(await screen.findByText("Time worked")).toBeInTheDocument();
    expect(screen.getByText("10.5s")).toBeInTheDocument();
    expect(
      screen.queryByTestId("metabot-message-timing"),
    ).not.toBeInTheDocument();
    expect(screen.queryByText(/Worked for/)).not.toBeInTheDocument();
    // the chat's own duration label stays out of the read-only conversation
    expect(
      screen.queryByTestId("metabot-reply-duration"),
    ).not.toBeInTheDocument();

    await userEvent.click(screen.getByText("search"));

    const sidebar = await screen.findByTestId("tool-call-details-sidebar");
    expect(within(sidebar).getByTestId("tool-call-timing")).toHaveTextContent(
      "Waited 100ms · Ran for 2.0s",
    );
    expect(within(sidebar).getByTestId("tool-call-trace-id")).toHaveTextContent(
      "Trace ID4bf92f3577b34da6a3ce929d0e0e4736",
    );
  });

  it("shows no timing for a conversation with no recorded times", async () => {
    setup({
      conversation: createConversation([
        userMessage("u1", null, "search orders"),
        agentMessage("a1", "u1", toolCallPart("a1"), "found 3 orders"),
      ]),
    });

    await userEvent.click(await screen.findByText("search"));

    const sidebar = await screen.findByTestId("tool-call-details-sidebar");
    expect(
      within(sidebar).queryByTestId("tool-call-timing"),
    ).not.toBeInTheDocument();
    expect(
      within(sidebar).queryByTestId("tool-call-trace-id"),
    ).not.toBeInTheDocument();
    expect(screen.queryByText("Time worked")).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("metabot-message-timing"),
    ).not.toBeInTheDocument();
  });

  describe("timeline", () => {
    const TIMED_CONVERSATION: ConversationDetail = {
      ...createConversation([
        { ...userMessage("u1", null, "search orders"), created_at: at(3) },
        agentMessage(
          "a1",
          "u1",
          "let me search",
          toolCallPart("a1"),
          "found 3 orders",
        ),
      ]),
      timings: [
        createMessageTiming({
          message_id: "a1",
          finished_at: at(11.5),
          tool_calls: [
            createToolCallTiming({
              call_id: "a1-tool-call",
              created_at: at(7),
            }),
          ],
        }),
      ],
    };

    it("shows one entry per user message, tool call and reply text, in transcript order", async () => {
      setup({ conversation: TIMED_CONVERSATION });

      expect(await screen.findByText("found 3 orders")).toBeInTheDocument();
      expect(getTimelineEntries()).toEqual([
        { kind: "user", time: formatTimelineTime(at(3)) },
        { kind: "reply", time: formatTimelineTime(at(7)) },
        { kind: "tool", time: formatTimelineTime(at(7)) },
        { kind: "reply", time: formatTimelineTime(at(11.5)) },
      ]);
    });

    it("puts each entry before the transcript row it belongs to", async () => {
      setup({ conversation: TIMED_CONVERSATION });

      expect(await screen.findByText("found 3 orders")).toBeInTheDocument();
      const transcript = screen.getByTestId("conversation-transcript");
      const entries = within(transcript).getAllByTestId(
        "conversation-timeline-entry",
      );
      const rows = within(transcript).getAllByTestId("metabot-chat-message");
      expect(rows).toHaveLength(entries.length);
      const inPageOrder = entries.flatMap((entry, index) => [
        entry,
        rows[index],
      ]);
      inPageOrder.slice(1).forEach((element, index) => {
        expect(
          inPageOrder[index].compareDocumentPosition(element) &
            Node.DOCUMENT_POSITION_FOLLOWING,
        ).toBeTruthy();
      });
    });

    it("shows the full date and time of an entry in its title", async () => {
      setup({ conversation: TIMED_CONVERSATION });

      expect(await screen.findByText("found 3 orders")).toBeInTheDocument();
      expect(
        screen.getByTitle(formatTimelineDateTime(at(3))),
      ).toHaveTextContent(formatTimelineTime(at(3)));
      expect(
        screen.getByTitle(formatTimelineDateTime(at(11.5))),
      ).toHaveTextContent(formatTimelineTime(at(11.5)));
    });

    it("shows the times in the time style of the instance", async () => {
      const formatting = { time_style: "HH:mm" };
      setup({
        conversation: TIMED_CONVERSATION,
        settings: { "custom-formatting": { "type/Temporal": formatting } },
      });

      expect(await screen.findByText("found 3 orders")).toBeInTheDocument();
      const [userEntry] = getTimelineEntries();
      expect(userEntry.time).toBe(formatTimelineTime(at(3), formatting));
      expect(userEntry.time).toMatch(/^\d{2}:\d{2}:\d{2}$/);
    });

    it("shows the wait plus the run time of a tool call in its row, with both in a tooltip", async () => {
      setup({ conversation: TIMED_CONVERSATION });

      const label = await screen.findByTestId("tool-call-row-timing");
      expect(label).toHaveTextContent("Took 2.1s");

      await userEvent.hover(label);

      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        "Waited 100ms · Ran for 2.0s",
      );
    });

    it("shows the run time alone for a tool call with no recorded wait", async () => {
      setup({
        conversation: {
          ...TIMED_CONVERSATION,
          timings: [
            createMessageTiming({
              message_id: "a1",
              tool_calls: [
                createToolCallTiming({
                  call_id: "a1-tool-call",
                  wait_ms: null,
                }),
              ],
            }),
          ],
        },
      });

      expect(
        await screen.findByTestId("tool-call-row-timing"),
      ).toHaveTextContent("Took 2.0s");
    });

    it("shows the status of a tool call that did not run, and nothing for one that still runs", async () => {
      const notRun = { wait_ms: null, duration_ms: null };
      setup({
        conversation: {
          ...createConversation([
            userMessage("u1", null, "search orders"),
            agentMessage(
              "a1",
              "u1",
              toolCallPart("skipped"),
              toolCallPart("aborted"),
              toolCallPart("running"),
              toolCallPart("untimed"),
            ),
          ]),
          timings: [
            createMessageTiming({
              message_id: "a1",
              tool_calls: [
                createToolCallTiming({
                  ...notRun,
                  call_id: "skipped-tool-call",
                  status: "skipped",
                }),
                createToolCallTiming({
                  ...notRun,
                  call_id: "aborted-tool-call",
                  status: "aborted",
                }),
                createToolCallTiming({
                  ...notRun,
                  call_id: "running-tool-call",
                  status: "running",
                }),
              ],
            }),
          ],
        },
      });

      await screen.findAllByText("search");
      const [, skipped, aborted, running, untimed] = screen.getAllByTestId(
        "metabot-chat-message",
      );
      expect(
        within(skipped).getByTestId("tool-call-row-timing"),
      ).toHaveTextContent("Skipped");
      expect(
        within(aborted).getByTestId("tool-call-row-timing"),
      ).toHaveTextContent("Aborted");
      expect(
        within(running).queryByTestId("tool-call-row-timing"),
      ).not.toBeInTheDocument();
      expect(
        within(untimed).queryByTestId("tool-call-row-timing"),
      ).not.toBeInTheDocument();
    });

    it("opens the sidebar from a row with a time label on click, Enter and Space", async () => {
      setup({ conversation: TIMED_CONVERSATION });

      await userEvent.click(await screen.findByTestId("tool-call-row-timing"));
      const sidebar = await screen.findByTestId("tool-call-details-sidebar");
      await userEvent.click(
        within(sidebar).getByRole("button", { name: "Close" }),
      );

      // closing the sidebar returns focus to the row that opened it
      await userEvent.keyboard("{Enter}");
      await userEvent.click(
        within(
          await screen.findByTestId("tool-call-details-sidebar"),
        ).getByRole("button", { name: "Close" }),
      );
      expect(
        screen.queryByTestId("tool-call-details-sidebar"),
      ).not.toBeInTheDocument();

      await userEvent.keyboard(" ");
      expect(
        await screen.findByTestId("tool-call-details-sidebar"),
      ).toBeInTheDocument();
    });

    it("copies the tool call from a row with a time label, and does not open the sidebar", async () => {
      const writeText = jest.mocked(navigator.clipboard.writeText);
      writeText.mockClear();
      setup({ conversation: TIMED_CONVERSATION });
      await screen.findByTestId("tool-call-row-timing");

      await userEvent.click(
        screen.getByRole("button", { name: "Copy tool call JSON" }),
      );

      expect(writeText).toHaveBeenCalledTimes(1);
      const copied: unknown = JSON.parse(writeText.mock.calls[0][0]);
      expect(copied).toMatchObject({ id: "a1-tool-call", name: "search" });
      expect(
        screen.queryByTestId("tool-call-details-sidebar"),
      ).not.toBeInTheDocument();
    });

    it("keeps the markers and the user times of a conversation with no recorded times", async () => {
      setup({
        conversation: {
          ...TIMED_CONVERSATION,
          timings: [],
        },
      });

      expect(await screen.findByText("found 3 orders")).toBeInTheDocument();
      expect(getTimelineEntries()).toEqual([
        { kind: "user", time: formatTimelineTime(at(3)) },
        { kind: "reply", time: null },
        { kind: "tool", time: null },
        { kind: "reply", time: null },
      ]);
      expect(
        screen.queryByTestId("tool-call-row-timing"),
      ).not.toBeInTheDocument();
    });

    it("shows the entries of the visible attempt only", async () => {
      setup({
        conversation: {
          ...createConversation([
            userMessage("u1", null, "count orders"),
            agentMessage("a1", "u1", toolCallPart("a1"), "first try"),
            agentMessage("a2", "u1", "kept answer"),
          ]),
          timings: [
            createMessageTiming({
              message_id: "a1",
              finished_at: at(9),
              tool_calls: [
                createToolCallTiming({
                  call_id: "a1-tool-call",
                  created_at: at(5),
                }),
              ],
            }),
            createMessageTiming({ message_id: "a2", finished_at: at(30) }),
          ],
        },
      });

      expect(await screen.findByText("kept answer")).toBeInTheDocument();
      expect(getTimelineEntries()).toEqual([
        { kind: "user", time: formatTimelineTime(at(0)) },
        { kind: "reply", time: formatTimelineTime(at(30)) },
      ]);

      await userEvent.click(
        screen.getByRole("button", { name: "Previous version" }),
      );

      expect(getTimelineEntries()).toEqual([
        { kind: "user", time: formatTimelineTime(at(0)) },
        { kind: "tool", time: formatTimelineTime(at(5)) },
        { kind: "reply", time: formatTimelineTime(at(9)) },
      ]);
    });

    describe("LLM calls", () => {
      const MODEL = "anthropic/claude-sonnet-5-5";

      function llmCallConversation(
        llmCalls: Partial<LlmCallTiming>[],
      ): ConversationDetail {
        const calls = llmCalls.map((opts) =>
          createLlmCallTiming({ model: MODEL, ...opts }),
        );
        return {
          ...TIMED_CONVERSATION,
          timings: [
            createMessageTiming({
              message_id: "a1",
              llm_calls: calls,
              tool_calls: [
                createToolCallTiming({
                  call_id: "a1-tool-call",
                  created_at: at(7),
                  llm_call_id: calls[0].id,
                }),
              ],
            }),
          ],
        };
      }

      it("shows an entry per LLM call before the rows of what it wrote", async () => {
        setup({
          conversation: llmCallConversation([
            { iteration: 1, started_at: at(4), duration_ms: 2500 },
            { iteration: 2, started_at: at(9.5), duration_ms: 2000 },
          ]),
        });

        expect(await screen.findByText("found 3 orders")).toBeInTheDocument();
        expect(getTimelineEntries()).toEqual([
          { kind: "user", time: formatTimelineTime(at(3)) },
          { kind: "llm", time: formatTimelineTime(at(4)) },
          { kind: "reply", time: formatTimelineTime(at(7)) },
          { kind: "tool", time: formatTimelineTime(at(7)) },
          { kind: "llm", time: formatTimelineTime(at(9.5)) },
          { kind: "reply", time: formatTimelineTime(at(11.5)) },
        ]);
        expect(
          screen.getByTitle(formatTimelineDateTime(at(4))),
        ).toBeInTheDocument();
      });

      it("shows the last LLM call of a done reply that ends with a tool call, as the end of the line", async () => {
        setup({
          conversation: {
            ...createConversation([
              {
                ...userMessage("u1", null, "search orders"),
                created_at: at(3),
              },
              agentMessage("a1", "u1", "let me search", toolCallPart("a1")),
            ]),
            timings: [
              createMessageTiming({
                message_id: "a1",
                llm_calls: [
                  createLlmCallTiming({
                    id: 1,
                    iteration: 1,
                    started_at: at(4),
                  }),
                  createLlmCallTiming({
                    id: 2,
                    iteration: 2,
                    started_at: at(9),
                  }),
                ],
                tool_calls: [
                  createToolCallTiming({
                    call_id: "a1-tool-call",
                    created_at: at(7),
                    llm_call_id: 1,
                  }),
                ],
              }),
            ],
          },
        });

        expect(await screen.findByText("let me search")).toBeInTheDocument();
        expect(screen.getAllByTestId("llm-call-row")).toHaveLength(2);
        expect(getTimelineEntries()).toEqual([
          { kind: "user", time: formatTimelineTime(at(3)) },
          { kind: "llm", time: formatTimelineTime(at(4)) },
          { kind: "reply", time: formatTimelineTime(at(7)) },
          { kind: "tool", time: formatTimelineTime(at(7)) },
          { kind: "llm", time: formatTimelineTime(at(9)) },
        ]);
        const entries = screen.getAllByTestId("conversation-timeline-entry");
        const toolEntry = entries[3];
        const lastEntry = entries[4];
        expect(toolEntry).toHaveAttribute("data-line-below");
        expect(lastEntry).toHaveAttribute("data-line-above");
        expect(lastEntry).not.toHaveAttribute("data-line-below");
      });

      it("shows the model, the tokens and the time an LLM call took in its row", async () => {
        setup({
          conversation: llmCallConversation([
            {
              iteration: 1,
              tokens: 520,
              cached_tokens: 1200,
              duration_ms: 4000,
            },
            { iteration: 2, tokens: 1, cached_tokens: 0, duration_ms: 3200 },
            { iteration: 3, tokens: null, cached_tokens: null, model: null },
          ]),
        });

        const [first, second, third] =
          await screen.findAllByTestId("llm-call-row");
        expect(within(first).getByTestId("llm-call-model")).toHaveTextContent(
          MODEL,
        );
        expect(within(first).getByTitle(MODEL)).toBeInTheDocument();
        expect(
          within(first).getByText("claude-sonnet-5-5"),
        ).toBeInTheDocument();
        expect(within(first).getByTestId("llm-call-tokens")).toHaveTextContent(
          "520 tokens · 1,200 cached",
        );
        expect(
          within(first).getByTestId("llm-call-row-timing"),
        ).toHaveTextContent(`Took ${formatDurationLong(4000)}`);
        expect(within(second).getByTestId("llm-call-tokens")).toHaveTextContent(
          /^1 token$/,
        );
        expect(within(third).getByTestId("llm-call-model")).toHaveTextContent(
          "anthropic",
        );
        expect(
          within(third).queryByTestId("llm-call-tokens"),
        ).not.toBeInTheDocument();
      });

      it("shows the logo of the provider of an LLM call, the Metabase mark for a managed call, or the AI icon when the provider is unknown", async () => {
        setup({
          conversation: llmCallConversation([
            { iteration: 1, provider: "openrouter" },
            { iteration: 2, provider: null },
            { iteration: 3, provider: "metabase" },
          ]),
        });

        const [withProvider, withoutProvider, managed] =
          await screen.findAllByTestId("llm-call-row");
        // `within`: the app logo has the same test id
        expect(within(managed).getByTestId("main-logo")).toBeInTheDocument();
        expect(
          within(withProvider).queryByTestId("main-logo"),
        ).not.toBeInTheDocument();
        expect(
          within(withProvider).getByRole("presentation"),
        ).toBeInTheDocument();
        expect(
          within(withoutProvider).queryByRole("presentation"),
        ).not.toBeInTheDocument();
        expect(
          within(withoutProvider).getByLabelText("ai icon"),
        ).toBeInTheDocument();
      });

      it("shows a failed LLM call with its error in a tooltip", async () => {
        setup({
          conversation: llmCallConversation([
            {
              iteration: 1,
              status: "error",
              error_class: "ExceptionInfo",
              duration_ms: 1000,
              retry_delay_ms: 500,
            },
            { iteration: 1, attempt: 2, duration_ms: 3000 },
          ]),
        });

        const [failed] = await screen.findAllByTestId("llm-call-row");
        const label = within(failed).getByTestId("llm-call-row-timing");
        expect(label).toHaveTextContent("Failed");

        await userEvent.hover(label);

        expect(await screen.findByRole("tooltip")).toHaveTextContent(
          `ExceptionInfo · Took ${formatDurationLong(1000)} · Retried after ${formatDurationLong(500)}`,
        );
      });

      it("shows the error of a failed LLM call on keyboard focus", async () => {
        setup({
          conversation: llmCallConversation([
            {
              iteration: 1,
              status: "error",
              error_class: "ExceptionInfo",
              duration_ms: 1000,
              retry_delay_ms: 500,
            },
            { iteration: 1, attempt: 2, duration_ms: 3000 },
          ]),
        });

        const detail = `ExceptionInfo · Took ${formatDurationLong(1000)} · Retried after ${formatDurationLong(500)}`;
        const [failed, succeeded] =
          await screen.findAllByTestId("llm-call-row");
        const button = within(failed).getByRole("button", {
          name: `Failed: ${detail}`,
        });
        act(() => button.focus());

        expect(button).toHaveFocus();
        expect(await screen.findByRole("tooltip")).toHaveTextContent(detail);
        // a call with no details has nothing to focus
        expect(within(succeeded).queryByRole("button")).not.toBeInTheDocument();
      });

      it("shows how long an aborted LLM call ran, or only its status when it has no end", async () => {
        setup({
          conversation: llmCallConversation([
            { iteration: 1, status: "aborted", duration_ms: 2000 },
            { iteration: 2, status: "aborted", duration_ms: null },
          ]),
        });

        const [withEnd, withoutEnd] =
          await screen.findAllByTestId("llm-call-row");
        expect(
          within(withEnd).getByTestId("llm-call-row-timing"),
        ).toHaveTextContent(`Aborted after ${formatDurationLong(2000)}`);
        expect(
          within(withoutEnd).getByTestId("llm-call-row-timing"),
        ).toHaveTextContent(/^Aborted$/);
      });

      it("shows no label for an LLM call that still runs", async () => {
        setup({
          conversation: llmCallConversation([
            { iteration: 1, status: "running", duration_ms: null },
          ]),
        });

        const [row] = await screen.findAllByTestId("llm-call-row");
        expect(
          within(row).queryByTestId("llm-call-row-timing"),
        ).not.toBeInTheDocument();
      });

      it("shows the LLM calls of the visible attempt only", async () => {
        setup({
          conversation: {
            ...createConversation([
              userMessage("u1", null, "count orders"),
              agentMessage("a1", "u1", "first try"),
              agentMessage("a2", "u1", "kept answer"),
            ]),
            timings: [
              createMessageTiming({
                message_id: "a1",
                llm_calls: [createLlmCallTiming({ started_at: at(2) })],
              }),
              createMessageTiming({ message_id: "a2", finished_at: at(30) }),
            ],
          },
        });

        expect(await screen.findByText("kept answer")).toBeInTheDocument();
        expect(screen.queryByTestId("llm-call-row")).not.toBeInTheDocument();

        await userEvent.click(
          screen.getByRole("button", { name: "Previous version" }),
        );

        expect(screen.getAllByTestId("llm-call-row")).toHaveLength(1);
        expect(getTimelineEntries().map(({ kind }) => kind)).toEqual([
          "user",
          "llm",
          "reply",
        ]);
      });
    });

    it("keeps the fork boundary in the transcript", async () => {
      setup({
        conversation: {
          ...createConversation([
            userMessage("u1", null, "hi"),
            agentMessage("a1", "u1", "inherited answer"),
            userMessage("u2", "a1", "follow up"),
            agentMessage("a2", "u2", "new answer"),
          ]),
          fork_boundary_message_id: "a1",
        },
      });

      expect(await screen.findByText("new answer")).toBeInTheDocument();
      expect(screen.getByTestId("metabot-fork-boundary")).toBeInTheDocument();
      expect(getTimelineEntries().map(({ kind }) => kind)).toEqual([
        "user",
        "reply",
        "user",
        "reply",
      ]);
    });
  });

  it("closes the sidebar when the same tool call is clicked again", async () => {
    setup({
      conversation: createConversation([
        userMessage("u1", null, "search orders"),
        agentMessage("a1", "u1", toolCallPart("a1"), "found 3 orders"),
      ]),
    });

    await screen.findByText("search");
    const toolCallRow = screen.getAllByTestId("metabot-chat-message")[1];

    await userEvent.click(within(toolCallRow).getByText("search"));
    expect(
      await screen.findByTestId("tool-call-details-sidebar"),
    ).toBeInTheDocument();

    await userEvent.click(within(toolCallRow).getByText("search"));

    expect(
      screen.queryByTestId("tool-call-details-sidebar"),
    ).not.toBeInTheDocument();
  });

  it("links each of the user's groups to the usage page filtered by that group", async () => {
    const group = createMockGroup({
      id: 42,
      name: "Analysts",
      magic_group_type: null,
    });
    setup({
      conversation: {
        ...createConversation([userMessage("u1", null, "hi")]),
        user: {
          id: 7,
          first_name: "Ada",
          last_name: "Lovelace",
          tenant_id: null,
        },
      },
      groups: [group],
      memberships: {
        7: [{ user_id: 7, group_id: group.id, membership_id: 1 }],
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Analysts/ }),
    );

    expect(screen.getByText("View a group's usage")).toBeInTheDocument();
    expect(screen.getByRole("menuitem", { name: /Analysts/ })).toHaveAttribute(
      "href",
      Urls.monitorAiAuditingUsage({ groupId: 42 }),
    );
  });

  describe("JSON download", () => {
    const CONVERSATION = createConversation([
      userMessage("u1", null, "count orders"),
      agentMessage("a1", "u1", "an answer"),
    ]);
    const DOWNLOAD_BUTTON = { name: "Download JSON" };

    beforeEach(() => {
      jest.useFakeTimers();
      jest.mocked(openSaveDialog).mockClear();
    });

    afterEach(() => {
      jest.useRealTimers();
    });

    function setupUser() {
      return userEvent.setup({ advanceTimers: jest.advanceTimersByTime });
    }

    // jsdom's Blob has no .text()
    function readBlobText(blob: Blob): Promise<string> {
      return new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(String(reader.result));
        reader.onerror = () => reject(reader.error);
        reader.readAsText(blob);
      });
    }

    async function waitForDownloadToFinish(button: HTMLElement) {
      await waitFor(() => {
        expect(button).not.toHaveAttribute("data-loading");
      });
      // Mantine removes the button loader in a timed transition after loading
      // stops. Run it now, or it updates state after the test ends.
      await act(() => jest.runAllTimersAsync());
      expect(button).toBeEnabled();
    }

    function lastSavedFile() {
      const lastCall = jest.mocked(openSaveDialog).mock.lastCall;
      if (!lastCall) {
        throw new Error("Nothing was downloaded");
      }
      const [fileName, blob] = lastCall;
      return { fileName, blob };
    }

    it("offers a JSON download of the conversation", async () => {
      setup({ conversation: CONVERSATION });

      expect(
        await screen.findByRole("button", DOWNLOAD_BUTTON),
      ).toBeInTheDocument();
    });

    it("downloads the conversation exactly as the API sent it, in a versioned JSON envelope", async () => {
      // As the backend writes it: Cheshire spells doubles 45.0 and
      // 1.23456789E7, and JSON.parse would round 9007199254740993.
      const responseText = JSON.stringify({
        ...CONVERSATION,
        total_tokens: 1,
      }).replace(
        '"total_tokens":1',
        '"total_tokens":9007199254740993,"cost":45.0,"rows":1.23456789E7',
      );
      setup({
        conversation: CONVERSATION,
        conversationResponseText: responseText,
      });

      const button = await screen.findByRole("button", DOWNLOAD_BUTTON);
      await setupUser().click(button);

      await waitForDownloadToFinish(button);
      expect(openSaveDialog).toHaveBeenCalledTimes(1);
      const { fileName, blob } = lastSavedFile();
      expect(fileName).toBe("metabot-conversation-convo-1.json");
      expect(blob.type).toBe("application/json");
      const text = await readBlobText(blob);
      expect(text).toMatch(
        /^\{"format":"metabase\.metabot-conversation","version":1,"description":"(?:[^"\\]|\\.)+","exported_at":"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z","metabase_version":"v1\.58\.0","conversation":/,
      );
      expect(text.endsWith(`"conversation":${responseText}}`)).toBe(true);
      expect(() => JSON.parse(text)).not.toThrow();
    });

    it("warns about personal data in a tooltip", async () => {
      setup({ conversation: CONVERSATION });
      const button = await screen.findByRole("button", DOWNLOAD_BUTTON);

      await setupUser().hover(button);

      expect(await screen.findByRole("tooltip")).toHaveTextContent(
        "The file may contain personal data about the conversation's users and rows from connected databases.",
      );
    });

    it("disables the button while the download is loading", async () => {
      setup({ conversation: CONVERSATION });
      const button = await screen.findByRole("button", DOWNLOAD_BUTTON);
      const response = defer<string>();
      setupMetabotConversationRawEndpoint(
        CONVERSATION.conversation_id,
        response.promise,
      );

      await setupUser().click(button);
      await waitFor(() => {
        expect(button).toHaveAttribute("data-loading", "true");
      });
      expect(button).toBeDisabled();
      response.resolve(JSON.stringify(CONVERSATION));

      await waitForDownloadToFinish(button);
      expect(openSaveDialog).toHaveBeenCalledTimes(1);
    });

    it("shows an error toast and saves nothing when the conversation cannot be fetched", async () => {
      setup({ conversation: CONVERSATION });
      const button = await screen.findByRole("button", DOWNLOAD_BUTTON);
      setupMetabotConversationEndpointError(CONVERSATION.conversation_id);

      await setupUser().click(button);

      expect(
        await screen.findByText("Couldn't export the conversation"),
      ).toBeInTheDocument();
      await waitForDownloadToFinish(button);
      expect(openSaveDialog).not.toHaveBeenCalled();
    });
  });
});

describe("formatTimelineDateTime", () => {
  it("should apply the date separator to the date style", () => {
    expect(
      formatTimelineDateTime("2024-03-05T14:07:09", {
        date_style: "YYYY/MM/DD",
        date_separator: "-",
        time_style: "HH:mm",
      }),
    ).toBe("2024-03-05, 14:07:09");
  });
});
