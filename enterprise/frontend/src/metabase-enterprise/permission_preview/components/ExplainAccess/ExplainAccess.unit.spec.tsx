import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupCollectionByIdEndpoint,
  setupDashboardEndpoints,
  setupDashboardNotFoundEndpoint,
  setupDatabaseListEndpoint,
  setupPermissionDebugEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, within } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type {
  PermissionDebugAction,
  PermissionDebugAnswer,
  PermissionDebugCollection,
  PermissionDebugDownload,
  PermissionDebugReasons,
  PermissionDebugTable,
  UserId,
} from "metabase-types/api";
import {
  createMockCard,
  createMockCollection,
  createMockDashboard,
  createMockDatabase,
} from "metabase-types/api/mocks";

import type { PreviewTarget } from "../types";

import { ExplainAccess } from "./ExplainAccess";
import {
  GROUP_TARGET,
  USER_TARGET,
  createAnswer,
  createCollection,
  createGroupValue,
  createImpersonation,
  createRoute,
  createSandbox,
  createTable,
} from "./fixtures";

type Answers = Partial<
  Record<
    PermissionDebugAction,
    PermissionDebugAnswer | Promise<PermissionDebugAnswer> | number
  >
>;

interface SetupOpts {
  item?: string;
  answers?: Answers;
  target?: PreviewTarget;
  /** `null` while the preview hasn't started */
  userId?: UserId | null;
}

function setup({
  item = "question/12",
  answers = {},
  target = USER_TARGET,
  userId = 2,
}: SetupOpts = {}) {
  setupCardEndpoints(createMockCard({ id: 12, name: "Orders by state" }));
  setupPermissionDebugEndpoints({
    "card/read": createAnswer({ reasons: { collection: createCollection() } }),
    "card/query": withTables({}),
    "card/download-data": withDownload({
      kind: "query-builder",
      value: "one-million-rows",
    }),
    "dashboard/read": createAnswer({
      reasons: { collection: createCollection() },
    }),
    "dashboard/query": withTables({}),
    ...answers,
  });
  setupDashboardEndpoints(
    createMockDashboard({ id: 3, name: "Sales dashboard" }),
  );
  setupCollectionByIdEndpoint({
    collections: [
      createMockCollection({ id: 5, name: "Sales reports" }),
      createMockCollection({ id: "root", name: "Our analytics" }),
    ],
  });

  function renderItem(item: string) {
    return (
      <ExplainAccess
        target={target}
        userId={userId ?? undefined}
        item={item}
        isSheet={false}
        onClose={jest.fn()}
      />
    );
  }
  const { rerender } = renderWithProviders(renderItem(item));

  return { showItem: (item: string) => rerender(renderItem(item)) };
}

/** The answer of a run check, over one table the person can see in full */
function withTables(
  reasons: PermissionDebugReasons,
  opts: Partial<PermissionDebugAnswer> = {},
) {
  return createAnswer({
    reasons: { tables: [createTable()], ...reasons },
    ...opts,
  });
}

/** The answer of a download check, which carries what an export gets */
function withDownload(
  download: PermissionDebugDownload,
  opts: Partial<PermissionDebugAnswer> = {},
) {
  return createAnswer({ reasons: { download }, ...opts });
}

/** A sentence whose values are in code elements, so its text is split up */
function sentence(text: string) {
  return (_content: string, element: Element | null) =>
    element?.textContent === text &&
    element.querySelector("code") != null &&
    element.querySelector("p, div") == null;
}

/** The innermost element with this text, which an attribute chip splits up */
function chipText(text: string) {
  return (_content: string, element: Element | null) =>
    element?.textContent === text &&
    Array.from(element.children).every((child) => child.textContent !== text);
}

const SANDBOXED = createTable({ sandboxes: [createSandbox()] });
const SQL_SENTENCE = "Row and column security never applies to SQL questions.";

describe("ExplainAccess", () => {
  it("shows an error instead of a verdict when the run check fails", async () => {
    setup({ answers: { "card/query": 500 } });

    expect(
      await screen.findByText("Couldn't explain this access."),
    ).toBeInTheDocument();
    expect(screen.queryByText(/Sandy Sales can/)).not.toBeInTheDocument();
  });

  it("says it can't explain the access to a dashboard that fails to load", async () => {
    setupDashboardNotFoundEndpoint(createMockDashboard({ id: 3 }));
    setup({ item: "dashboard/3" });

    expect(
      await screen.findByText("Couldn't explain this access."),
    ).toBeInTheDocument();
    expect(screen.queryByText(/Sandy Sales can/)).not.toBeInTheDocument();
  });

  it("explains a group's question as the group's stand-in user after the preview starts", async () => {
    setup({ target: GROUP_TARGET, userId: 100 });

    expect(
      await screen.findByText("A member of Sales can see this question."),
    ).toBeInTheDocument();
    expect(screen.getByText("as a member of Sales")).toBeInTheDocument();
    expect(
      fetchMock.callHistory
        .calls("path:/api/ee/permission_debug")
        .map((call) => new URL(call.url).searchParams.get("user_id")),
    ).toEqual(["100", "100", "100"]);
  });

  it("requests no explanation before a group's preview starts", async () => {
    setup({ target: GROUP_TARGET, userId: null });

    expect(await screen.findByText("Orders by state")).toBeInTheDocument();
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls("path:/api/ee/permission_debug"),
    ).toHaveLength(0);
  });

  it("says the person can see the question, and names the group that gives collection access", async () => {
    setup();

    expect(
      await screen.findByText("Sandy Sales can see this question."),
    ).toBeInTheDocument();
    expect(screen.getByText("Orders by state")).toBeInTheDocument();
    expect(screen.getByText("as Sandy Sales")).toBeInTheDocument();
    expect(screen.getByText("Sales reports")).toBeInTheDocument();
    expect(screen.getByText("Curate")).toBeInTheDocument();
    expect(screen.getAllByText("from Sales")).not.toHaveLength(0);
    expect(screen.getByText("Can view")).toBeInTheDocument();
    expect(screen.queryByText(SQL_SENTENCE)).not.toBeInTheDocument();
  });

  it("says only that the person can't open the question, and names the collection with No access", async () => {
    const denied = createAnswer({
      decision: "denied",
      reasons: { collection: createCollection({ value: "none" }) },
    });
    setup({ answers: { "card/read": denied } });

    expect(
      await screen.findByText("Sandy Sales can't open this question."),
    ).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.getByText("No access")).toBeInTheDocument();
    expect(screen.getByText("Data in this question")).toBeInTheDocument();
  });

  it("says the person can open the question but not see its results, and shows the blocked table", async () => {
    const blocked = createTable({
      "view-data": { value: "blocked", groups: [] },
    });
    setup({
      answers: {
        "card/query": createAnswer({
          decision: "denied",
          reasons: { tables: [blocked] },
        }),
      },
    });

    expect(
      await screen.findByText(
        "Sandy Sales can open this question but can't see its results.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Blocked")).toBeInTheDocument();
  });

  it("shows each filter of a filtered table as attribute, value and column, with the group that set it", async () => {
    setup({
      answers: {
        "card/query": createAnswer({
          segment: ["sandboxed"],
          reasons: { tables: [SANDBOXED] },
        }),
      },
    });

    expect(
      await screen.findByText("Row and column security"),
    ).toBeInTheDocument();
    expect(screen.getByText("category:")).toBeInTheDocument();
    expect(screen.getByText("Gizmo")).toBeInTheDocument();
    expect(screen.getByText("→ Products.Category")).toBeInTheDocument();
    expect(screen.getByText("Rules set by Sales")).toBeInTheDocument();
  });

  it("leaves 8px between a table rule's label and its value, as core's read-only labels do", async () => {
    setup({
      answers: {
        "card/query": withTables({ tables: [SANDBOXED] }),
      },
    });

    await userEvent.click(
      await screen.findByRole("button", {
        name: "Orders: Row and column security",
      }),
    );

    expect(await screen.findByText("Set by")).toHaveStyle({
      marginBottom: "var(--mantine-spacing-sm)",
    });
  });

  it.each<{ rule: string; reasons: PermissionDebugReasons; text: string }>([
    {
      rule: "the role a connection impersonation uses",
      reasons: { impersonations: [createImpersonation()] },
      text: "Impersonation: connects as the role sales_reader, set by db_role.",
    },
    {
      rule: "the database that routing picks, and the attribute that picks it",
      reasons: { routes: [createRoute()] },
      text: "Database routing: queries go to East warehouse, picked by region = east.",
    },
  ])("names $rule", async ({ reasons, text }) => {
    setup({ answers: { "card/query": withTables(reasons) } });

    expect(await screen.findByText(sentence(text))).toBeInTheDocument();
  });

  it("leaves 8px between a routed table's row and its routing line, as between an impersonated table's row and its rules", async () => {
    setup({
      answers: { "card/query": withTables({ routes: [createRoute()] }) },
    });

    const notes = await screen.findByTestId("connection-notes");
    expect(
      within(notes).getByText(
        sentence(
          "Database routing: queries go to East warehouse, picked by region = east.",
        ),
      ),
    ).toBeInTheDocument();
    expect(notes).toHaveStyle({
      marginTop: "var(--mantine-spacing-sm)",
    });
  });

  it.each<{ line: string; reasons: PermissionDebugReasons; text: string }>([
    {
      line: "an impersonation whose attribute isn't set",
      reasons: {
        impersonations: [
          createImpersonation({ value: null, "missing?": true }),
        ],
      },
      text: "Impersonation: db_role:No value",
    },
    {
      line: "an impersonation whose attribute is blank",
      reasons: { impersonations: [createImpersonation({ value: " " })] },
      text: "Impersonation: db_role:No value",
    },
    {
      line: "a route whose attribute isn't set",
      reasons: {
        routes: [
          createRoute({
            value: null,
            status: "missing-value",
            "destination-id": null,
            "destination-name": null,
          }),
        ],
      },
      text: "Database routing: region:No value",
    },
    {
      line: "a route whose value matches no database",
      reasons: {
        routes: [
          createRoute({
            value: "west",
            status: "no-destination",
            "destination-id": null,
            "destination-name": null,
          }),
        ],
      },
      text: "Database routing: region:west",
    },
    {
      line: "a route whose attribute is empty",
      reasons: {
        routes: [
          createRoute({
            value: "",
            status: "missing-value",
            "destination-id": null,
            "destination-name": null,
          }),
        ],
      },
      text: "Database routing: region:No value",
    },
    {
      line: "a rule whose attribute is empty",
      reasons: {
        tables: [
          createTable({
            sandboxes: [
              createSandbox({
                filters: [
                  {
                    attribute: "state",
                    value: "",
                    column: "People.State",
                    "missing?": true,
                  },
                ],
              }),
            ],
          }),
        ],
      },
      text: "state:No value",
    },
  ])(
    "shows just the attribute and its value for $line",
    async ({ reasons, text }) => {
      setup({ answers: { "card/query": withTables(reasons) } });

      expect(await screen.findByText(chipText(text))).toBeInTheDocument();
    },
  );

  it("shows Can't tell on Download when Run can't tell, and expanding it lists each table the question reads and marks the one that sets the limit", async () => {
    const people = createTable({
      "table-id": 2,
      name: "People",
      "download-results": {
        value: "ten-thousand-rows",
        groups: [createGroupValue("Sales", "ten-thousand-rows", true)],
      },
    });
    setup({
      answers: {
        "card/query": withTables({ tables: [createTable(), people] }),
        "card/download-data": withDownload(
          { kind: "query-builder", value: "ten-thousand-rows" },
          { decision: "undecided" },
        ),
      },
    });

    const results = await screen.findByRole("button", {
      name: /Query builder results$/,
    });
    expect(screen.getByText("Can't tell")).toBeInTheDocument();
    expect(screen.queryByText("Up to 10,000 rows")).not.toBeInTheDocument();
    expect(
      screen.getByText(
        "Download access depends on whether they can see the results.",
      ),
    ).toBeInTheDocument();

    await userEvent.click(results);

    expect(
      screen.getByText(
        "The question gets the lowest level among the tables it reads. Each table's level is the best that any of the person's groups gives it.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("1 million rows")).toBeInTheDocument();
    expect(screen.getByText("10 thousand rows")).toBeInTheDocument();
    expect(screen.getByText("from Sales · sets the limit")).toBeInTheDocument();
  });

  it("lists every group on a table that no group can download from", async () => {
    const closed = createTable({
      "download-results": { value: "no", groups: [] },
    });
    setup({
      answers: {
        "card/query": withTables({ tables: [closed] }),
        "card/download-data": withDownload(
          { kind: "query-builder", value: "no" },
          { decision: "denied" },
        ),
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /Query builder results$/ }),
    );

    expect(
      screen.getByText("from every group · sets the limit"),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("They can't download these results."),
    ).not.toBeInTheDocument();
  });

  it("shows Can't tell on a SQL question's Download when Run can't tell, and expanding it shows the table that limits each group", async () => {
    setup({
      answers: {
        "card/download-data": withDownload(
          {
            kind: "sql",
            value: "one-million-rows",
            groups: [
              {
                "group-id": 9,
                "group-name": "Sales",
                value: "one-million-rows",
                "limiting-table": null,
              },
              {
                "group-id": 10,
                "group-name": "Support",
                value: "ten-thousand-rows",
                "limiting-table": "Products",
              },
              {
                "group-id": 1,
                "group-name": "All Users",
                value: "no",
                "limiting-table": null,
              },
            ],
          },
          { decision: "undecided" },
        ),
      },
    });

    const results = await screen.findByRole("button", { name: /SQL results$/ });
    expect(screen.getByText("Can't tell")).toBeInTheDocument();
    expect(screen.queryByText("Up to 1 million rows")).not.toBeInTheDocument();

    await userEvent.click(results);

    expect(
      screen.getByText(
        "Each group gets its lowest level on any table in the database. The best group's level applies.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("every table allows it")).toBeInTheDocument();
    expect(screen.getByText("because of Products")).toBeInTheDocument();
    expect(screen.getByText("set on every table")).toBeInTheDocument();
  });

  it("shows No downloads when the download is refused, even if the tables allow it", async () => {
    setup({
      answers: {
        "card/download-data": withDownload(
          { kind: "query-builder", value: "one-million-rows" },
          { decision: "denied" },
        ),
      },
    });

    const results = await screen.findByRole("button", {
      name: /Query builder results$/,
    });
    expect(screen.getByText("No downloads")).toBeInTheDocument();

    await userEvent.click(results);

    expect(
      screen.getByText("They can't download these results."),
    ).toBeInTheDocument();
  });

  it("shows a table as filtered when its rule's attribute isn't set and the query can't be prepared", async () => {
    const table = createTable({
      sandboxes: [
        createSandbox({
          filters: [
            {
              attribute: "state",
              value: null,
              column: "People.State",
              "missing?": true,
            },
          ],
        }),
      ],
    });
    setup({
      answers: {
        "card/query": createAnswer({
          decision: "undecided",
          reasons: { tables: [table] },
        }),
      },
    });

    expect(
      await screen.findByText("Row and column security"),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        chipText("Can't tell if Sandy Sales can see this question."),
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByText("Check the preview to see what they get."),
    ).toHaveStyle({ marginTop: "var(--mantine-spacing-sm)" });

    await userEvent.hover(
      screen.getByRole("button", { name: "About results we can't tell" }),
    );

    expect(
      await screen.findByText("uses another saved question, model, or metric"),
    ).toBeInTheDocument();
    expect(screen.getByText("is written in SQL")).toBeInTheDocument();
    expect(
      screen.getByText("reads a table that's been removed from the database"),
    ).toBeInTheDocument();
    expect(screen.getByText("state:")).toBeInTheDocument();
    expect(screen.getByText("No value")).toBeInTheDocument();
    expect(screen.getByText("Rules set by Sales")).toBeInTheDocument();
    expect(screen.queryByText("Can view")).not.toBeInTheDocument();
  });

  it("says Create queries varies by table when the tables differ", async () => {
    setup({
      answers: {
        "card/query": withTables({
          tables: [
            createTable(),
            createTable({
              "table-id": 2,
              name: "People",
              "create-queries": { value: "no", groups: [] },
            }),
          ],
        }),
      },
    });

    expect(await screen.findByText("Varies by table")).toBeInTheDocument();
  });

  it.each<{ case: string; reasons: PermissionDebugReasons; status: string }>([
    {
      case: "a row and column security rule",
      reasons: { tables: [SANDBOXED] },
      status: "Row and column security",
    },
    {
      case: "an enforced impersonation",
      reasons: { impersonations: [createImpersonation()] },
      status: "Impersonated",
    },
    { case: "no rule", reasons: {}, status: "Can view" },
  ])(
    "on a SQL question, shows a table with $case as $status, and says row and column security never applies to SQL",
    async ({ reasons, status }) => {
      setup({
        answers: {
          "card/query": withTables({
            "sql-cards": [
              { "card-id": 12, name: "Orders by state", "db-id": 1 },
            ],
            ...reasons,
          }),
        },
      });

      expect(await screen.findByText(status)).toBeInTheDocument();
      expect(screen.getByText(SQL_SENTENCE)).toBeInTheDocument();
      expect(screen.queryAllByText("Rules set by Sales")).toHaveLength(
        status === "Can view" ? 0 : 1,
      );
    },
  );

  it("clears the old verdict while the next question loads, and asks for a question on other pages", async () => {
    const held = defer<PermissionDebugAnswer>();
    const { showItem } = setup();
    expect(
      await screen.findByText("Sandy Sales can see this question."),
    ).toBeInTheDocument();

    setupCardEndpoints(createMockCard({ id: 34, name: "Another question" }));
    fetchMock.modifyRoute("permission-debug-card/query", {
      response: held.promise,
    });
    showItem("question/34");

    expect(await screen.findByText("Loading...")).toBeInTheDocument();
    expect(
      screen.queryByText("Sandy Sales can see this question."),
    ).not.toBeInTheDocument();

    held.resolve(withTables({}));
    expect(
      await screen.findByText("Sandy Sales can see this question."),
    ).toBeInTheDocument();
    expect(screen.getByText("Another question")).toBeInTheDocument();

    showItem("collection/all");

    expect(
      screen.getByText(
        "Open a question, dashboard or collection to see why they can or can't open it.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Sandy Sales can see this question."),
    ).not.toBeInTheDocument();
  });

  it.each([
    {
      cards: "some",
      blocked: 1,
      text: "Sandy Sales can open this dashboard but can't see 1 of its 3 cards.",
    },
    {
      cards: "all",
      blocked: 3,
      text: "Sandy Sales can open this dashboard but can't see any of its cards.",
    },
  ])(
    "says the person can't see $cards of the dashboard's cards",
    async ({ blocked, text }) => {
      setup({
        item: "dashboard/3",
        answers: {
          "dashboard/query": withTables(
            {},
            {
              decision: "denied",
              data: { "cards-total": 3, "cards-blocked": blocked },
            },
          ),
        },
      });

      expect(await screen.findByText(text)).toBeInTheDocument();
      expect(screen.getByText("Sales dashboard")).toBeInTheDocument();
      expect(screen.getByText("Data in this dashboard")).toBeInTheDocument();
    },
  );

  it("lists SQL cards on a dashboard as not filtered by row and column security", async () => {
    setup({
      item: "dashboard/3",
      answers: {
        "dashboard/query": withTables({
          "sql-cards": [
            { "card-id": 12, name: "Orders by state", "db-id": 1 },
            { "card-id": 13, name: "Orders by month", "db-id": 1 },
          ],
        }),
      },
    });

    const sqlCards = await screen.findByRole("button", {
      name: /2 SQL cards$/,
    });
    expect(screen.getByText("Not filtered")).toBeInTheDocument();
    expect(screen.getByText(SQL_SENTENCE)).toBeInTheDocument();
    expect(screen.queryByText("Orders by month")).not.toBeInTheDocument();

    await userEvent.click(sqlCards);

    expect(screen.getByText("Orders by state")).toBeInTheDocument();
    expect(screen.getByText("Orders by month")).toBeInTheDocument();
  });

  it("shows Can't tell on a dashboard's downloads when Run can't tell, and expands them into each question and the tables it reads", async () => {
    const people = createTable({
      "table-id": 2,
      name: "People",
      "download-results": {
        value: "no",
        groups: [createGroupValue("Sales", "no")],
      },
    });
    setup({
      item: "dashboard/3",
      answers: {
        "dashboard/query": withTables(
          {
            tables: [createTable(), people],
            downloads: {
              cards: [
                {
                  "card-id": 12,
                  name: "Orders over time",
                  value: "one-million-rows",
                  "table-ids": [1],
                },
                {
                  "card-id": 13,
                  name: "Customers",
                  value: "no",
                  "table-ids": [2],
                },
              ],
              databases: [],
            },
          },
          { decision: "undecided" },
        ),
      },
    });

    const results = await screen.findByRole("button", {
      name: /Query builder results · 2$/,
    });
    expect(screen.getByText("Can't tell")).toBeInTheDocument();
    expect(screen.queryByText("Varies by question")).not.toBeInTheDocument();
    expect(
      screen.getByText(
        "Download access depends on whether they can see the results.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /SQL results/ }),
    ).not.toBeInTheDocument();

    await userEvent.click(results);

    expect(screen.getByText("Up to 1 million rows")).toBeInTheDocument();
    expect(screen.getByText("No downloads")).toBeInTheDocument();

    await userEvent.click(screen.getByRole("button", { name: /Customers$/ }));

    expect(
      screen.getByText("from every group · sets the limit"),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "People: No" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("They can't download these results."),
    ).not.toBeInTheDocument();
  });

  it("guard: shows No downloads, not Can't tell, when Run can't tell but every question's level is No", async () => {
    setup({
      item: "dashboard/3",
      answers: {
        "dashboard/query": withTables(
          {
            tables: [createTable()],
            downloads: {
              cards: [
                {
                  "card-id": 12,
                  name: "Orders over time",
                  value: "no",
                  "table-ids": [1],
                },
              ],
              databases: [],
            },
          },
          { decision: "undecided" },
        ),
      },
    });

    expect(
      await screen.findByRole("button", { name: /Query builder results · 1$/ }),
    ).toBeInTheDocument();
    expect(screen.getByText("No downloads")).toBeInTheDocument();
    expect(screen.queryByText("Can't tell")).not.toBeInTheDocument();
    expect(
      screen.queryByText(
        "Download access depends on whether they can see the results.",
      ),
    ).not.toBeInTheDocument();
  });

  it.each<{
    refusal: string;
    read: PermissionDebugAnswer["decision"];
    value: string;
    opens: RegExp[];
  }>([
    {
      refusal: "a question they can't read",
      read: "allow",
      value: "no",
      opens: [/Query builder results · 1$/, /Orders over time$/],
    },
    {
      refusal: "a dashboard they can't open",
      read: "denied",
      value: "one-million-rows",
      opens: [/Query builder results · 1$/],
    },
  ])(
    "says nothing downloads from $refusal, though its tables allow it",
    async ({ read, value, opens }) => {
      setup({
        item: "dashboard/3",
        answers: {
          "dashboard/read": createAnswer({
            decision: read,
            reasons: { collection: createCollection() },
          }),
          "dashboard/query": withTables({
            downloads: {
              cards: [
                {
                  "card-id": 12,
                  name: "Orders over time",
                  value,
                  "table-ids": [1],
                },
              ],
              databases: [],
            },
          }),
        },
      });

      await screen.findByRole("button", { name: opens[0] });
      expect(screen.getByText("No downloads")).toBeInTheDocument();

      for (const name of opens) {
        await userEvent.click(screen.getByRole("button", { name }));
      }

      expect(
        screen.getByText("They can't download these results."),
      ).toBeInTheDocument();
    },
  );

  it("expands SQL downloads directly to groups when the dashboard has one database", async () => {
    setup({
      item: "dashboard/3",
      answers: {
        "dashboard/query": withTables({
          downloads: {
            cards: [],
            databases: [
              {
                "db-id": 1,
                cards: 2,
                value: "ten-thousand-rows",
                groups: [
                  {
                    "group-id": 9,
                    "group-name": "Sales",
                    value: "ten-thousand-rows",
                    "limiting-table": "Products",
                  },
                ],
              },
            ],
          },
        }),
      },
    });

    const results = await screen.findByRole("button", {
      name: /SQL results · 2$/,
    });
    expect(screen.getByText("Up to 10,000 rows")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Query builder results/ }),
    ).not.toBeInTheDocument();

    await userEvent.click(results);

    expect(screen.getByText("because of Products")).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Sample Database/ }),
    ).not.toBeInTheDocument();
  });

  it("groups SQL downloads by database when the dashboard has several", async () => {
    const groups = [
      {
        "group-id": 9,
        "group-name": "Sales",
        value: "one-million-rows",
        "limiting-table": null,
      },
    ];
    setup({
      item: "dashboard/3",
      answers: {
        "dashboard/query": withTables({
          tables: [
            createTable(),
            createTable({
              "table-id": 2,
              "db-id": 2,
              "db-name": "Warehouse",
              name: "Stock",
            }),
          ],
          downloads: {
            cards: [],
            databases: [
              { "db-id": 1, cards: 2, value: "ten-thousand-rows", groups },
              { "db-id": 2, cards: 1, value: "one-million-rows", groups },
            ],
          },
        }),
      },
    });

    const results = await screen.findByRole("button", {
      name: /SQL results · 3$/,
    });
    expect(screen.getByText("Varies by database")).toBeInTheDocument();

    await userEvent.click(results);

    expect(
      screen.getByRole("button", { name: /Sample Database · 2$/ }),
    ).toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: /Warehouse$/ }));

    expect(screen.getByText("every table allows it")).toBeInTheDocument();
  });

  it("names a SQL download's database Warehouse when no table of the answer is in Warehouse", async () => {
    const groups = [
      {
        "group-id": 9,
        "group-name": "Sales",
        value: "one-million-rows",
        "limiting-table": null,
      },
    ];
    setupDatabaseListEndpoint([
      createMockDatabase({ id: 1, name: "Sample Database" }),
      createMockDatabase({ id: 2, name: "Warehouse" }),
    ]);
    setup({
      item: "dashboard/3",
      answers: {
        "dashboard/query": withTables({
          tables: [createTable()],
          downloads: {
            cards: [],
            databases: [
              { "db-id": 1, cards: 2, value: "ten-thousand-rows", groups },
              { "db-id": 2, cards: 1, value: "one-million-rows", groups },
            ],
          },
        }),
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: /SQL results · 3$/ }),
    );

    expect(
      screen.getByRole("button", { name: /Sample Database · 2$/ }),
    ).toBeInTheDocument();
    expect(
      await screen.findByRole("button", { name: /Warehouse$/ }),
    ).toBeInTheDocument();
  });

  it.each<{
    collection: string;
    opts: Partial<PermissionDebugCollection>;
    verdict: string;
    status: string;
    name: string;
  }>([
    {
      collection: "a collection they can curate",
      opts: {},
      verdict: "Sandy Sales can curate this collection.",
      status: "Curate",
      name: "Sales reports",
    },
    {
      collection: "a collection they can view",
      opts: { value: "view" },
      verdict: "Sandy Sales can view this collection.",
      status: "View",
      name: "Sales reports",
    },
    {
      collection: "a collection they have no access to",
      opts: { value: "none" },
      verdict: "Sandy Sales can't open this collection.",
      status: "No access",
      name: "Sales reports",
    },
    {
      collection: "their own personal collection",
      opts: {
        "personal?": true,
        "by-rule": true,
        groups: [createGroupValue("All Users", "none")],
      },
      verdict: "Sandy Sales can curate this collection.",
      status: "Curate",
      name: "Sandy Sales's personal collection",
    },
  ])(
    "explains the access to $collection",
    async ({ opts, verdict, status, name }) => {
      setup({
        item: "collection/5",
        answers: {
          "collection/read": createAnswer({
            reasons: { collection: createCollection(opts) },
          }),
        },
      });

      expect(await screen.findByText(verdict)).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: `${name}: ${status}` }),
      ).toBeInTheDocument();
    },
  );

  it("explains access to the Our analytics collection and expands each group's permission", async () => {
    setup({
      item: "collection/root",
      answers: {
        "collection/read": createAnswer({
          reasons: {
            collection: createCollection({
              "collection-id": null,
              name: "Our analytics",
            }),
          },
        }),
      },
    });

    expect(
      await screen.findByText("Sandy Sales can curate this collection."),
    ).toBeInTheDocument();
    expect(
      fetchMock.callHistory
        .calls("path:/api/ee/permission_debug")
        .map((call) => new URL(call.url).searchParams.get("model_id")),
    ).toEqual(["root"]);

    await userEvent.click(
      screen.getByRole("button", { name: "Our analytics: Curate" }),
    );

    expect(
      screen.getByText(
        "Sandy Sales has Curate access to Our analytics, from Sales.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Groups")).toBeInTheDocument();
    expect(
      screen.getByText("The most permissive group applies."),
    ).toBeInTheDocument();
  });

  it("explains that the person can't open a collection", async () => {
    setup({
      item: "collection/5",
      answers: {
        "collection/read": createAnswer({
          reasons: {
            collection: createCollection({
              value: "none",
              groups: [createGroupValue("Sales", "none")],
            }),
          },
        }),
      },
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Sales reports: No access" }),
    );

    expect(
      screen.getByText("Sandy Sales can't open Sales reports."),
    ).toBeInTheDocument();
  });

  it("doesn't attribute rule-based access to groups when no group grants it", async () => {
    setup({
      item: "collection/5",
      answers: {
        "collection/read": createAnswer({
          reasons: {
            collection: createCollection({
              "personal?": true,
              "by-rule": true,
              groups: [createGroupValue("All Users", "none")],
            }),
          },
        }),
      },
    });

    await userEvent.click(
      await screen.findByRole("button", {
        name: "Sandy Sales's personal collection: Curate",
      }),
    );

    expect(
      screen.getByText(
        "Sandy Sales has Curate access to Sandy Sales's personal collection, by rule.",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByText("Groups")).not.toBeInTheDocument();
    expect(screen.queryByText(/in every group/)).not.toBeInTheDocument();
  });

  it.each<{
    status: string;
    table?: Partial<PermissionDebugTable>;
    reasons?: PermissionDebugReasons;
    button: string;
    opens?: string;
    results: string[];
  }>([
    {
      status: "collection access",
      button: "Sales reports: Curate",
      results: [
        "Sandy Sales has Curate access to Sales reports, from Sales.",
        "The most permissive group applies.",
      ],
    },
    {
      status: "a blocked table",
      table: {
        "view-data": {
          value: "blocked",
          groups: [createGroupValue("Sales", "blocked", true)],
        },
      },
      button: "Orders: Blocked",
      results: [
        "Sandy Sales is blocked from Sample Database / Orders.",
        "Sandy Sales is blocked in every group they're in. To let them see this table, give one of those groups access.",
      ],
    },
    {
      status: "filtered rows",
      table: { sandboxes: [createSandbox()] },
      button: "Orders: Row and column security",
      results: [
        "Sandy Sales sees only the Orders rows that match the user attributes below.",
        "Row and column security",
        "→ Products.Category",
        "All columns",
      ],
    },
    {
      status: "an impersonated connection",
      reasons: { impersonations: [createImpersonation()] },
      button: "Orders: Impersonated",
      results: [
        "Sandy Sales queries Sample Database with the database role below.",
        "Connection impersonation",
        "sales_reader",
      ],
    },
    {
      status: "full access",
      button: "Orders: Can view",
      results: [
        "Sandy Sales has View data set to Can view on Orders, from Sales.",
        "The most permissive group applies.",
      ],
    },
    {
      status: "Create queries",
      button: "Orders: Query builder only",
      results: [
        "Sandy Sales can explore Orders with the query builder, but not with native queries, from Sales.",
        "Sandy Sales has Create queries set to Query builder only in every group they're in.",
      ],
    },
    {
      status: "Download results",
      button: "Orders: 1 million rows",
      opens: "Query builder results",
      results: [
        "Sandy Sales has Download results set to 1 million rows on Orders.",
      ],
    },
  ])(
    "opens the reason for $status, and goes back",
    async ({ table, reasons, button, opens, results }) => {
      setup({
        answers: {
          "card/query": withTables({
            tables: [createTable(table)],
            ...reasons,
          }),
        },
      });
      const verdict = "Sandy Sales can see this question.";
      expect(await screen.findByText(verdict)).toBeInTheDocument();
      if (opens) {
        await userEvent.click(
          screen.getByRole("button", { name: new RegExp(`${opens}$`) }),
        );
      }

      await userEvent.click(screen.getByRole("button", { name: button }));

      for (const result of results) {
        // The reason comes before the cards, which stay hidden under it
        expect(screen.getAllByText(result)[0]).toBeVisible();
      }
      expect(screen.getByText(verdict)).not.toBeVisible();

      await userEvent.click(screen.getByRole("button", { name: /Back$/ }));

      expect(screen.getByText(verdict)).toBeVisible();
    },
  );

  it("keeps expanded sections open after navigating back", async () => {
    const people = createTable({
      "table-id": 2,
      name: "People",
      "view-data": {
        value: "blocked",
        groups: [createGroupValue("Sales", "blocked", true)],
      },
    });
    setup({
      answers: {
        "card/query": withTables({ tables: [createTable(), people] }),
      },
    });
    await userEvent.click(
      await screen.findByRole("button", { name: /2 tables$/ }),
    );

    await userEvent.click(
      screen.getByRole("button", { name: "People: Query builder only" }),
    );
    await userEvent.click(screen.getByRole("button", { name: /Back$/ }));

    expect(
      screen.getByRole("button", { name: "People: Query builder only" }),
    ).toBeVisible();
  });

  it("resets to the cards view when a different item is shown", async () => {
    const { showItem } = setup();
    await userEvent.click(
      await screen.findByRole("button", { name: "Orders: Can view" }),
    );

    showItem("dashboard/3");

    expect(
      await screen.findByText("Sandy Sales can see this dashboard."),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: /Back$/ }),
    ).not.toBeInTheDocument();
  });
});
