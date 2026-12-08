import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { MetabotAgentChainOfThoughtMessage } from "metabase/metabot/state";
import { isReasoningVisible } from "metabase/metabot/utils/reasoning-visibility";
import { checkNotNull } from "metabase/utils/types";
import { createMockDashboard } from "metabase-types/api/mocks";

import { MetabotChainOfThought } from "./MetabotChainOfThought";

const TEST_CONVERSATION_ID = "c1";
const OTHER_CONVERSATION_ID = "c2";

const chain = (
  overrides: Partial<MetabotAgentChainOfThoughtMessage>,
): MetabotAgentChainOfThoughtMessage => ({
  id: "chain-1",
  role: "agent",
  type: "chain_of_thought",
  steps: [],
  finished: false,
  ...overrides,
});

const setup = (
  message: MetabotAgentChainOfThoughtMessage,
  isStreaming: boolean,
) => {
  setupEnterprisePlugins();
  const settings = mockSettings({ "site-url": "http://localhost:3000" });
  fetchMock.get(
    "path:/api/dashboard/123",
    createMockDashboard({ id: 123, name: "Orders" }),
  );
  return renderWithProviders(
    <MetabotChainOfThought
      part={{ ...message, finished: !isStreaming }}
      conversationId={TEST_CONVERSATION_ID}
    />,
    { storeInitialState: createMockState({ settings }) },
  );
};

const expandChain = async () => {
  await userEvent.click(screen.getByTestId("metabot-chain-of-thought-header"));
};

const toggleReasoningStep = async (label: RegExp) => {
  const header = screen.getByTestId("metabot-chain-of-thought-header");
  const stepToggle = await waitFor(() =>
    checkNotNull(
      screen
        .getAllByRole("button", { name: label })
        .find((button) => button !== header),
    ),
  );
  await userEvent.click(stepToggle);
  return stepToggle;
};

afterEach(() => {
  delete window.overrideIsWithinIframe;
});

describe("MetabotChainOfThought", () => {
  it("shows Thinking for the empty shell while the turn is live", () => {
    setup(chain({ steps: [] }), true);
    expect(screen.getByText("Thinking")).toBeInTheDocument();
  });

  it("always offers the header toggle, even with no renderable steps", () => {
    setup(chain({ steps: [{ kind: "reasoning", text: "" }] }), true);
    expect(screen.getByText("Thinking")).toBeInTheDocument();
    expect(screen.getByRole("button")).toBeInTheDocument();
  });

  it("renders nothing for a settled chain with no steps", () => {
    setup(chain({ steps: [] }), false);
    expect(
      screen.queryByTestId("metabot-chain-of-thought"),
    ).not.toBeInTheDocument();
  });

  it("renders nothing for a settled chain whose steps are all non-renderable", () => {
    setup(
      chain({
        steps: [
          { kind: "reasoning", text: "" },
          { kind: "tool", id: "t1", name: "load_skill", status: "ended" },
        ],
      }),
      false,
    );
    expect(
      screen.queryByTestId("metabot-chain-of-thought"),
    ).not.toBeInTheDocument();
  });

  it("never surfaces reasoning text in the header, only Thinking", () => {
    setup(
      chain({
        steps: [
          { kind: "reasoning", text: "Exploring the schema\nmore detail here" },
        ],
      }),
      true,
    );
    const header = screen.getByRole("button", { name: /Thinking/ });
    expect(header).toHaveTextContent("Thinking");
    expect(header).not.toHaveTextContent("Exploring the schema");
  });

  it("shows the tool label as the headline when there is no reasoning", () => {
    setup(
      chain({
        steps: [
          { kind: "tool", id: "t1", name: "analyze_data", status: "started" },
        ],
      }),
      true,
    );
    expect(screen.getAllByText("Analyzing the data").length).toBeGreaterThan(0);
  });

  it("shows Worked on it, with no duration, once a tool-using turn settles", () => {
    setup(
      chain({
        steps: [
          { kind: "tool", id: "t1", name: "analyze_data", status: "ended" },
        ],
      }),
      false,
    );
    expect(screen.getByText("Worked on it")).toBeInTheDocument();
    expect(screen.queryByText(/Worked for/)).not.toBeInTheDocument();
  });

  it("swaps the verb to Thought for a settled thinking-only turn", () => {
    setup(
      chain({
        steps: [{ kind: "reasoning", text: "Weighing the join order" }],
      }),
      false,
    );
    expect(screen.getByText("Thought about it")).toBeInTheDocument();
    expect(screen.queryByText(/Worked/)).not.toBeInTheDocument();
    expect(screen.queryByText(/Thought for/)).not.toBeInTheDocument();
  });

  it("labels still-streaming reasoning Thinking and keeps it collapsed", () => {
    setup(
      chain({
        steps: [{ kind: "reasoning", text: "Weighing the join order" }],
      }),
      true,
    );
    expect(screen.getByRole("button", { name: /Thinking/ })).toHaveAttribute(
      "aria-expanded",
      "false",
    );
    expect(screen.queryByText("Thought about it")).not.toBeInTheDocument();
  });

  it("tucks a reasoning step under its own Thought about it collapse when it isn't alone", async () => {
    setup(
      chain({
        steps: [
          { kind: "reasoning", text: "Weighing the join order" },
          { kind: "tool", id: "t1", name: "analyze_data", status: "ended" },
        ],
      }),
      false,
    );
    await expandChain();
    // the header rolls up the whole turn ("Worked on it"); the reasoning keeps
    // its own "Thought about it" collapse row — click it to reveal the body
    expect(screen.getByText("Worked on it")).toBeInTheDocument();
    await userEvent.click(screen.getByText("Thought about it"));
    expect(screen.getByText("Weighing the join order")).toBeInTheDocument();
  });

  it("shows a lone thinking event inline, with no redundant collapse row", async () => {
    setup(
      chain({
        steps: [{ kind: "reasoning", text: "Weighing the join order" }],
      }),
      false,
    );
    // the header already rolls it up as "Thought about it"
    expect(screen.getByText("Thought about it")).toBeInTheDocument();
    await expandChain();
    // expanding shows the reasoning directly — the only "Thought about it" is the
    // header, not a second toggle repeating it
    expect(screen.getByText("Weighing the join order")).toBeInTheDocument();
    expect(screen.getAllByText("Thought about it")).toHaveLength(1);
  });

  it("wraps the streamed search object in the verb + tense", async () => {
    setup(
      chain({
        steps: [
          {
            kind: "tool",
            id: "t1",
            name: "search",
            // backend streams just the object (the query); the FE owns the verb
            title: "sales data",
            status: "ended",
          },
        ],
      }),
      false,
    );
    await userEvent.click(screen.getByRole("button"));
    expect(screen.getByText("Searched for sales data")).toBeInTheDocument();
  });

  it("renders a metabase:// link title as a clickable entity link", async () => {
    setup(
      chain({
        steps: [
          {
            kind: "tool",
            id: "t1",
            name: "read_resource",
            title: "[Orders](metabase://dashboard/123)",
            status: "ended",
          },
        ],
      }),
      false,
    );
    await userEvent.click(screen.getByRole("button"));
    // the row reads past tense with the entity inline ("Read Orders")
    expect(await screen.findByText("Read")).toHaveTextContent("Read Orders");
    expect(await screen.findByRole("link", { name: "Orders" })).toHaveAttribute(
      "href",
      expect.stringContaining("/dashboard/123"),
    );
  });

  it("labels a settled save_entity step with a clickable Saved link", async () => {
    setup(
      chain({
        steps: [
          {
            kind: "tool",
            id: "t1",
            name: "save_entity",
            // the link title only arrives once the saved card exists
            title: "[Sales by Month](metabase://dashboard/123)",
            status: "ended",
          },
        ],
      }),
      false,
    );
    await expandChain();
    expect(await screen.findByText("Saved")).toHaveTextContent(
      "Saved Sales by Month",
    );
    expect(await screen.findByText("Sales by Month")).toBeInTheDocument();
  });

  it("labels a running save_entity step with the generic Saving verb", () => {
    setup(
      chain({
        steps: [
          { kind: "tool", id: "t1", name: "save_entity", status: "started" },
        ],
      }),
      true,
    );
    // no link title yet (the card doesn't exist mid-save) -> the generic verb
    expect(screen.getAllByText("Saving").length).toBeGreaterThan(0);
  });

  it("keeps the top-level preview generic but names the entity in the active row", async () => {
    setup(
      chain({
        steps: [
          {
            kind: "tool",
            id: "t1",
            name: "read_resource",
            title: "[Orders](metabase://dashboard/123)",
            status: "started",
          },
        ],
      }),
      true,
    );
    // top level stays generic + plural, never the entity
    expect(screen.getByText("Reading resources")).toBeInTheDocument();
    // expand: the running row names the entity, in the present tense
    await userEvent.click(
      screen.getByRole("button", { name: /Reading resources/ }),
    );
    // the running row reads present tense with the entity inline ("Reading Orders")
    expect(await screen.findByText("Reading")).toHaveTextContent(
      "Reading Orders",
    );
    expect(await screen.findByText("Orders")).toBeInTheDocument();
  });

  it("labels a search step with its query and a muted result count", async () => {
    setup(
      chain({
        steps: [
          {
            kind: "tool",
            id: "t1",
            name: "search",
            title: "revenue",
            status: "ended",
            searchResults: {
              totalCount: 12,
              results: [
                {
                  id: 5,
                  type: "dashboard",
                  name: "Revenue Dashboard",
                  collection: { id: 3, name: "Finance" },
                },
                {
                  id: 9,
                  type: "table",
                  name: "orders",
                  display_name: "Orders",
                  database_id: 1,
                  database_name: "Sample DB",
                  database_schema: "PUBLIC",
                },
              ],
            },
          },
        ],
      }),
      false,
    );
    // expand the chain, then expand the search step's results collapse
    await expandChain();
    expect(screen.getByText(/Searched for revenue/)).toBeInTheDocument();
    expect(screen.getByText("12 results")).toBeInTheDocument();
    expect(screen.queryByText("Explored 12 entities")).not.toBeInTheDocument();
    await userEvent.click(screen.getByText("12 results"));
    expect(screen.getByText("Revenue Dashboard")).toBeInTheDocument();
    // collection context for a saved item
    expect(screen.getByText("Finance")).toBeInTheDocument();
    // tables prefer display_name, and show their database › schema
    expect(screen.getByText("Orders")).toBeInTheDocument();
    expect(screen.queryByText("orders")).not.toBeInTheDocument();
    expect(screen.getByText("Sample DB", { exact: false })).toBeInTheDocument();
    expect(screen.getByText("PUBLIC", { exact: false })).toBeInTheDocument();
  });

  it("links measures to the explorer and segments through their base table", async () => {
    setup(
      chain({
        steps: [
          {
            kind: "tool",
            id: "t1",
            name: "search",
            title: "revenue",
            status: "ended",
            searchResults: {
              totalCount: 2,
              results: [
                {
                  id: 7,
                  type: "measure",
                  name: "Total revenue",
                  database_id: 1,
                  table_id: 9,
                },
                {
                  id: 8,
                  type: "segment",
                  name: "Big orders",
                  database_id: 1,
                  table_id: 9,
                },
              ],
            },
          },
        ],
      }),
      false,
    );
    await expandChain();
    await userEvent.click(screen.getByText("2 results"));
    expect(
      screen.getByRole("link", { name: /Total revenue/, hidden: true }),
    ).toHaveAttribute("href", "/explore?measureId=7");
    expect(
      screen.getByRole("link", { name: /Big orders/, hidden: true }),
    ).not.toHaveAttribute("href", "/404");
  });

  it.each([
    { closeCount: 0, label: "No close matches" },
    { closeCount: 1, label: "1 close match" },
  ])(
    "labels weak rows when the summary says $label",
    async ({ closeCount, label }) => {
      const closeResults = closeCount
        ? [{ id: 1, type: "dashboard", name: "Orders" }]
        : [];
      const results = [
        ...closeResults,
        { id: 2, type: "dashboard", name: "Forecast", weak_match: true },
      ];
      setup(
        chain({
          steps: [
            {
              kind: "tool",
              id: "t1",
              name: "search",
              status: "ended",
              searchResults: {
                totalCount: results.length,
                results,
              },
            },
          ],
        }),
        false,
      );
      await expandChain();
      await userEvent.click(screen.getByText(label));
      expect(
        await screen.findByRole("link", { name: /Forecast.*Weak match/ }),
      ).toBeVisible();
      expect(screen.queryAllByRole("link", { name: /Orders$/ })).toHaveLength(
        closeCount,
      );
    },
  );

  it("labels an empty search with No results", async () => {
    setup(
      chain({
        steps: [
          {
            kind: "tool",
            id: "t1",
            name: "search",
            title: "revenue",
            status: "ended",
            searchResults: { totalCount: 0, results: [] },
          },
        ],
      }),
      false,
    );
    await expandChain();
    expect(screen.getByText(/Searched for revenue/)).toBeInTheDocument();
    expect(screen.getByText("No results")).toBeInTheDocument();
  });

  it("gives read_resource a real label and hides load_skill entirely", async () => {
    setup(
      chain({
        steps: [
          { kind: "tool", id: "t1", name: "read_resource", status: "ended" },
          { kind: "tool", id: "t2", name: "load_skill", status: "ended" },
        ],
      }),
      false,
    );
    await userEvent.click(screen.getByRole("button"));
    expect(screen.getByText("Read resource")).toBeInTheDocument();
    expect(screen.queryByText("Loading skill")).not.toBeInTheDocument();
    expect(screen.queryByText("Working")).not.toBeInTheDocument();
  });

  it("hides deliberately unlabeled tools instead of showing Working", async () => {
    setup(
      chain({
        steps: [
          {
            kind: "tool",
            id: "t1",
            name: "list_available_fields",
            status: "ended",
          },
          { kind: "tool", id: "t2", name: "search", status: "ended" },
        ],
      }),
      false,
    );
    await userEvent.click(screen.getByRole("button"));
    // no query object streamed, and settled -> the past-tense generic verb
    expect(screen.getByText("Searched")).toBeInTheDocument();
    expect(screen.queryByText("Working")).not.toBeInTheDocument();
  });

  it("flips a tool label to past tense once the step has ended", async () => {
    setup(
      chain({
        steps: [
          { kind: "tool", id: "t1", name: "analyze_data", status: "ended" },
        ],
      }),
      false,
    );
    await expandChain();
    expect(screen.getByText("Analyzed the data")).toBeInTheDocument();
    expect(screen.queryByText("Analyzing the data")).not.toBeInTheDocument();
  });

  describe("a construct_notebook_query step", () => {
    const buildStep = (
      status: "started" | "ended",
      args?: string,
    ): MetabotAgentChainOfThoughtMessage["steps"][number] => ({
      kind: "tool",
      id: "t1",
      name: "construct_notebook_query",
      status,
      args,
    });

    it("says it ran the query when its args set row_limit", async () => {
      setup(chain({ steps: [buildStep("ended", '{"row_limit":5}')] }), false);
      await expandChain();
      expect(screen.getByText("Created and ran a query")).toBeInTheDocument();
      expect(screen.queryByText("Created a query")).not.toBeInTheDocument();
    });

    it("shows the running label in the live header when row_limit is set", () => {
      setup(chain({ steps: [buildStep("started", '{"row_limit":1}')] }), true);
      expect(
        screen.getByRole("button", { name: /Creating and running a query/ }),
      ).toBeInTheDocument();
      expect(screen.queryByText("Creating a query")).not.toBeInTheDocument();
    });

    it.each([
      ["no args", undefined],
      ["args without row_limit", '{"source_entity":{"id":1}}'],
      ["a null row_limit", '{"row_limit":null}'],
      ["args that are not JSON", "{"],
    ])("keeps the plain labels for %s", async (_, args) => {
      const { unmount } = setup(
        chain({ steps: [buildStep("started", args)] }),
        true,
      );
      expect(
        screen.getByRole("button", { name: /Creating a query/ }),
      ).toBeInTheDocument();
      unmount();

      setup(chain({ steps: [buildStep("ended", args)] }), false);
      await expandChain();
      expect(screen.getByText("Created a query")).toBeInTheDocument();
      expect(screen.queryByText(/ran a query/)).not.toBeInTheDocument();
    });

    it("keeps the label of another tool whose args hold row_limit", async () => {
      setup(
        chain({
          steps: [
            {
              kind: "tool",
              id: "t1",
              name: "analyze_data",
              status: "ended",
              args: '{"row_limit":5}',
            },
          ],
        }),
        false,
      );
      await expandChain();
      expect(screen.getByText("Analyzed the data")).toBeInTheDocument();
    });
  });

  it("aggregates a burst of resource reads into one row", async () => {
    setup(
      chain({
        steps: [
          { kind: "tool", id: "r1", name: "read_resource", status: "ended" },
          { kind: "tool", id: "r2", name: "read_resource", status: "ended" },
          { kind: "tool", id: "r3", name: "read_resource", status: "ended" },
        ],
      }),
      false,
    );
    await expandChain();
    expect(screen.getByText("Read 3 resources")).toBeInTheDocument();
    expect(screen.queryByText("Reading resource")).not.toBeInTheDocument();
  });

  it("keeps a failed resource read out of the aggregated row", async () => {
    setup(
      chain({
        steps: [
          { kind: "tool", id: "r1", name: "read_resource", status: "ended" },
          { kind: "tool", id: "r2", name: "read_resource", status: "ended" },
          { kind: "tool", id: "r3", name: "read_resource", status: "errored" },
        ],
      }),
      false,
    );
    await expandChain();
    expect(screen.getByText("Read 2 resources")).toBeInTheDocument();
    expect(screen.getByText("Reading resource")).toBeInTheDocument();
    expect(screen.getByText("Failed")).toBeInTheDocument();
  });

  it("keeps reasoning and entity names out of embedded sessions", async () => {
    const message = chain({
      steps: [
        { kind: "reasoning", text: "Weighing the join order" },
        {
          kind: "tool",
          id: "t1",
          name: "search",
          title: "revenue",
          status: "ended",
          searchResults: {
            totalCount: 1,
            results: [
              {
                id: 9,
                type: "table",
                name: "orders",
                display_name: "Orders",
                database_id: 1,
                database_name: "Sample DB",
                database_schema: "PUBLIC",
              },
            ],
          },
        },
        {
          kind: "tool",
          id: "t2",
          name: "read_resource",
          title: "Orders",
          status: "ended",
        },
      ],
    });

    window.overrideIsWithinIframe = true;
    const { unmount } = setup(message, false);
    await expandChain();
    expect(screen.getByText("Searched")).toBeInTheDocument();
    expect(screen.getByText("Read resource")).toBeInTheDocument();
    expect(screen.queryByText("Thought about it")).not.toBeInTheDocument();
    expect(screen.queryByText("1 result")).not.toBeInTheDocument();
    expect(screen.queryByText(/Orders/)).not.toBeInTheDocument();
    unmount();

    delete window.overrideIsWithinIframe;
    setup(message, false);
    await expandChain();
    await userEvent.click(screen.getByText("Thought about it"));
    expect(screen.getByText("Weighing the join order")).toBeInTheDocument();
    expect(screen.getByText(/Searched for revenue/)).toBeInTheDocument();
    expect(screen.getByText("Read Orders")).toBeInTheDocument();
    await userEvent.click(screen.getByText("1 result"));
    expect(screen.getByText("Sample DB", { exact: false })).toBeInTheDocument();
  });

  describe("reasoning visibility", () => {
    it("marks reasoning visible only while the header and the active step are open", async () => {
      const message = chain({
        steps: [{ kind: "reasoning", text: "Weighing the join order" }],
      });
      const { rerender, unmount } = setup(message, true);
      expect(isReasoningVisible(TEST_CONVERSATION_ID)).toBe(false);

      await expandChain();
      expect(isReasoningVisible(TEST_CONVERSATION_ID)).toBe(false);

      await toggleReasoningStep(/Thinking/);
      expect(isReasoningVisible(TEST_CONVERSATION_ID)).toBe(true);
      expect(isReasoningVisible(OTHER_CONVERSATION_ID)).toBe(false);

      await expandChain();
      expect(isReasoningVisible(TEST_CONVERSATION_ID)).toBe(false);

      await expandChain();
      expect(isReasoningVisible(TEST_CONVERSATION_ID)).toBe(true);

      rerender(
        <MetabotChainOfThought
          part={{ ...message, finished: true }}
          conversationId={TEST_CONVERSATION_ID}
        />,
      );
      expect(isReasoningVisible(TEST_CONVERSATION_ID)).toBe(false);

      unmount();
      expect(isReasoningVisible(TEST_CONVERSATION_ID)).toBe(false);
    });

    it("does not mark an inactive reasoning step visible", async () => {
      setup(
        chain({
          steps: [
            { kind: "reasoning", text: "First thought" },
            { kind: "tool", id: "t1", name: "analyze_data", status: "ended" },
            { kind: "reasoning", text: "Second thought" },
          ],
        }),
        true,
      );

      await expandChain();
      const firstStep = await toggleReasoningStep(/Thought about it/);
      expect(firstStep).toHaveAttribute("aria-expanded", "true");
      expect(isReasoningVisible(TEST_CONVERSATION_ID)).toBe(false);
    });
  });
});
