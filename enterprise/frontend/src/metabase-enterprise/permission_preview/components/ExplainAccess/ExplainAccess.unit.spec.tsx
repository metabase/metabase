import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupCardEndpoints,
  setupPermissionDebugEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type {
  PermissionDebugAction,
  PermissionDebugAnswer,
  PermissionDebugReasons,
  UserId,
} from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";

import type { PreviewTarget } from "../types";

import { ExplainAccess } from "./ExplainAccess";
import {
  GROUP_TARGET,
  USER_TARGET,
  createAnswer,
  createCollection,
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
  answers?: Answers;
  target?: PreviewTarget;
  /** `null` while the preview hasn't started */
  userId?: UserId | null;
}

function setup({
  answers = {},
  target = USER_TARGET,
  userId = 2,
}: SetupOpts = {}) {
  setupCardEndpoints(createMockCard({ id: 12, name: "Orders by state" }));
  setupPermissionDebugEndpoints({
    "card/read": createAnswer({ reasons: { collection: createCollection() } }),
    "card/query": withTables({}),
    "card/download-data": createAnswer(),
    ...answers,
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
  const { rerender } = renderWithProviders(renderItem("question/12"));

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

/** A sentence whose values are in code elements, so its text is split up */
function sentence(text: string) {
  return (_content: string, element: Element | null) =>
    element?.textContent === text &&
    element.querySelector("code") != null &&
    element.querySelector("p, div") == null;
}

const SANDBOXED = createTable({ sandboxes: [createSandbox()] });

describe("ExplainAccess", () => {
  it("says it can't explain the access, with no verdict, when the run check fails", async () => {
    setup({ answers: { "card/query": 500 } });

    expect(
      await screen.findByText("Couldn't explain this access."),
    ).toBeInTheDocument();
    expect(screen.queryByText(/Sandy Sales can/)).not.toBeInTheDocument();
  });

  it("explains a group's question as its stand-in, once the preview started", async () => {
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

  it("asks for no explanation before a group's preview started", async () => {
    setup({ target: GROUP_TARGET, userId: null });

    expect(await screen.findByText("Orders by state")).toBeInTheDocument();
    expect(screen.getByTestId("loading-indicator")).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls("path:/api/ee/permission_debug"),
    ).toHaveLength(0);
  });

  it("says the person can see the question and names the collection's group", async () => {
    setup();

    expect(
      await screen.findByText("Sandy Sales can see this question."),
    ).toBeInTheDocument();
    expect(screen.getByText("Orders by state")).toBeInTheDocument();
    expect(screen.getByText("as Sandy Sales")).toBeInTheDocument();
    expect(screen.getByText("Sales reports")).toBeInTheDocument();
    expect(screen.getByText("Curate")).toBeInTheDocument();
    expect(screen.getAllByText("from Sales")).not.toHaveLength(0);
  });

  it("says only that the person can't open the question, and names the collection with No access", async () => {
    const denied = createAnswer({
      decision: "denied",
      outcome: "denied",
      reasons: { collection: createCollection({ value: "none" }) },
    });
    setup({ answers: { "card/read": denied } });

    expect(
      await screen.findByText("Sandy Sales can't open this question."),
    ).toBeInTheDocument();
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
          outcome: "denied",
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
          outcome: "reshaped",
          segment: ["sandboxed"],
          reasons: { tables: [SANDBOXED] },
        }),
      },
    });

    expect(await screen.findByText("Rows filtered")).toBeInTheDocument();
    expect(screen.getByText("category")).toBeInTheDocument();
    expect(screen.getByText("Gizmo")).toBeInTheDocument();
    expect(screen.getByText("→ Products.Category")).toBeInTheDocument();
    expect(screen.getByText("Rules set by Sales")).toBeInTheDocument();
  });

  it.each<{ rule: string; reasons: PermissionDebugReasons; text: string }>([
    {
      rule: "the role a connection impersonation uses",
      reasons: { impersonations: [createImpersonation()] },
      text: "Impersonation: connects as the role sales_reader, set by db_role.",
    },
    {
      rule: "the database a route picks and the attribute that picks it",
      reasons: { routes: [createRoute()] },
      text: "Database routing: queries go to East warehouse, picked by region = east.",
    },
    {
      rule: "that a database named by no destination fails every query",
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
      text: "Database routing: every query fails, because no database is named west.",
    },
  ])("names $rule", async ({ reasons, text }) => {
    setup({ answers: { "card/query": withTables(reasons) } });

    expect(await screen.findByText(sentence(text))).toBeInTheDocument();
  });

  it("doesn't say it connects as a role when a problem on that database fails the query", async () => {
    setup({
      answers: {
        "card/query": withTables(
          {
            impersonations: [createImpersonation()],
            problems: [
              {
                type: "sandbox-and-impersonation",
                "db-id": 1,
                "sandbox-group-names": ["Sales"],
                "impersonation-group-names": ["Support"],
              },
            ],
          },
          { outcome: "broken" },
        ),
      },
    });

    expect(
      await screen.findByText(/Keep one of the two policies\./),
    ).toBeInTheDocument();
    expect(screen.queryByText(/connects as the role/)).not.toBeInTheDocument();
  });

  it.each([
    {
      decision: "allow",
      status: "Up to 1 million rows",
      explanation: "They can download the full result.",
    },
    {
      decision: "limited",
      status: "Up to 10,000 rows",
      explanation: "Their downloads are capped below the full result.",
    },
    {
      decision: "denied",
      status: "No downloads",
      explanation: "They can't download these results.",
    },
  ] as const)(
    "shows the outcome of a download decided $decision, and explains it once opened",
    async ({ decision, status, explanation }) => {
      setup({
        answers: { "card/download-data": createAnswer({ decision }) },
      });

      const download = await screen.findByRole("button", { name: /Download$/ });
      expect(screen.getByText(status)).toBeInTheDocument();
      expect(screen.queryByText(explanation)).not.toBeInTheDocument();

      await userEvent.click(download);

      expect(screen.getByText(explanation)).toBeInTheDocument();
    },
  );

  it("says queries fail and names the missing attribute and the fix", async () => {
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
          outcome: "broken",
          reasons: {
            tables: [table],
            problems: [
              { type: "missing-attribute", attribute: "state", "table-id": 1 },
            ],
          },
        }),
      },
    });

    expect(
      await screen.findByText("Queries fail for Sandy Sales."),
    ).toBeInTheDocument();
    expect(screen.getByText("Can't load")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Sales needs the attribute state, which Sandy Sales doesn't have. Set it on Sandy Sales in Admin › People, or in their sign-in provider.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("No value")).toBeInTheDocument();
  });

  it("says every query fails for a route with no value", async () => {
    setup({
      answers: {
        "card/query": withTables(
          {
            routes: [
              createRoute({
                value: null,
                status: "missing-value",
                "destination-id": null,
                "destination-name": null,
              }),
            ],
            problems: [
              {
                type: "routing-missing-value",
                attribute: "region",
                "db-id": 1,
              },
            ],
          },
          { outcome: "broken" },
        ),
      },
    });

    expect(
      await screen.findByText(
        sentence(
          "Database routing: every query fails, because there is no value for region.",
        ),
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Can't load")).toBeInTheDocument();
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

  it.each<{
    case: string;
    reasons: PermissionDebugReasons;
    status: string;
    hasWarning: boolean;
  }>([
    {
      case: "a row and column security rule",
      reasons: { tables: [SANDBOXED] },
      status: "Full access",
      hasWarning: true,
    },
    {
      case: "a rule and an enforced impersonation",
      reasons: {
        tables: [SANDBOXED],
        impersonations: [createImpersonation()],
      },
      status: "Rows filtered",
      hasWarning: true,
    },
    {
      case: "no row and column security rule",
      reasons: {},
      status: "Full access",
      hasWarning: false,
    },
  ])(
    "shows a SQL question's table with $case as $status",
    async ({ reasons, status, hasWarning }) => {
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
      expect(
        screen.queryAllByText(
          "Row and column security never applies to SQL questions.",
        ),
      ).toHaveLength(hasWarning ? 1 : 0);
      expect(screen.queryAllByText("Rows filtered")).toHaveLength(
        status === "Rows filtered" ? 1 : 0,
      );
    },
  );

  it("shows Loading for the next question, with no previous verdict, and asks for a question on other items", async () => {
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

    showItem("dashboard/3");

    expect(
      screen.getByText("Open a question to see why they can or can't open it."),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("Sandy Sales can see this question."),
    ).not.toBeInTheDocument();
  });
});
